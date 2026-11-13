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
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.FAILED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.INSERTED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SEEDED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SKIPPED_REPLICA_CHANGED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SYNCED;
import static uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode.MERGE;
import static uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode.REPLACE;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * APPLY and ROLLBACK of single tasks against the real replica schema, with the plan and the audit in a
 * separate work database. Plan rows are written straight into the work tables so each case states exactly
 * what the plan said.
 */
@SpringBootTest(classes = Application.class)
@SuppressWarnings({"PMD.TooManyMethods", "PMD.GodClass"})
class TaskRestorerIntegrationTest {

    private static final String SCHEMA = "task_restorer_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String BOB = "22222222-2222-2222-2222-222222222222";
    private static final String NO_DETAIL = null;

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private PrimaryTaskSnapshotStep snapshotStep;
    @Autowired
    private ApplyRepository applyRepository;
    @Autowired
    private TaskRestorer taskRestorer;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate primary = ReplicaDatabase.primaryJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
        // Decided when the application starts: the replica's connections accept writes only with this set.
        registry.add("history-loader.apply.enabled", () -> true);
        // Short, so the case of a locked task does not wait long.
        registry.add("history-loader.apply.lock-timeout", () -> "300ms");
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setMode(LoaderProperties.Mode.RESTORE);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
    }

    // ------------------------------------------------------------------------------ what is offered

    @Test
    void onlyPlannedTasksAreOfferedPagedInTaskIdOrder() {
        for (String taskId : List.of("b-planned", "done", "deferred", "a-planned", "c-planned")) {
            presentTaskWithLostClaim(taskId);
        }
        snapshotStep.run();
        planTask("done", true, true, "NOTHING_TO_DO");
        planTask("deferred", false, true, "DEFERRED");
        for (String taskId : List.of("b-planned", "a-planned", "c-planned")) {
            planTask(taskId, true, false, "PLANNED");
        }

        assertThat(applyRepository.nextPlanned("", 2)).extracting(PlannedTask::taskId)
            .containsExactly("a-planned", "b-planned");
        assertThat(applyRepository.nextPlanned("b-planned", 2)).extracting(PlannedTask::taskId)
            .containsExactly("c-planned");
        assertThat(applyRepository.nextPlanned("c-planned", 2)).isEmpty();
    }

    // ------------------------------------------------------------------------------ skipped tasks

    @Test
    void taskPlannedAsAbsentThatIsNowOnTheReplicaIsSkippedAndNothingChanges() {
        presentTaskWithLostClaim("arrived");
        snapshotStep.run();
        planTask("arrived", false, true, "PLANNED");
        plannedRow("arrived", "10:00:00", "Claim", ALICE, "ASSIGNED", ALICE, "SNAPSHOT", null, true);
        Map<String, List<Map<String, Object>>> before = state();

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(SKIPPED_REPLICA_CHANGED, 1));
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void taskPlannedAsPresentThatIsNotOnTheReplicaIsSkippedAndNothingChanges() {
        lost(Change.of("vanished", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        snapshotStep.run();
        planTask("vanished", true, false, "PLANNED");
        plannedRow("vanished", "10:00:09", "Configure", SYSTEM_USER, "UNASSIGNED", null, "SNAPSHOT", null, true);
        Map<String, List<Map<String, Object>>> before = state();

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(SKIPPED_REPLICA_CHANGED, 1));
        assertThat(state()).isEqualTo(before);
    }

    // ------------------------------------------------------------------------------ failure isolation

    @Test
    void missingBaseRowFailsThatTaskAloneAndLeavesItsHistoryAndReportRecordUntouched() {
        presentTaskWithLostClaim("broken");
        newTaskWithLostConfigure("healthy");
        snapshotStep.run();
        planTask("broken", true, false, "PLANNED");
        plannedRow("broken", "10:00:00", "Claim", ALICE, "ASSIGNED", ALICE, "BASE", 987_654L, false);
        planSeedFromSnapshot("healthy");
        List<Map<String, Object>> historyBefore = history("broken");
        Map<String, Object> reportBefore = reportRow("broken");
        List<Map<String, Object>> assignmentsBefore = assignments("broken");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(FAILED, 1, SEEDED, 1));
        assertThat(work.queryForList("select task_id, step, message from %s.apply_failure".formatted(SCHEMA)))
            .singleElement()
            .satisfies(failure -> {
                assertThat(failure).containsEntry("task_id", "broken").containsEntry("step", "APPLY");
                assertThat((String) failure.get("message")).contains("history row");
            });
        assertThat(history("broken")).isEqualTo(historyBefore);
        assertThat(reportRow("broken")).isEqualTo(reportBefore);
        assertThat(assignments("broken")).isEqualTo(assignmentsBefore);
        assertThat(count("applied_task", "broken")).isZero();
        assertThat(status("broken")).isEqualTo("PLANNED");
        assertThat(history("healthy")).extracting(row -> row.get("update_action")).containsExactly("Configure");
        assertThat(status("healthy")).isEqualTo("APPLIED");
    }

    // ------------------------------------------------------------------------------ what a row is made of

    @Test
    void insertedRowTakesWhatTheEventChangedFromThePlanAndEverythingElseFromTheRowItCopies() {
        long baseId = presentTaskWithLostUnclaimAndClaim("copied");
        replica.update("update cft_task_db.task_history set title = 'title before the gap' where update_id = ?",
                       baseId);
        primary.update("update cft_task_db.tasks set title = 'title on the primary' where task_id = 'copied'");
        snapshotStep.run();
        planLostUnclaimAndClaim("copied", baseId);

        applyPlanned(REPLACE);

        assertThat(history("copied"))
            .extracting(row -> row.get("update_action"), row -> row.get("assignee"), row -> row.get("title"),
                        row -> row.get("task_name"), row -> row.get("created"))
            .containsExactly(
                tuple("Configure", null, null, "Review application", ts("08:00:00")),
                tuple("Claim", ALICE, "title before the gap", "Review application", ts("08:00:00")),
                tuple("Unclaim", null, "title before the gap", "Review application", ts("08:00:00")),
                tuple("Claim", BOB, "title before the gap", "Review application", ts("08:00:00")),
                tuple("Complete", BOB, null, "Review application", ts("08:00:00")));
    }

    @Test
    void rowThatFollowsAWarningTakesItsNotesFromThePrimaryRowAndTheRestFromTheRowItCopies() {
        long baseId = presentTaskWithLostUnclaimAndClaim("warned");
        replica.update("update cft_task_db.task_history set title = 'title before the gap' where update_id = ?",
                       baseId);
        primary.update("""
            update cft_task_db.tasks
            set title = 'title on the primary', has_warnings = true, notes = '[{"code": "TA01"}]'::jsonb
            where task_id = 'warned'""");
        snapshotStep.run();
        planTask("warned", true, false, "PLANNED");
        plannedRow("warned", "09:30:00.020", "Unclaim", ALICE, "UNASSIGNED", null, "BASE", baseId, false, false);
        plannedRow("warned", "10:00:00.030", "Claim", BOB, "ASSIGNED", BOB, "BASE", baseId, true, false);

        applyPlanned(REPLACE);

        assertThat(replica.queryForList("""
            select update_action, title, has_warnings, notes -> 0 ->> 'code' as warning
            from cft_task_db.task_history
            where task_id = 'warned' and updated between ? and ? order by updated""",
                                        ts("09:00:00"), ts("12:00:00")))
            .extracting(row -> row.get("update_action"), row -> row.get("title"), row -> row.get("has_warnings"),
                        row -> row.get("warning"))
            .containsExactly(
                tuple("Unclaim", "title before the gap", false, null),
                tuple("Claim", "title before the gap", true, "TA01"));
    }

    // ------------------------------------------------------------------------------ rebuild modes

    @Test
    void mergeKeepsTheExistingReportRecordAndAssignmentIds() {
        long baseId = presentTaskWithLostUnclaimAndClaim("merged");
        snapshotStep.run();
        planLostUnclaimAndClaim("merged", baseId);
        Object reportUpdateId = reportRow("merged").get("update_id");
        List<Object> assignmentIds = assignmentIds("merged");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(MERGE);

        assertThat(outcomes).isEqualTo(Map.of(INSERTED, 1));
        assertThat(history("merged")).extracting(row -> row.get("update_action"))
            .containsExactly("Configure", "Claim", "Unclaim", "Claim", "Complete");
        assertThat(reportRow("merged")).containsEntry("update_id", reportUpdateId);
        assertThat(assignmentIds("merged")).containsAll(assignmentIds);
    }

    @Test
    void replaceBuildsTheReportRecordAndAssignmentsAgainFromTheCompletedHistory() {
        long baseId = presentTaskWithLostUnclaimAndClaim("replaced");
        snapshotStep.run();
        planLostUnclaimAndClaim("replaced", baseId);
        Object reportUpdateId = reportRow("replaced").get("update_id");
        List<Object> assignmentIds = assignmentIds("replaced");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(INSERTED, 1));
        assertThat(count("cft_task_db.reportable_task", "replaced", replica)).isOne();
        assertThat(reportRow("replaced")).containsEntry("number_of_reassignments", 1)
            .doesNotContainEntry("update_id", reportUpdateId);
        assertThat(assignmentSummary("replaced")).containsExactly(
            List.of(ALICE, ts("08:30:00"), ts("09:30:00.020")),
            List.of(BOB, ts("10:00:00.030"), ts("12:30:00")));
        assertThat(assignmentIds("replaced")).doesNotContainAnyElementsOf(assignmentIds);
    }

    @Test
    void bothRebuildModesKeepTheOriginalReportRecordsInTheAuditEvenWhenTheTaskIsAppliedTwice() {
        for (RebuildMode mode : List.of(MERGE, REPLACE)) {
            String taskId = "twice-" + mode.name().toLowerCase();
            long baseId = presentTaskWithLostUnclaimAndClaim(taskId);
            snapshotStep.run();
            planLostUnclaimAndClaim(taskId, baseId);
            final String reportOriginal = replica.queryForObject(
                "select to_jsonb(r)::text from cft_task_db.reportable_task r where task_id = ?", String.class,
                taskId);
            final String assignmentsOriginal = replica.queryForObject("""
                select jsonb_agg(to_jsonb(a) order by a.assignment_id)::text
                from cft_task_db.task_assignments a where task_id = ?""", String.class, taskId);

            applyPlanned(mode);
            work.update("update %s.task_plan set status = 'PLANNED' where task_id = ?".formatted(SCHEMA), taskId);
            applyPlanned(mode);

            assertThat(work.queryForObject("""
                select reportable_task_before = cast(? as jsonb) and task_assignments_before = cast(? as jsonb)
                from %s.applied_task where task_id = ?""".formatted(SCHEMA),
                                           Boolean.class, reportOriginal, assignmentsOriginal, taskId))
                .as("original report records are the ones kept after applying twice in %s mode", mode)
                .isTrue();
        }
    }

    // ------------------------------------------------------------------------------ replica moved on

    @Test
    void whenTheReplicaRowHasMovedOnTheSnapshotRowIsInsertedAsHistoryAndTheTasksRowIsNotOverwritten() {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("moved-on", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of("moved-on", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
        snapshotStep.run();
        replicated(Change.of("moved-on", created, "COMPLETED", ALICE, "Complete", ALICE, at("12:30:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        planTask("moved-on", true, true, "PLANNED");
        plannedRow("moved-on", "10:00:00", "Claim", ALICE, "ASSIGNED", ALICE, "SNAPSHOT", null, true);
        Map<String, Object> tasksRowBefore = replica.queryForMap(
            "select * from cft_task_db.tasks where task_id = 'moved-on'");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(INSERTED, 1));
        assertThat(replica.queryForMap("select * from cft_task_db.tasks where task_id = 'moved-on'"))
            .isEqualTo(tasksRowBefore);
        assertThat(history("moved-on"))
            .extracting(row -> row.get("update_action"), row -> row.get("updated"), row -> row.get("assignee"))
            .containsExactly(
                tuple("Configure", ts("08:00:10"), null),
                tuple("Claim", ts("10:00:00"), ALICE),
                tuple("Complete", ts("12:30:00"), ALICE));
        Object insertedId = history("moved-on").get(1).get("update_id");
        assertThat(work.queryForList("select update_id, via from %s.applied_row where task_id = 'moved-on'"
                                         .formatted(SCHEMA)))
            .containsExactly(Map.of("update_id", insertedId, "via", "INSERT"));
        assertThat(work.queryForMap("select seeded, synced from %s.applied_task where task_id = 'moved-on'"
                                        .formatted(SCHEMA)))
            .isEqualTo(Map.of("seeded", false, "synced", false));
    }

    // ------------------------------------------------------------------------------ copying the tasks row

    @Test
    void seededTaskRecordsTheRowItsTriggerWroteAsApplied() {
        newTaskWithLostConfigure("seeded");
        snapshotStep.run();
        planSeedFromSnapshot("seeded");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(SEEDED, 1));
        assertThat(replica.queryForMap("select * from cft_task_db.tasks where task_id = 'seeded'"))
            .containsAllEntriesOf(primary.queryForMap("select * from cft_task_db.tasks where task_id = 'seeded'"));
        List<Map<String, Object>> historyRows = history("seeded");
        assertThat(historyRows).hasSize(1);
        assertThat(work.queryForList("select update_id, via from %s.applied_row where task_id = 'seeded'"
                                         .formatted(SCHEMA)))
            .containsExactly(Map.of("update_id", historyRows.getFirst().get("update_id"), "via", "TRIGGER"));
        assertThat(work.queryForMap("select seeded, synced from %s.applied_task where task_id = 'seeded'"
                                        .formatted(SCHEMA)))
            .isEqualTo(Map.of("seeded", true, "synced", false));
        assertThat(count("cft_task_db.reportable_task", "seeded", replica)).isOne();
        assertThat(status("seeded")).isEqualTo("APPLIED");
    }

    @Test
    void syncedTaskTakesThePrimaryRowAndKeepsWhatOnlyTheReplicaHas() {
        presentTaskWithLostClaim("synced");
        Timestamp refreshRequested = ts("11:11:11");
        replica.update("update cft_task_db.tasks set report_refresh_request_time = ? where task_id = 'synced'",
                       refreshRequested);
        replica.update("delete from cft_task_db.task_history where task_id = 'synced' and update_id > ?",
                       replica.queryForObject("select min(update_id) from cft_task_db.task_history"
                                                  + " where task_id = 'synced'", Long.class));
        snapshotStep.run();
        planTask("synced", true, true, "PLANNED");
        plannedRow("synced", "10:00:00", "Claim", ALICE, "ASSIGNED", ALICE, "SNAPSHOT", null, true);

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(SYNCED, 1));
        assertThat(replica.queryForMap("select * from cft_task_db.tasks where task_id = 'synced'"))
            .containsAllEntriesOf(primary.queryForMap("select * from cft_task_db.tasks where task_id = 'synced'"))
            .containsEntry("report_refresh_request_time", refreshRequested);
        assertThat(history("synced")).extracting(row -> row.get("update_action"))
            .containsExactly("Configure", "Claim");
    }

    // ------------------------------------------------------------------------------ rollback

    @Test
    void rollbackOfAnUpdatedTaskRestoresItsOriginalRowsAndRemovesTheAuditRows() {
        long baseId = presentTaskWithLostUnclaimAndClaim("rolled");
        snapshotStep.run();
        planLostUnclaimAndClaim("rolled", baseId);
        final List<Map<String, Object>> historyOriginal = history("rolled");
        final Map<String, Object> reportOriginal = reportRow("rolled");
        final List<Map<String, Object>> assignmentsOriginal = assignments("rolled");
        applyPlanned(REPLACE);
        assertThat(history("rolled")).hasSize(5);

        assertThat(rollBackApplied()).isEqualTo(1);

        assertThat(history("rolled")).isEqualTo(historyOriginal);
        assertThat(withoutRefreshStamps(reportRow("rolled"))).isEqualTo(withoutRefreshStamps(reportOriginal));
        assertThat(assignments("rolled").stream().map(TaskRestorerIntegrationTest::withoutRefreshStamps).toList())
            .isEqualTo(assignmentsOriginal.stream().map(TaskRestorerIntegrationTest::withoutRefreshStamps).toList());
        for (String table : List.of("applied_task", "applied_row")) {
            assertThat(count(table, "rolled")).as(table).isZero();
        }
    }

    @Test
    void rollingBackTwiceDoesNothingTheSecondTime() {
        long baseId = presentTaskWithLostUnclaimAndClaim("twice-rolled");
        snapshotStep.run();
        planLostUnclaimAndClaim("twice-rolled", baseId);
        applyPlanned(REPLACE);
        rollBackApplied();
        Map<String, List<Map<String, Object>>> afterFirst = state();

        assertThat(rollBackApplied()).isZero();

        assertThat(state()).isEqualTo(afterFirst);
    }

    @Test
    void rollbackOfASeededTaskRemovesEverythingTheReplicaHoldsForIt() {
        newTaskWithLostConfigure("seeded");
        snapshotStep.run();
        planSeedFromSnapshot("seeded");
        applyPlanned(REPLACE);

        assertThat(rollBackApplied()).isEqualTo(1);

        for (String table : List.of("cft_task_db.tasks", "cft_task_db.task_history", "cft_task_db.reportable_task",
                                    "cft_task_db.task_assignments")) {
            assertThat(count(table, "seeded", replica)).as(table).isZero();
        }
        assertThat(count("applied_task", "seeded")).isZero();
    }

    @Test
    void rollbackOfASyncedTaskRemovesInsertedRowsButKeepsTheTriggerRowAndTheUpdatedTasksRow() {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of("synced", created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of("synced", created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
        long baseId = replica.queryForObject(
            "select update_id from cft_task_db.task_history where task_id = 'synced'", Long.class);
        snapshotStep.run();
        planTask("synced", true, true, "PLANNED");
        plannedRow("synced", "09:30:00", "AddWarning", SYSTEM_USER, "UNASSIGNED", null, "BASE", baseId, false);
        plannedRow("synced", "10:00:00", "Claim", ALICE, "ASSIGNED", ALICE, "SNAPSHOT", null, true);
        assertThat(applyPlanned(REPLACE)).isEqualTo(Map.of(SYNCED, 1));
        assertThat(work.queryForList("select via from %s.applied_row where task_id = 'synced' order by via"
                                         .formatted(SCHEMA), String.class))
            .containsExactly("INSERT", "TRIGGER");

        assertThat(rollBackApplied()).isEqualTo(1);

        assertThat(history("synced")).extracting(row -> row.get("update_action"))
            .containsExactly("Configure", "Claim");
        assertThat(replica.queryForMap("select state, assignee, last_updated_action from cft_task_db.tasks"
                                           + " where task_id = 'synced'"))
            .isEqualTo(Map.of("state", "ASSIGNED", "assignee", ALICE, "last_updated_action", "Claim"));
        assertThat(count("cft_task_db.reportable_task", "synced", replica)).isOne();
        assertThat(reportRow("synced")).containsEntry("state", "ASSIGNED").containsEntry("assignee", ALICE);
        assertThat(count("applied_task", "synced")).isZero();
        assertThat(count("applied_row", "synced")).isZero();
    }

    // ------------------------------------------------------------------------------ changed since the snapshot

    @Test
    void createdTaskThatThePrimaryHasChangedOrDroppedSinceTheSnapshotIsTakenOutAgainAndTheOthersStayApplied() {
        newTaskWithLostConfigure("seed-changed");
        newTaskWithLostConfigure("seed-gone");
        newTaskWithLostConfigure("seed-kept");
        final long baseId = presentTaskWithLostUnclaimAndClaim("present");
        snapshotStep.run();
        planSeedFromSnapshot("seed-changed");
        planSeedFromSnapshot("seed-gone");
        planSeedFromSnapshot("seed-kept");
        planLostUnclaimAndClaim("present", baseId);
        lost(Change.of("seed-changed", at("10:00:00"), "ASSIGNED", ALICE, "Claim", ALICE, at("13:00:00")));
        primary.update("delete from cft_task_db.tasks where task_id = 'seed-gone'");

        Map<ApplyOutcome, Integer> outcomes = applyPlanned(REPLACE);

        assertThat(outcomes).isEqualTo(Map.of(DEFERRED_CHANGED_SINCE_SNAPSHOT, 2, SEEDED, 1, INSERTED, 1));
        for (String taskId : List.of("seed-changed", "seed-gone")) {
            for (String table : List.of("cft_task_db.tasks", "cft_task_db.task_history",
                                        "cft_task_db.reportable_task", "cft_task_db.task_assignments")) {
                assertThat(count(table, taskId, replica)).as(table + " for " + taskId).isZero();
            }
            assertThat(count("applied_task", taskId)).isZero();
            assertThat(count("applied_row", taskId)).isZero();
            assertThat(work.queryForMap("select status, detail from %s.task_plan where task_id = ?"
                                            .formatted(SCHEMA), taskId))
                .isEqualTo(Map.of("status", "DEFERRED", "detail", ApplyRepository.CHANGED_SINCE_SNAPSHOT));
        }
        assertThat(status("seed-kept")).isEqualTo("APPLIED");
        assertThat(count("cft_task_db.tasks", "seed-kept", replica)).isOne();
        assertThat(status("present")).isEqualTo("APPLIED");
        assertThat(history("present")).hasSize(5);
    }

    // ------------------------------------------------------------------------------ locking

    @Test
    void taskRowLockedByAnotherConnectionFailsTheTaskAndApplyingAgainAfterTheCommitSucceeds()
        throws SQLException {
        long baseId = presentTaskWithLostUnclaimAndClaim("locked");
        snapshotStep.run();
        planLostUnclaimAndClaim("locked", baseId);
        List<Map<String, Object>> historyBefore = history("locked");

        try (Connection other = DriverManager.getConnection(
            ReplicaDatabase.replica().getJdbcUrl(), ReplicaDatabase.replica().getUsername(),
            ReplicaDatabase.replica().getPassword())) {
            other.setAutoCommit(false);
            other.createStatement().execute("select 1 from cft_task_db.tasks where task_id = 'locked' for update");

            Map<ApplyOutcome, Integer> blocked = applyPlanned(REPLACE);

            assertThat(blocked).isEqualTo(Map.of(FAILED, 1));
            assertThat(work.queryForList("select task_id, step, message from %s.apply_failure".formatted(SCHEMA)))
                .singleElement()
                .satisfies(failure -> {
                    assertThat(failure).containsEntry("task_id", "locked").containsEntry("step", "APPLY");
                    assertThat((String) failure.get("message")).contains("lock timeout");
                });
            assertThat(history("locked")).isEqualTo(historyBefore);
            other.commit();
        }

        Map<ApplyOutcome, Integer> retried = applyPlanned(REPLACE);

        assertThat(retried).isEqualTo(Map.of(INSERTED, 1));
        assertThat(history("locked")).hasSize(5);
    }

    // ------------------------------------------------------------------------------ scenario builders

    /** A task the replica has, whose claim during the gap was lost (the replica never saw it). */
    private void presentTaskWithLostClaim(String taskId) {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        lost(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00")));
    }

    /** A task created during the gap: the primary has it, the replica never received it. */
    private void newTaskWithLostConfigure(String taskId) {
        lost(Change.of(taskId, at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
    }

    /**
     * Alice claims at 08:30 (replicated). During the gap she unclaims and Bob claims (both lost). Bob completes
     * after the gap (replicated). Returns the update_id of the replica's last row before the gap, Alice's claim.
     */
    private long presentTaskWithLostUnclaimAndClaim(String taskId) {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:30:00")));
        lost(Change.of(taskId, created, "UNASSIGNED", null, "Unclaim", ALICE, at("09:30:00.020")));
        lost(Change.of(taskId, created, "ASSIGNED", BOB, "Claim", BOB, at("10:00:00.030")));
        replicated(Change.of(taskId, created, "COMPLETED", BOB, "Complete", BOB, at("12:30:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        return replica.queryForObject(
            "select update_id from cft_task_db.task_history where task_id = ? and update_action = 'Claim'",
            Long.class, taskId);
    }

    private void planLostUnclaimAndClaim(String taskId, long baseUpdateId) {
        planTask(taskId, true, false, "PLANNED");
        plannedRow(taskId, "09:30:00.020", "Unclaim", ALICE, "UNASSIGNED", null, "BASE", baseUpdateId, false);
        plannedRow(taskId, "10:00:00.030", "Claim", BOB, "ASSIGNED", BOB, "BASE", baseUpdateId, false);
    }

    private void planSeedFromSnapshot(String taskId) {
        planTask(taskId, false, true, "PLANNED");
        plannedRow(taskId, "10:00:09", "Configure", SYSTEM_USER, "UNASSIGNED", null, "SNAPSHOT", null, true);
    }

    private Map<ApplyOutcome, Integer> applyPlanned(RebuildMode mode) {
        Map<ApplyOutcome, Integer> outcomes = new EnumMap<>(ApplyOutcome.class);
        for (PlannedTask task : applyRepository.nextPlanned("", ApplyRepository.PAGE_SIZE)) {
            outcomes.merge(taskRestorer.apply(task, mode), 1, Integer::sum);
        }
        return outcomes;
    }

    /** Rolls back every task the audit lists and returns how many there were. */
    private int rollBackApplied() {
        List<AppliedTask> applied = applyRepository.nextApplied("", ApplyRepository.PAGE_SIZE);
        applied.forEach(task -> assertThat(taskRestorer.rollback(task)).as("rollback of " + task.taskId()).isTrue());
        return applied.size();
    }

    private void planTask(String taskId, boolean onReplica, boolean syncTaskRow, String status) {
        work.update("""
            insert into %s.task_plan (task_id, on_replica, status, sync_task_row, planned_rows, detail)
            values (?, ?, ?, ?, 0, ?)""".formatted(SCHEMA), taskId, onReplica, status, syncTaskRow, NO_DETAIL);
    }

    private void plannedRow(String taskId, String time, String action, String user, String state, String assignee,
                            String template, Long baseUpdateId, boolean snapshotRow) {
        plannedRow(taskId, time, action, user, state, assignee, template, baseUpdateId, false, snapshotRow);
    }

    private void plannedRow(String taskId, String time, String action, String user, String state, String assignee,
                            String template, Long baseUpdateId, boolean snapshotNotes, boolean snapshotRow) {
        work.update("""
            insert into %s.planned_row
              (task_id, updated, update_action, updated_by, state, assignee, template, base_update_id,
               snapshot_notes, snapshot_row, source, confidence, rule)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RULE', 'INFERRED', 'test')""".formatted(SCHEMA),
                    taskId, ts(time), action, user, state, assignee, template, baseUpdateId, snapshotNotes,
                    snapshotRow);
    }

    // ------------------------------------------------------------------------------ reading state

    private List<Map<String, Object>> history(String taskId) {
        return replica.queryForList(
            "select * from cft_task_db.task_history where task_id = ? order by updated, update_id", taskId);
    }

    private Map<String, Object> reportRow(String taskId) {
        return replica.queryForMap("select * from cft_task_db.reportable_task where task_id = ?", taskId);
    }

    private List<Map<String, Object>> assignments(String taskId) {
        return replica.queryForList(
            "select * from cft_task_db.task_assignments where task_id = ? order by assignment_id", taskId);
    }

    private List<Object> assignmentIds(String taskId) {
        return assignments(taskId).stream().map(row -> row.get("assignment_id")).toList();
    }

    private List<List<Object>> assignmentSummary(String taskId) {
        return replica.queryForList(
            "select assignee, assignment_start, assignment_end from cft_task_db.task_assignments"
                + " where task_id = ? order by assignment_start", taskId)
            .stream()
            .map(row -> List.of(row.get("assignee"), row.get("assignment_start"), row.get("assignment_end")))
            .toList();
    }

    private String status(String taskId) {
        return work.queryForObject(
            "select status from %s.task_plan where task_id = ?".formatted(SCHEMA), String.class, taskId);
    }

    /** Rows a work table holds for a task. */
    private int count(String workTable, String taskId) {
        return count(SCHEMA + "." + workTable, taskId, work);
    }

    private static int count(String table, String taskId, JdbcTemplate jdbc) {
        return jdbc.queryForObject("select count(*) from " + table + " where task_id = ?", Integer.class, taskId);
    }

    /** Every table APPLY or ROLLBACK can change, on the replica and in the work database, in a stable order. */
    private Map<String, List<Map<String, Object>>> state() {
        Map<String, List<Map<String, Object>>> state = new LinkedHashMap<>();
        Stream.of("cft_task_db.tasks task_id", "cft_task_db.task_history update_id",
                  "cft_task_db.reportable_task task_id", "cft_task_db.task_assignments assignment_id")
            .map(spec -> spec.split(" "))
            .forEach(spec -> state.put(spec[0], replica.queryForList(
                "select * from " + spec[0] + " order by " + spec[1])));
        Stream.of("task_plan task_id", "applied_task task_id", "applied_row update_id", "apply_failure task_id")
            .map(spec -> spec.split(" "))
            .forEach(spec -> state.put(spec[0], work.queryForList(
                "select * from " + SCHEMA + "." + spec[0] + " order by " + spec[1])));
        return state;
    }

    /** The report functions stamp the time they last ran; everything else must come back as it was. */
    private static Map<String, Object> withoutRefreshStamps(Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.keySet().removeIf(column -> column.contains("refresh"));
        return copy;
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }

    private static Timestamp ts(String time) {
        return Timestamp.valueOf(at(time));
    }
}
