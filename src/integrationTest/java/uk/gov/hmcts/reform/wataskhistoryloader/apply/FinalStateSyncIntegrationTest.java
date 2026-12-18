package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.INSERTED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SEEDED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SYNCED;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * The final-state pass against the real replica schema: a task whose row is behind the primary's ends in the
 * primary's state, and every other task is left as it was.
 */
@SpringBootTest(classes = Application.class)
class FinalStateSyncIntegrationTest {

    private static final String SCHEMA = "final_state_sync_it";
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    /** The replica's tables that hold rows per task, each with the column that puts its rows in a stable order. */
    private static final List<String> TASK_TABLES = List.of(
        "tasks order by task_id", "task_history order by update_id",
        "reportable_task order by task_id", "task_assignments order by assignment_id");

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private PrimaryTaskSnapshotStep snapshotStep;
    @Autowired
    private FinalStateSync finalStateSync;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
        // Decided when the application starts: the replica's connections accept writes only with this set.
        registry.add("history-loader.apply.real-replica", () -> true);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setGapStart(LocalDateTime.parse("2026-11-05T09:00:00"));
        properties.setGapEnd(LocalDateTime.parse("2026-11-05T12:00:00"));
        properties.getApply().setMaxTasks(0);
    }

    @Test
    void taskWhoseRowIsBehindEndsInThePrimarysStateWhateverThePlanMadeOfIt() {
        List<String> taskIds = List.of("failed", "inserted", "nothing-to-do", "unplanned", "unresolved");
        taskIds.forEach(this::taskCompletedOnThePrimaryOnly);
        snapshotStep.run();
        planTask("unresolved", true, "UNRESOLVED");
        planTask("nothing-to-do", true, "NOTHING_TO_DO");
        planTask("failed", true, "PLANNED");
        planTask("inserted", true, "APPLIED");
        work.update("""
            insert into %s.applied_task (task_id, seeded, synced, task_assignments_before)
            values ('inserted', false, false, '[]')""".formatted(SCHEMA));

        Map<ApplyOutcome, Integer> outcomes = finalStateSync.run();

        assertThat(outcomes).isEqualTo(Map.of(SYNCED, 5));
        assertThat(replica.queryForList("select task_id from cft_task_db.reportable_task"
                                            + " where state = 'COMPLETED' order by task_id", String.class))
            .isEqualTo(taskIds);
        assertThat(replica.queryForList("select task_id from cft_task_db.tasks"
                                            + " where state = 'COMPLETED' order by task_id", String.class))
            .isEqualTo(taskIds);
        assertThat(replica.queryForList("select update_action from cft_task_db.task_history"
                                            + " where task_id = 'unresolved' order by updated", String.class))
            .containsExactly("Configure", "Complete");
        assertThat(work.queryForObject("select count(*) from %s.applied_task".formatted(SCHEMA), Integer.class))
            .isEqualTo(5);
    }

    @Test
    void taskTheReplicaLacksIsCreatedWithACreationRowAndShowsThePrimarysState() {
        LocalDateTime created = at("10:00:00");
        lost(Change.of("absent", created, "ASSIGNED", ALICE, "AutoAssign", SYSTEM_USER, at("10:00:09"))
                 .assignedAutomatically());
        lost(Change.of("absent", created, "COMPLETED", ALICE, "Complete", ALICE, at("11:00:00"))
                 .withProcess("EXUI_USER_COMPLETION"));
        snapshotStep.run();
        planTask("absent", false, "UNRESOLVED");

        Map<ApplyOutcome, Integer> outcomes = finalStateSync.run();

        assertThat(outcomes).isEqualTo(Map.of(SEEDED, 1));
        assertThat(reportedState("absent")).isEqualTo("COMPLETED");
        assertThat(replica.queryForList(
            "select * from cft_task_db.task_history where task_id = 'absent' order by updated"))
            .extracting("update_action", "state", "assignee", "updated", "updated_by")
            .containsExactly(
                tuple("Configure", "UNASSIGNED", null, Timestamp.valueOf(created), null),
                tuple("Complete", "COMPLETED", ALICE, Timestamp.valueOf(at("11:00:00")), ALICE));
    }

    @Test
    void taskWhoseHistoryLacksItsCreationGetsACreationRowAndWithItAReportRecord() {
        LocalDateTime created = at("08:00:00");
        // The replica received the task with its claim, as a load of a dump leaves it: no creation row.
        replicated(Change.of("headless", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
        snapshotStep.run();
        assertThat(replica.queryForList("select 1 from cft_task_db.reportable_task")).isEmpty();

        Map<ApplyOutcome, Integer> outcomes = finalStateSync.run();

        assertThat(outcomes).isEqualTo(Map.of(INSERTED, 1));
        assertThat(reportedState("headless")).isEqualTo("ASSIGNED");
        assertThat(replica.queryForList("select update_action from cft_task_db.task_history"
                                            + " where task_id = 'headless' order by updated", String.class))
            .containsExactly("Configure", "Claim");
    }

    @Test
    void taskTheReplicaShowsAsThePrimaryHasItAndTaskWithoutACaseAreLeftAlone() {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("current", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of("current", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
        lost(Change.of("no-case", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        ReplicaDatabase.primaryJdbc().update("update cft_task_db.tasks set case_id = null where task_id = 'no-case'");
        snapshotStep.run();
        List<List<Map<String, Object>>> before = replicaRows();

        Map<ApplyOutcome, Integer> outcomes = finalStateSync.run();

        assertThat(outcomes).isEmpty();
        assertThat(replicaRows()).isEqualTo(before);
    }

    @Test
    void runLimitedToSomeTasksOfThePlanLeavesFinalStatesAlone() {
        taskCompletedOnThePrimaryOnly("behind");
        snapshotStep.run();
        properties.getApply().setMaxTasks(10);
        List<List<Map<String, Object>>> before = replicaRows();

        Map<ApplyOutcome, Integer> outcomes = finalStateSync.run();

        assertThat(outcomes).isEmpty();
        assertThat(replicaRows()).isEqualTo(before);
    }

    /** A task the replica has as it was created. It was claimed and completed since, and both changes were lost. */
    private void taskCompletedOnThePrimaryOnly(String taskId) {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
        lost(Change.of(taskId, created, "COMPLETED", ALICE, "Complete", ALICE, at("13:00:00"))
                 .withProcess("EXUI_USER_COMPLETION"));
    }

    private void planTask(String taskId, boolean onReplica, String status) {
        work.update("""
            insert into %s.task_plan (task_id, on_replica, status, planned_rows)
            values (?, ?, ?, 0)""".formatted(SCHEMA), taskId, onReplica, status);
    }

    private String reportedState(String taskId) {
        return replica.queryForObject(
            "select state from cft_task_db.reportable_task where task_id = ?", String.class, taskId);
    }

    private List<List<Map<String, Object>>> replicaRows() {
        return TASK_TABLES.stream()
            .map(table -> replica.queryForList("select * from cft_task_db." + table))
            .toList();
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }
}
