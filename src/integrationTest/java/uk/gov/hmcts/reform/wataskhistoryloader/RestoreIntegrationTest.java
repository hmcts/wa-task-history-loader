package uk.gov.hmcts.reform.wataskhistoryloader;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyStep;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.RollbackStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.report.ReportStep;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * The whole restore against the real replica schema: its tables, its history triggers and its report
 * functions. Replication itself is played by hand, see {@code TaskChanges}. The work database is a separate
 * database, as it is for an operator.
 */
@SpringBootTest(classes = Application.class)
class RestoreIntegrationTest {

    private static final String SCHEMA = "restore_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String BOB = "22222222-2222-2222-2222-222222222222";

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private PrimaryTaskSnapshotStep snapshotStep;
    @Autowired
    private PlanStep planStep;
    @Autowired
    private ReportStep reportStep;
    @Autowired
    private ApplyStep applyStep;
    @Autowired
    private RollbackStep rollbackStep;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
        // Decided when the application starts: the replica's connections accept writes only with this set.
        registry.add("history-loader.apply.enabled", () -> true);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setMode(LoaderProperties.Mode.RESTORE);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        properties.getApply().setEnabled(true);
        properties.getApply().setRebuildMode(LoaderProperties.RebuildMode.REPLACE);
        // The test database has no replication to check.
        properties.getApply().setSkipReplicationCheck(true);

        // Intact history before the gap, from which the system user is learnt.
        LocalDateTime earlier = GAP_START.minusDays(1);
        replicated(Change.of("task-before-gap", earlier, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             earlier.plusSeconds(10)));
    }

    @Test
    void rebuildsATaskTheReplicaNeverReceived() {
        LocalDateTime created = at("10:00:00");
        lost(Change.of("task-new", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        lost(Change.of("task-new", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:10:00.050")));
        lost(Change.of("task-new", created, "COMPLETED", ALICE, "Complete", ALICE, at("10:30:00.100"))
                 .withProcess("EXUI_USER_COMPLETION"));
        lost(Change.of("task-new", created, "TERMINATED", ALICE, "Terminate", SYSTEM_USER, at("10:31:02"))
                 .terminated("completed", "EXUI_USER_COMPLETION"));
        telemetry("INITIATION", "task-new", at("10:00:08"), 2000.0, null, null);
        telemetry("CLAIM", "task-new", at("10:10:00"), 100.0, ALICE, null);
        telemetry("COMPLETE", "task-new", at("10:30:00"), 200.0, ALICE, null);

        snapshotStep.run();
        planStep.run();
        reportStep.run();
        applyStep.run();

        assertThat(history("task-new"))
            .extracting(row -> row.get("update_action"), row -> row.get("state"), row -> row.get("assignee"),
                        row -> row.get("updated_by"), row -> row.get("updated"))
            .containsExactly(
                tuple("Configure", "UNASSIGNED", null, SYSTEM_USER, timestamp("10:00:09")),
                tuple("Configure", "UNASSIGNED", null, SYSTEM_USER, timestamp("10:00:09")),
                tuple("Claim", "ASSIGNED", ALICE, ALICE, timestamp("10:10:00.050")),
                tuple("Complete", "COMPLETED", ALICE, ALICE, timestamp("10:30:00.100")),
                tuple("Terminate", "TERMINATED", ALICE, SYSTEM_USER, timestamp("10:31:02")));
        assertThat(history("task-new"))
            .extracting(row -> row.get("termination_reason"), row -> row.get("termination_process"))
            .containsExactly(tuple(null, null), tuple(null, null), tuple(null, null),
                             tuple(null, "EXUI_USER_COMPLETION"), tuple("completed", "EXUI_USER_COMPLETION"));

        assertThat(replica.queryForMap("select state, assignee from cft_task_db.tasks where task_id = 'task-new'"))
            .containsEntry("state", "TERMINATED").containsEntry("assignee", ALICE);

        Map<String, Object> report = replica.queryForMap(
            "select * from cft_task_db.reportable_task where task_id = 'task-new'");
        assertThat(report)
            .containsEntry("state", "TERMINATED")
            .containsEntry("final_state_label", "COMPLETED")
            .containsEntry("outcome", "Completed")
            .containsEntry("agent_name", ALICE)
            .containsEntry("first_assigned_date_time", timestamp("10:10:00.050"))
            .containsEntry("number_of_reassignments", 0);

        assertThat(replica.queryForList("""
            select assignee, assignment_start, assignment_end, assignment_end_reason
            from cft_task_db.task_assignments where task_id = 'task-new'"""))
            .extracting(row -> row.get("assignee"), row -> row.get("assignment_start"),
                        row -> row.get("assignment_end"), row -> row.get("assignment_end_reason"))
            .containsExactly(tuple(ALICE, timestamp("10:10:00.050"), timestamp("10:30:00.100"), "COMPLETED"));
    }

    @Test
    void rollbackRemovesATaskTheReplicaNeverReceived() {
        LocalDateTime created = at("10:00:00");
        lost(Change.of("task-new", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        snapshotStep.run();
        planStep.run();
        applyStep.run();
        assertThat(count("cft_task_db.task_history", "task-new")).isEqualTo(2);

        rollbackStep.run();

        assertThat(count("cft_task_db.tasks", "task-new")).isZero();
        assertThat(count("cft_task_db.task_history", "task-new")).isZero();
        assertThat(count("cft_task_db.reportable_task", "task-new")).isZero();
        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".applied_task", Integer.class)).isZero();
    }

    @Test
    void theWholeRestoreAndItsRollbackCreateNothingOnTheReplica() {
        final List<Map<String, Object>> objectsBefore = replicaObjects();
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("task-old", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of("task-old", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00.030")));
        lost(Change.of("task-new", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        telemetry("CLAIM", "task-old", at("10:00:00"), 60.0, ALICE, null);

        snapshotStep.run();
        planStep.run();
        reportStep.run();
        applyStep.run();
        assertThat(replicaObjects()).isEqualTo(objectsBefore);
        rollbackStep.run();

        assertThat(replicaObjects()).isEqualTo(objectsBefore);
    }

    @Test
    void fillsTheGapOfATaskTheReplicaAlreadyHad() {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("task-old", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of("task-old", created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:30:00")));
        lost(Change.of("task-old", created, "UNASSIGNED", null, "Unclaim", ALICE, at("09:30:00.020")));
        lost(Change.of("task-old", created, "ASSIGNED", BOB, "Claim", BOB, at("10:00:00.030")));
        replicated(Change.of("task-old", created, "COMPLETED", BOB, "Complete", BOB, at("12:30:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        telemetry("UNCLAIM", "task-old", at("09:30:00"), 40.0, ALICE, null);
        telemetry("CLAIM", "task-old", at("10:00:00"), 60.0, BOB, null);
        // Without the gap rows the replica believes Alice held the task until Bob completed it.
        assertThat(assignments("task-old")).containsExactly(tuple(ALICE, timestamp("08:30:00"), timestamp("12:30:00")));

        snapshotStep.run();
        planStep.run();
        applyStep.run();

        assertThat(history("task-old"))
            .extracting(row -> row.get("update_action"), row -> row.get("assignee"), row -> row.get("updated"))
            .containsExactly(
                tuple("Configure", null, timestamp("08:00:10")),
                tuple("Claim", ALICE, timestamp("08:30:00")),
                tuple("Unclaim", null, timestamp("09:30:00.020")),
                tuple("Claim", BOB, timestamp("10:00:00.030")),
                tuple("Complete", BOB, timestamp("12:30:00")));
        assertThat(assignments("task-old")).containsExactly(
            tuple(ALICE, timestamp("08:30:00"), timestamp("09:30:00.020")),
            tuple(BOB, timestamp("10:00:00.030"), timestamp("12:30:00")));
        assertThat(replica.queryForObject(
            "select number_of_reassignments from cft_task_db.reportable_task where task_id = 'task-old'",
            Integer.class)).isEqualTo(1);

        rollbackStep.run();

        assertThat(history("task-old")).extracting(row -> row.get("update_action"))
            .containsExactly("Configure", "Claim", "Complete");
        assertThat(assignments("task-old")).containsExactly(tuple(ALICE, timestamp("08:30:00"), timestamp("12:30:00")));
    }

    @Test
    void bringsTheReplicaRowUpToDateWhenTheLastChangeWasLost() {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("task-stale", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of("task-stale", created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:10:00")));
        lost(Change.of("task-stale", created, "COMPLETED", ALICE, "Complete", ALICE, at("10:00:00"))
                 .withProcess("EXUI_USER_COMPLETION"));
        lost(Change.of("task-stale", created, "TERMINATED", ALICE, "Terminate", SYSTEM_USER, at("10:01:00"))
                 .terminated("completed", "EXUI_USER_COMPLETION"));
        // App Insights kept nothing for this task: the completion is placed before the termination by rule.

        snapshotStep.run();
        planStep.run();
        applyStep.run();

        assertThat(history("task-stale"))
            .extracting(row -> row.get("update_action"), row -> row.get("state"), row -> row.get("updated_by"),
                        row -> row.get("updated"))
            .containsExactly(
                tuple("Configure", "UNASSIGNED", SYSTEM_USER, timestamp("08:00:10")),
                tuple("Claim", "ASSIGNED", ALICE, timestamp("08:10:00")),
                tuple("Complete", "COMPLETED", ALICE, timestamp("09:59:58")),
                tuple("Terminate", "TERMINATED", SYSTEM_USER, timestamp("10:01:00")));
        assertThat(replica.queryForObject("select state from cft_task_db.tasks where task_id = 'task-stale'",
                                          String.class)).isEqualTo("TERMINATED");
        assertThat(replica.queryForMap("select outcome, agent_name from cft_task_db.reportable_task"
                                           + " where task_id = 'task-stale'"))
            .containsEntry("outcome", "Completed").containsEntry("agent_name", ALICE);
    }

    @Test
    void planningAndApplyingTwiceAddsNothingTheSecondTime() {
        LocalDateTime created = at("10:00:00");
        lost(Change.of("task-new", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        lost(Change.of("task-new", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:10:00.050")));
        telemetry("CLAIM", "task-new", at("10:10:00"), 100.0, ALICE, null);
        restore();
        List<Map<String, Object>> afterFirstRun = history("task-new");

        restore();

        assertThat(history("task-new")).isEqualTo(afterFirstRun);
        assertThat(work.queryForObject(
            "select status from " + SCHEMA + ".task_plan where task_id = 'task-new'", String.class))
            .isEqualTo("NOTHING_TO_DO");
    }

    @Test
    void applyRefusesToRunUntilItIsSwitchedOn() {
        properties.getApply().setEnabled(false);

        assertThatThrownBy(() -> applyStep.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.enabled=true");
    }

    private void restore() {
        snapshotStep.run();
        planStep.run();
        applyStep.run();
    }

    private List<Map<String, Object>> history(String taskId) {
        return replica.queryForList("""
            select update_action, state, assignee, updated_by, updated, termination_reason, termination_process
            from cft_task_db.task_history where task_id = ? order by updated, update_id""", taskId);
    }

    private List<org.assertj.core.groups.Tuple> assignments(String taskId) {
        return replica.queryForList("""
            select assignee, assignment_start, assignment_end
            from cft_task_db.task_assignments where task_id = ? order by assignment_start""", taskId)
            .stream()
            .map(row -> tuple(row.get("assignee"), row.get("assignment_start"), row.get("assignment_end")))
            .toList();
    }

    private Integer count(String table, String taskId) {
        return replica.queryForObject("select count(*) from " + table + " where task_id = ?", Integer.class, taskId);
    }

    private void telemetry(String kind, String taskId, LocalDateTime start, Double durationMs, String actor,
                           String assignee) {
        work.update("insert into " + SCHEMA + ".telemetry_event"
                        + " (kind, item_id, task_id, event_time, duration_ms, actor, assignee)"
                        + " values (?, ?, ?, ?, ?, ?, ?)",
                    kind, kind + "-" + taskId + "-" + start, taskId, Timestamp.valueOf(start), durationMs, actor,
                    assignee);
    }

    /** Every schema, table, index, sequence, view, function and type of the replica database. */
    private List<Map<String, Object>> replicaObjects() {
        return replica.queryForList("""
            select 'schema' as kind, nspname as name from pg_namespace where nspname not like 'pg\\_temp%'
              and nspname not like 'pg\\_toast\\_temp%'
            union all
            select 'relation', relnamespace::regnamespace || '.' || relname from pg_class
            union all
            select 'function', pronamespace::regnamespace || '.' || proname from pg_proc
            union all
            select 'type', typnamespace::regnamespace || '.' || typname from pg_type
            order by 1, 2""");
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }

    private static Timestamp timestamp(String time) {
        return Timestamp.valueOf(at(time));
    }
}
