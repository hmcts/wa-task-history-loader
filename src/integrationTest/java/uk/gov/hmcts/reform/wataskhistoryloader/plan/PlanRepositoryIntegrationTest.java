package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanIssue;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class PlanRepositoryIntegrationTest {

    private static final String SCHEMA = "plan_repository_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final LocalDateTime AS_OF = LocalDateTime.parse("2026-11-06T00:00:00");
    private static final PlanSettings SETTINGS = new PlanSettings(
        GAP_START, GAP_END, AS_OF, Duration.ofMinutes(1), true, true, true);
    private static final LocalDateTime CREATED = LocalDateTime.parse("2026-11-01T08:00:00");

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();
    private WorkSchema workSchema;
    private PlanRepository repository;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        LoaderProperties properties = new LoaderProperties();
        properties.setWorkSchema(SCHEMA);
        workSchema = new WorkSchema(properties, ReplicaDatabase.work(SCHEMA));
        workSchema.create();
        repository = new PlanRepository(new NamedParameterJdbcTemplate(ReplicaDatabase.replica()),
                                        new NamedParameterJdbcTemplate(ReplicaDatabase.work(SCHEMA)));
    }

    @Test
    void nextTaskIdsPagesThroughTheSnapshotInTaskIdOrder() {
        for (String taskId : List.of("c", "a", "d", "b")) {
            snapshotRow(taskId);
        }

        assertThat(repository.nextTaskIds("", 2)).containsExactly("a", "b");
        assertThat(repository.nextTaskIds("b", 2)).containsExactly("c", "d");
        assertThat(repository.nextTaskIds("d", 2)).isEmpty();
    }

    @Test
    void restoreEvidenceCarriesTheSnapshotFieldsAndSaysTheTaskIsOnTheReplica() {
        LocalDateTime reconfigured = LocalDateTime.parse("2026-11-05T10:30:00.123");
        LocalDateTime requested = LocalDateTime.parse("2026-11-05T10:29:00");
        LocalDateTime changed = LocalDateTime.parse("2026-11-05T10:45:00.250");
        work.update("""
            insert into %s.primary_task (task_id, data)
            values ('t1', jsonb_build_object(
              'task_id', 't1', 'created', ?::timestamp, 'state', 'TERMINATED', 'assignee', 'alice',
              'auto_assigned', true, 'termination_reason', 'completed',
              'termination_process', 'EXUI_USER_COMPLETION', 'last_updated_timestamp', ?::timestamp,
              'last_updated_user', 'system', 'last_updated_action', 'Terminate',
              'last_reconfiguration_time', ?::timestamp, 'reconfigure_request_time', ?::timestamp,
              'a_column_the_plan_does_not_read', 'ignored'))""".formatted(SCHEMA),
                    Timestamp.valueOf(CREATED), Timestamp.valueOf(changed), Timestamp.valueOf(reconfigured),
                    Timestamp.valueOf(requested));
        replicaTaskRow("t1", LocalDateTime.parse("2026-11-05T08:30:00"));

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.RESTORE).get("t1");

        assertThat(evidence.snapshot()).isEqualTo(new TaskSnapshot(
            "t1", CREATED, "TERMINATED", "alice", true, "completed", "EXUI_USER_COMPLETION", changed, "system",
            "Terminate", reconfigured, requested));
        assertThat(evidence.onReplica()).isTrue();
    }

    @Test
    void restoreEvidenceHoldsTheLatestRowBeforeTheGapAndEveryRowFromTheGapOnwardsOldestFirst() {
        snapshotRow("t1");
        replicaTaskRow("t1", GAP_END.plusHours(1));
        historyRow(1, "t1", GAP_START.minusDays(2), "Configure", "system", "UNASSIGNED", null);
        historyRow(2, "t1", GAP_START.minusHours(1), "Claim", "alice", "ASSIGNED", "alice");
        historyRow(3, "t1", GAP_START.minusHours(1), "Unclaim", "alice", "UNASSIGNED", null);
        historyRow(4, "t1", GAP_START, "Claim", "bob", "ASSIGNED", "bob");
        historyRow(6, "t1", GAP_END.plusHours(1), "Complete", "bob", "COMPLETED", "bob");
        historyRow(5, "t1", GAP_END.plusHours(1), "AddWarning", "system", "ASSIGNED", "bob");

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.RESTORE).get("t1");

        assertThat(evidence.existingRows())
            .extracting(HistoryRow::updateId, HistoryRow::action)
            .containsExactly(
                tuple(3L, "Unclaim"),
                tuple(4L, "Claim"),
                tuple(5L, "AddWarning"),
                tuple(6L, "Complete"));
    }

    @Test
    void restoreEvidenceMapsEveryColumnOfAHistoryRow() {
        snapshotRow("t1");
        LocalDateTime updated = GAP_START.plusMinutes(5).withNano(456_000_000);
        replica.update("""
            insert into cft_task_db.task_history
              (update_id, task_id, update_action, updated_by, updated, state, assignee, termination_reason,
               termination_process, last_reconfiguration_time, reconfigure_request_time)
            values (7, 't1', 'Terminate', 'system', ?, 'TERMINATED', 'alice', 'completed', 'EXUI_USER_COMPLETION',
                    ?, ?)""", Timestamp.valueOf(updated), Timestamp.valueOf(updated.minusMinutes(1)),
                       Timestamp.valueOf(updated.minusMinutes(2)));

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.RESTORE).get("t1");

        assertThat(evidence.existingRows()).containsExactly(new HistoryRow(
            7, updated, "Terminate", "system", "TERMINATED", "alice", "completed", "EXUI_USER_COMPLETION",
            updated.minusMinutes(1), updated.minusMinutes(2)));
    }

    @Test
    void evidenceHoldsTelemetryBeforeAsOfOnlyAndKeepsANullDuration() {
        snapshotRow("t1");
        telemetry("claim-1", "t1", TelemetryKind.CLAIM, AS_OF.minusSeconds(1), "alice", null);
        telemetry("log-1", "t1", TelemetryKind.ASSIGN, AS_OF.minusHours(1), "bob", "carol");
        telemetry("at-as-of", "t1", TelemetryKind.COMPLETE, AS_OF, "alice", null);
        telemetry("after-as-of", "t1", TelemetryKind.COMPLETE, AS_OF.plusHours(1), "alice", null);
        telemetry("other-task", "t2", TelemetryKind.CLAIM, AS_OF.minusHours(2), "alice", null);

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.RESTORE).get("t1");

        assertThat(evidence.events()).containsExactly(
            new TelemetryEvent(TelemetryKind.ASSIGN, "log-1", "t1", AS_OF.minusHours(1), "bob", "carol",
                               "operation-log-1", 3),
            new TelemetryEvent(TelemetryKind.CLAIM, "claim-1", "t1", AS_OF.minusSeconds(1), "alice", null,
                               "operation-claim-1", 3));
    }

    @Test
    void taskMissingFromTheReplicaIsNotOnTheReplicaAndHasNoRows() {
        snapshotRow("lost");

        TaskEvidence evidence = repository.loadEvidence(List.of("lost"), SETTINGS, PlanMode.RESTORE).get("lost");

        assertThat(evidence.onReplica()).isFalse();
        assertThat(evidence.existingRows()).isEmpty();
        assertThat(evidence.events()).isEmpty();
    }

    @Test
    void backtestHidesTheGapAndEverythingFromAsOfOnwards() {
        snapshotRow("t1");
        historyRow(1, "t1", GAP_START.minusDays(2), "Configure", "system", "UNASSIGNED", null);
        historyRow(2, "t1", GAP_START.minusHours(1), "Claim", "alice", "ASSIGNED", "alice");
        historyRow(3, "t1", GAP_START, "Unclaim", "alice", "UNASSIGNED", null);
        historyRow(4, "t1", GAP_END.minusSeconds(1), "Claim", "bob", "ASSIGNED", "bob");
        historyRow(5, "t1", GAP_END, "AddWarning", "system", "ASSIGNED", "bob");
        historyRow(6, "t1", AS_OF.minusHours(1), "Complete", "bob", "COMPLETED", "bob");
        historyRow(7, "t1", AS_OF, "Terminate", "system", "TERMINATED", "bob");
        historyRow(8, "t1", AS_OF.plusHours(1), "Cancel", "system", "CANCELLED", null);

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.BACKTEST).get("t1");

        assertThat(evidence.onReplica()).isTrue();
        assertThat(evidence.existingRows()).extracting(HistoryRow::updateId).containsExactly(2L, 5L, 6L);
    }

    @Test
    void backtestKeepsATaskOnTheReplicaWhenOnlyItsRowBeforeTheGapIsVisible() {
        snapshotRow("t1");
        historyRow(1, "t1", GAP_START.minusHours(3), "Configure", "system", "UNASSIGNED", null);
        historyRow(2, "t1", GAP_START.plusHours(1), "Claim", "alice", "ASSIGNED", "alice");

        TaskEvidence evidence = repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.BACKTEST).get("t1");

        assertThat(evidence.onReplica()).isTrue();
        assertThat(evidence.existingRows()).extracting(HistoryRow::updateId).containsExactly(1L);
    }

    @Test
    void backtestTreatsATaskWhoseHistoryStartsInsideTheGapAsAbsentWithNoRows() {
        snapshotRow("created-in-gap");
        historyRow(1, "created-in-gap", GAP_START.plusMinutes(10), "Configure", "system", "UNASSIGNED", null);
        historyRow(2, "created-in-gap", GAP_END.plusHours(1), "Claim", "alice", "ASSIGNED", "alice");
        telemetry("init-1", "created-in-gap", TelemetryKind.INITIATION, GAP_START.plusMinutes(10), null, null);

        TaskEvidence evidence = repository.loadEvidence(List.of("created-in-gap"), SETTINGS, PlanMode.BACKTEST)
            .get("created-in-gap");

        assertThat(evidence.onReplica()).isFalse();
        assertThat(evidence.existingRows()).isEmpty();
        assertThat(evidence.events()).extracting(TelemetryEvent::itemId).containsExactly("init-1");
    }

    @Test
    void backtestIgnoresTheReplicaTasksTableAndRestoreModeLooksOnlyAtIt() {
        snapshotRow("t1");
        historyRow(1, "t1", GAP_START.minusHours(1), "Configure", "system", "UNASSIGNED", null);
        // No tasks row on the replica for t1: only the history says the task was there.

        assertThat(repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.BACKTEST).get("t1").onReplica()).isTrue();
        assertThat(repository.loadEvidence(List.of("t1"), SETTINGS, PlanMode.RESTORE).get("t1").onReplica()).isFalse();
    }

    @Test
    void savedPlansCanBeReadBackFieldForField() {
        PlannedRow base = plannedRow("t1", "2026-11-05T09:30:00.020", "Unclaim", PlannedRow.Template.BASE, 42L, false);
        PlannedRow snapshotRow = plannedRow("t1", "2026-11-05T10:00:00", "Claim", PlannedRow.Template.SNAPSHOT, null,
                                            true);
        PlanIssue issue = new PlanIssue("t1", "event-not-used", "CLAIM", LocalDateTime.parse("2026-11-05T10:00:00"));

        repository.save(List.of(
            new TaskPlan("t1", true, TaskPlan.Status.PLANNED, List.of(base, snapshotRow), List.of(issue), null),
            TaskPlan.unresolved("t2", false, List.of(), "no-start")));

        assertThat(work.queryForList("select * from %s.task_plan order by task_id".formatted(SCHEMA)))
            .containsExactly(
                taskPlanWithDetail("t1", true, "PLANNED", 2, null),
                taskPlanWithDetail("t2", false, "UNRESOLVED", 0, "no-start"));
        assertThat(work.queryForList("""
            select task_id, updated, update_action, updated_by, state, assignee, termination_reason,
                   termination_process, last_reconfiguration_time, reconfigure_request_time, template,
                   base_update_id, snapshot_notes, snapshot_row, confidence, rule
            from %s.planned_row order by plan_row_id""".formatted(SCHEMA)))
            .containsExactly(plannedRowValues(base, false), plannedRowValues(snapshotRow, true));
        assertThat(work.queryForList("select * from %s.plan_issue".formatted(SCHEMA)))
            .containsExactly(mapWithNulls(
                "task_id", "t1", "issue", "event-not-used", "event_kind", "CLAIM",
                "event_time", Timestamp.valueOf("2026-11-05 10:00:00")));
    }

    @Test
    void clearPlanEmptiesThePlanTablesRestartsRowNumbersAndKeepsWhatWasApplied() {
        repository.save(List.of(new TaskPlan("t1", true, TaskPlan.Status.PLANNED,
            List.of(plannedRow("t1", "2026-11-05T09:30:00", "Claim", PlannedRow.Template.BASE, 1L, false)),
            List.of(new PlanIssue("t1", "issue", "CLAIM", LocalDateTime.parse("2026-11-05T09:30:00"))), null)));
        work.update("insert into %s.applied_task (task_id, seeded, synced, rebuild_mode, task_assignments_before)"
                        .formatted(SCHEMA) + " values ('t1', false, false, 'REPLACE', '[]')");

        repository.clearPlan();

        assertThat(work.queryForObject("select count(*) from %s.task_plan".formatted(SCHEMA), Integer.class))
            .isZero();
        assertThat(work.queryForObject("select count(*) from %s.planned_row".formatted(SCHEMA), Integer.class))
            .isZero();
        assertThat(work.queryForObject("select count(*) from %s.plan_issue".formatted(SCHEMA), Integer.class))
            .isZero();
        assertThat(work.queryForObject("select count(*) from %s.applied_task".formatted(SCHEMA), Integer.class))
            .isOne();

        repository.save(List.of(new TaskPlan("t1", true, TaskPlan.Status.PLANNED,
            List.of(plannedRow("t1", "2026-11-05T09:30:00", "Claim", PlannedRow.Template.BASE, 1L, false)),
            List.of(), null)));
        assertThat(work.queryForObject("select plan_row_id from %s.planned_row".formatted(SCHEMA), Long.class))
            .isOne();
    }

    @Test
    void workAreaBuiltByAnEarlierVersionIsBroughtInLineAndTakesANewPlan() {
        // The two columns an earlier version required for every row.
        work.execute("alter table %s.task_plan add column sync_task_row boolean not null".formatted(SCHEMA));
        work.execute("alter table %s.planned_row add column source text not null".formatted(SCHEMA));

        workSchema.create();
        repository.save(List.of(new TaskPlan("t1", true, TaskPlan.Status.PLANNED,
            List.of(plannedRow("t1", "2026-11-05T09:30:00", "Claim", PlannedRow.Template.BASE, 1L, false)),
            List.of(), null)));

        assertThat(work.queryForList("""
            select column_name from information_schema.columns
            where table_schema = ? and column_name in ('sync_task_row', 'source')""", String.class, SCHEMA))
            .isEmpty();
        assertThat(work.queryForObject("select count(*) from %s.planned_row".formatted(SCHEMA), Integer.class))
            .isOne();
    }

    private Map<String, Object> taskPlanWithDetail(String taskId, boolean onReplica, String status, int rows,
                                                   String detail) {
        return mapWithNulls("task_id", taskId, "on_replica", onReplica, "status", status,
                            "planned_rows", rows, "detail", detail);
    }

    private static Map<String, Object> plannedRowValues(PlannedRow row, boolean snapshotRow) {
        return mapWithNulls(
            "task_id", row.taskId(), "updated", Timestamp.valueOf(row.updated()), "update_action", row.action(),
            "updated_by", row.updatedBy(), "state", row.state(), "assignee", row.assignee(),
            "termination_reason", row.terminationReason(), "termination_process", row.terminationProcess(),
            "last_reconfiguration_time", Timestamp.valueOf(row.lastReconfigurationTime()),
            "reconfigure_request_time", Timestamp.valueOf(row.reconfigureRequestTime()),
            "template", row.template().name(),
            "base_update_id", row.baseUpdateId() == null ? null : row.baseUpdateId().intValue(),
            "snapshot_notes", row.snapshotNotes(), "snapshot_row", snapshotRow,
            "confidence", "OBSERVED", "rule", "claim-request");
    }

    private static Map<String, Object> mapWithNulls(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }

    private static PlannedRow plannedRow(String taskId, String updated, String action, PlannedRow.Template template,
                                         Long baseUpdateId, boolean snapshotRow) {
        return new PlannedRow(taskId, LocalDateTime.parse(updated), action, "alice", "ASSIGNED", "alice",
                              "completed", "EXUI_USER_COMPLETION", LocalDateTime.parse("2026-11-05T09:00:01"),
                              LocalDateTime.parse("2026-11-05T09:00:02"), template, baseUpdateId, true, snapshotRow,
                              PlannedRow.Confidence.OBSERVED, "claim-request");
    }

    private void snapshotRow(String taskId) {
        work.update("""
            insert into %s.primary_task (task_id, data)
            values (?, jsonb_build_object(
              'task_id', ?, 'created', ?::timestamp, 'state', 'UNASSIGNED', 'last_updated_timestamp', ?::timestamp,
              'last_updated_user', 'system', 'last_updated_action', 'Configure'))""".formatted(SCHEMA),
                    taskId, taskId, Timestamp.valueOf(CREATED), Timestamp.valueOf(CREATED));
    }

    /** Inserts the replica's tasks row; its triggers also write rows nothing here wants, which are removed. */
    private void replicaTaskRow(String taskId, LocalDateTime lastUpdated) {
        replica.update("""
            insert into cft_task_db.tasks (task_id, due_date_time, created, priority_date, state,
              last_updated_timestamp, last_updated_user, last_updated_action)
            values (?, ?, ?, ?, 'UNASSIGNED', ?, 'system', 'Configure')""",
                       taskId, Timestamp.valueOf(CREATED), Timestamp.valueOf(CREATED), Timestamp.valueOf(CREATED),
                       Timestamp.valueOf(lastUpdated));
        replica.update("delete from cft_task_db.task_history where task_id = ?", taskId);
        replica.update("delete from cft_task_db.reportable_task where task_id = ?", taskId);
        replica.update("delete from cft_task_db.task_assignments where task_id = ?", taskId);
    }

    private void historyRow(int updateId, String taskId, LocalDateTime updated, String action, String user,
                            String state, String assignee) {
        replica.update("""
            insert into cft_task_db.task_history (update_id, task_id, update_action, updated_by, updated, state,
              assignee)
            values (?, ?, ?, ?, ?, ?, ?)""", updateId, taskId, action, user, Timestamp.valueOf(updated), state,
                       assignee);
    }

    private void telemetry(String itemId, String taskId, TelemetryKind kind, LocalDateTime time,
                           String actor, String assignee) {
        work.update("""
            insert into %s.telemetry_event
              (kind, item_id, task_id, event_time, actor, assignee, operation_id, item_count)
            values (?, ?, ?, ?, ?, ?, ?, 3)""".formatted(SCHEMA),
                    kind.name(), itemId, taskId, Timestamp.valueOf(time), actor, assignee,
                    "operation-" + itemId);
    }
}
