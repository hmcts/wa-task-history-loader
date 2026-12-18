package uk.gov.hmcts.reform.wataskhistoryloader;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyStep;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.RollbackStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * A trial: the plan is made from the replica and applied to the local replica, a database of its own with the
 * replica schema and no rows. The replica must come out of it exactly as it went in.
 */
@SpringBootTest(classes = Application.class)
class TrialIntegrationTest {

    private static final String SCHEMA = "trial_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String BOB = "22222222-2222-2222-2222-222222222222";
    private static final List<String> TASK_TABLES =
        List.of("tasks", "task_history", "reportable_task", "task_assignments");

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private PrimaryTaskSnapshotStep snapshotStep;
    @Autowired
    private PlanStep planStep;
    @Autowired
    private ApplyStep applyStep;
    @Autowired
    private RollbackStep rollbackStep;
    @Autowired
    @Qualifier("replicaJdbc")
    private NamedParameterJdbcTemplate replicaAsTheToolSeesIt;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate local = ReplicaDatabase.localReplicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        properties.getApply().setRealReplica(false);
        properties.getApply().setMaxTasks(0);

        // The replica numbers its history far ahead of an empty local replica, as the real one does.
        replica.queryForObject("select setval('cft_task_db.task_history_update_id_seq', 1000)", Long.class);
        // Intact history before the gap, from which the system user is learnt.
        LocalDateTime earlier = GAP_START.minusDays(1);
        replicated(Change.of("task-before-gap", earlier, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             earlier.plusSeconds(10)));

        // One task the replica has, with two changes lost, and one it never received.
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("task-old", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of("task-old", created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:30:00")));
        lost(Change.of("task-old", created, "UNASSIGNED", null, "Unclaim", ALICE, at("09:30:00.020")));
        lost(Change.of("task-old", created, "ASSIGNED", BOB, "Claim", BOB, at("10:00:00.030")));
        replicated(Change.of("task-old", created, "COMPLETED", BOB, "Complete", BOB, at("12:30:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        telemetry("UNCLAIM", "task-old", at("09:30:00"), ALICE);
        telemetry("CLAIM", "task-old", at("10:00:00"), BOB);
        lost(Change.of("task-new", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
    }

    @Test
    void appliesThePlanToTheLocalReplicaAndLeavesTheReplicaAsItWas() {
        final List<String> replicaBefore = everyRow(replica);

        trial();

        assertThat(everyRow(replica)).isEqualTo(replicaBefore);
        assertThat(actions(local, "task-old")).containsExactly("Configure", "Claim", "Unclaim", "Claim", "Complete");
        assertThat(assignments(local, "task-old")).containsExactly(
            tuple(ALICE, timestamp("08:30:00"), timestamp("09:30:00")),
            tuple(BOB, timestamp("10:00:00"), timestamp("12:30:00")));
        assertThat(actions(local, "task-new")).containsExactly("Configure", "Configure");
        assertThat(rows(local, "tasks", "task-new")).hasSize(1);
        assertThat(rows(local, "reportable_task", "task-new")).hasSize(1);
    }

    @Test
    void givesTheLocalReplicaTheReplicasRowsOfThePlannedTasksUnderTheirOwnIds() {
        trial();

        List<Long> onReplica = historyIds(replica, "task-old");
        List<Long> onLocal = historyIds(local, "task-old");
        assertThat(onLocal).containsAll(onReplica);
        // The two rows the trial added are numbered after every copied one, as new rows are on the replica.
        assertThat(onLocal.stream().filter(id -> !onReplica.contains(id)))
            .hasSize(2)
            .allMatch(id -> id > Collections.max(onReplica));
        // A task the plan does not touch is not copied.
        assertThat(rows(local, "tasks", "task-before-gap")).isEmpty();
    }

    @Test
    void copiesARowThatRepeatsANoteWithThatNoteInItOnce() {
        replica.update("update cft_task_db.task_history set notes = cast(? as jsonb) where task_id = 'task-old'",
                       "[{\"code\": \"TA01\"}, {\"code\": \"TA02\"}, {\"code\": \"TA01\"}, {\"code\": \"TA01\"}]");
        final List<String> replicaBefore = everyRow(replica);

        trial();

        assertThat(everyRow(replica)).isEqualTo(replicaBefore);
        assertThat(local.queryForList("""
            select notes::text from cft_task_db.task_history
            where task_id = 'task-old' and update_id in (%s)""".formatted(
                historyIds(replica, "task-old").stream().map(String::valueOf).collect(Collectors.joining(","))),
                                      String.class))
            .hasSize(3)
            .containsOnly("[{\"code\": \"TA01\"}, {\"code\": \"TA02\"}]");
    }

    @Test
    void numbersTheRowsTheTrialWritesApartFromEveryRowTheReplicaHas() {
        // The replica numbers this task's history right after task-old's, and the trial reaches it later.
        LocalDateTime created = at("08:15:00");
        replicated(Change.of("task-x", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:15:10")));
        lost(Change.of("task-x", created, "ASSIGNED", ALICE, "Claim", ALICE, at("09:45:00.020")));
        telemetry("CLAIM", "task-x", at("09:45:00"), ALICE);
        snapshotStep.run();
        planStep.run();

        properties.getApply().setMaxTasks(2);
        applyStep.run();
        properties.getApply().setMaxTasks(0);
        applyStep.run();

        assertThat(historyIds(local, "task-x")).containsAll(historyIds(replica, "task-x"));
        assertThat(actions(local, "task-x")).containsExactly("Configure", "Claim");
        // The local replica's own numbers start where the replica's will not reach.
        List<Long> written = work.queryForList("select update_id::bigint from " + SCHEMA + ".applied_row", Long.class);
        assertThat(written).isNotEmpty().allMatch(id -> id > 1_000_000_000L);
    }

    @Test
    void bringsATaskThePlanLeftAloneToThePrimarysFinalStateOnTheLocalReplicaOnly() {
        LocalDateTime created = at("08:00:00");
        // Completed after the gap, and that change was lost too: the gap holds nothing for PLAN to restore.
        replicated(Change.of("task-late", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of("task-late", created, "COMPLETED", ALICE, "Complete", ALICE, at("13:00:00"))
                 .withProcess("EXUI_USER_COMPLETION"));
        // Its last change was lost in the gap, so APPLY brings its row up to date itself.
        replicated(Change.of("task-synced", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of("task-synced", created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:30:00")));
        lost(Change.of("task-synced", created, "UNASSIGNED", null, "Unclaim", ALICE, at("09:30:00.020")));
        lost(Change.of("task-synced", created, "ASSIGNED", BOB, "Claim", BOB, at("10:00:00.030")));
        telemetry("UNCLAIM", "task-synced", at("09:30:00"), ALICE);
        telemetry("CLAIM", "task-synced", at("10:00:00"), BOB);
        final List<String> replicaBefore = everyRow(replica);

        trial();

        assertThat(everyRow(replica)).isEqualTo(replicaBefore);
        assertThat(local.queryForObject(
            "select state from cft_task_db.reportable_task where task_id = 'task-late'", String.class))
            .isEqualTo("COMPLETED");
        assertThat(actions(local, "task-late")).containsExactly("Configure", "Complete");
        assertThat(actions(local, "task-synced")).containsExactly("Configure", "Claim", "Unclaim", "Claim");
    }

    @Test
    void rollbackLeavesTheLocalReplicaHoldingWhatTheReplicaHolds() {
        trial();

        rollbackStep.run();

        assertThat(rows(local, "tasks", "task-old")).isEqualTo(rows(replica, "tasks", "task-old"));
        assertThat(rows(local, "task_history", "task-old")).isEqualTo(rows(replica, "task_history", "task-old"));
        assertThat(assignments(local, "task-old")).isEqualTo(assignments(replica, "task-old"));
        assertThat(rows(local, "tasks", "task-new")).isEmpty();
        assertThat(rows(local, "task_history", "task-new")).isEmpty();
        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".applied_task", Integer.class)).isZero();
    }

    @Test
    void secondTrialStartsFromTheReplicasRowsAgain() {
        trial();
        rollbackStep.run();

        trial();

        assertThat(actions(local, "task-old")).containsExactly("Configure", "Claim", "Unclaim", "Claim", "Complete");
        assertThat(actions(local, "task-new")).containsExactly("Configure", "Configure");
    }

    @Test
    void theReplicaRefusesWritesFromTheToolDuringATrial() {
        assertThatThrownBy(() -> replicaAsTheToolSeesIt.getJdbcOperations().execute(
            "delete from cft_task_db.task_history where task_id = 'task-before-gap'"))
            .hasMessageContaining("read-only transaction");
    }

    @Test
    void theRealReplicaIsRefusedWhileTheWorkAreaHoldsATrial() {
        trial();
        properties.getApply().setRealReplica(true);

        assertThatThrownBy(() -> applyStep.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL");
        // The dangerous one: the audit's update ids are other rows on the replica.
        assertThatThrownBy(() -> rollbackStep.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.real-replica=false");

        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".applied_task", Integer.class))
            .isEqualTo(2);
    }

    private void trial() {
        snapshotStep.run();
        planStep.run();
        applyStep.run();
    }

    /** Every row of the task tables of one database, as text. */
    private static List<String> everyRow(JdbcTemplate database) {
        return TASK_TABLES.stream()
            .flatMap(table -> database.queryForList(
                "select '%1$s ' || to_jsonb(r)::text from cft_task_db.%1$s r order by 1".formatted(table),
                String.class).stream())
            .toList();
    }

    private static List<String> rows(JdbcTemplate database, String table, String taskId) {
        return database.queryForList(
            "select to_jsonb(r)::text from cft_task_db.%s r where task_id = ? order by 1".formatted(table),
            String.class, taskId);
    }

    private static List<String> actions(JdbcTemplate database, String taskId) {
        return database.queryForList("""
            select update_action from cft_task_db.task_history where task_id = ? order by updated, update_id""",
            String.class, taskId);
    }

    private static List<Long> historyIds(JdbcTemplate database, String taskId) {
        return database.queryForList(
            "select update_id from cft_task_db.task_history where task_id = ? order by 1", Long.class, taskId);
    }

    private static List<Tuple> assignments(JdbcTemplate database, String taskId) {
        return database.queryForList("""
            select assignee, assignment_start, assignment_end
            from cft_task_db.task_assignments where task_id = ? order by assignment_start""", taskId)
            .stream()
            .map(row -> tuple(row.get("assignee"), row.get("assignment_start"), row.get("assignment_end")))
            .toList();
    }

    private void telemetry(String kind, String taskId, LocalDateTime start, String actor) {
        work.update("insert into " + SCHEMA + ".telemetry_event"
                        + " (kind, item_id, task_id, event_time, actor) values (?, ?, ?, ?, ?)",
                    kind, kind + "-" + taskId + "-" + start, taskId, Timestamp.valueOf(start), actor);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }

    private static Timestamp timestamp(String time) {
        return Timestamp.valueOf(at(time));
    }
}
