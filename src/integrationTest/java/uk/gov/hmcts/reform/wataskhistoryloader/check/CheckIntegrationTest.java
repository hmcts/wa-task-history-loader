package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.QueryResponse;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table.Column;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * CHECK against a primary and a replica that differ in every way it tells apart, started as an operator starts
 * it: with the file of case ids and the App Insights resource named in properties. App Insights itself is
 * played by a client that answers the two questions CHECK asks.
 */
@SpringBootTest(classes = Application.class)
class CheckIntegrationTest {

    private static final String SCHEMA = "check_it";
    /** The case every task of TaskChanges belongs to. */
    private static final String CASE = "1700000000000001";
    private static final String CASE_NOT_LISTED = "1700000000000002";
    private static final String CASE_WITHOUT_TASKS = "1700000000000003";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final LocalDateTime CREATED = at("08:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final List<String> TASK_TABLES =
        List.of("tasks", "task_history", "reportable_task", "task_assignments");

    @TempDir
    private static Path directory;

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private CheckStep checkStep;
    @MockitoBean
    private AppInsightsClient appInsights;

    private final JdbcTemplate primary = ReplicaDatabase.primaryJdbc();
    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private LogLines log;

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
        registry.add("history-loader.check.case-ids-file", () -> directory.resolve("cases.tsv").toString());
        registry.add("azure.application-insights.app-id", () -> "check-it");
    }

    @BeforeEach
    void setUp() throws IOException {
        ReplicaDatabase.reset();
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        Files.writeString(directory.resolve("cases.tsv"),
                          "Case ID\tReported\n" + CASE + "\tOpen\n" + CASE_WITHOUT_TASKS + "\tOpen\n");
        // Not before the application has started: starting it sets logging up afresh.
        log = new LogLines();
    }

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void saysForEveryTaskOfTheListedCasesWhereItsStateIsLost() {
        // The newest change the replica has: replication came through the gap and went on until 12:30.
        replicated(configured("in-sync"));
        replicated(claimed("in-sync"));
        replicated(change("in-sync", "COMPLETED", "Complete", at("12:30:00")));

        // Completed and terminated during the gap: the replica still has it assigned.
        replicated(configured("completed-in-gap"));
        replicated(claimed("completed-in-gap"));
        lost(change("completed-in-gap", "COMPLETED", "Complete", at("10:00:00")));
        lost(change("completed-in-gap", "TERMINATED", "Terminate", at("10:00:05")).terminated("completed", null));

        // Created during the gap: the replica never had it, so the change after the gap found no row there.
        lost(Change.of("created-in-gap", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER,
                       at("10:00:09")));
        lost(Change.of("created-in-gap", at("10:00:00"), "CANCELLED", null, "Cancel", ALICE, at("13:00:00")));

        // Cancelled after the gap and lost, although the replica has a later change of another task.
        replicated(configured("cancelled-after-gap"));
        lost(change("cancelled-after-gap", "CANCELLED", "Cancel", at("12:10:00")));

        // Cancelled after the newest change the replica has: replication has not come that far.
        replicated(configured("cancelled-just-now"));
        lost(change("cancelled-just-now", "CANCELLED", "Cancel", at("13:30:00")));

        replicated(configured("history-row-missing"));
        replicated(claimed("history-row-missing"));
        replicated(change("history-row-missing", "COMPLETED", "Complete", at("08:40:00")));
        replica.update("""
            delete from cft_task_db.task_history
            where task_id = 'history-row-missing' and update_action = 'Complete'""");

        replicated(configured("history-out-of-order"));
        replicated(claimed("history-out-of-order"));
        replicated(change("history-out-of-order", "COMPLETED", "Complete", at("08:40:00")));
        replica.update("""
            insert into cft_task_db.task_history (task_id, case_id, state, update_action, updated)
            values ('history-out-of-order', ?, 'ASSIGNED', 'Claim', ?)""", CASE, Timestamp.valueOf(at("08:45:00")));

        replicated(configured("no-report-record"));
        replica.update("delete from cft_task_db.reportable_task where task_id = 'no-report-record'");

        replicated(configured("report-record-stale"));
        replicated(claimed("report-record-stale"));
        replicated(change("report-record-stale", "COMPLETED", "Complete", at("08:40:00")));
        replica.update("""
            update cft_task_db.reportable_task set state = 'ASSIGNED' where task_id = 'report-record-stale'""");

        // Out of sync as well, but its case is not in the file.
        lost(configured("task-of-another-case"));
        primary.update("update cft_task_db.tasks set case_id = ? where task_id = 'task-of-another-case'",
                       CASE_NOT_LISTED);
        // App Insights has the claim the replica received, and the two requests it never heard of.
        when(appInsights.query(argThat(kql -> kql != null && kql.contains("\nrequests\n")))).thenReturn(result(
            List.of("timestamp", "task_id", "name", "resultCode"),
            List.of(List.of("2026-11-05T08:29:59.900Z", "completed-in-gap", "POST /task/{task-id}/claim", "204"),
                    List.of("2026-11-05T09:59:59.500Z", "completed-in-gap", "POST /task/{task-id}/complete", "204"),
                    List.of("2026-11-05T10:00:04Z", "completed-in-gap", "DELETE /task/{task-id}", "204"))));
        when(appInsights.query(argThat(kql -> kql != null && kql.contains("\ntraces\n")))).thenReturn(result(
            List.of("on_day", "logged", "times", "first_time", "last_time"),
            List.of(List.of("2026-11-05T00:00:00Z", "TASK_REPLICATION_ERROR: Task replication not found", 310,
                            "2026-11-05T09:00:20Z", "2026-11-05T11:59:40Z"),
                    List.of("2026-11-05T00:00:00Z", "Created logical replication slot main_slot_v1", 1,
                            "2026-11-05T12:00:00Z", "2026-11-05T12:00:00Z"))));
        final List<String> replicaBefore = everyRow(replica);

        checkStep.run();

        assertThat(String.join("\n", log.lines()))
            .containsSubsequence(
                "Checked 2 cases: tasks on the primary 9, in sync 1, not in sync 8",
                "The replication gap is set as 2026-11-05T09:00 to 2026-11-05T12:00",
                "The newest change the replica has of any task was made at 2026-11-05T12:30. It is now ",
                "== Tasks by case ==",
                "case " + CASE + ": tasks 9, in sync 1, not in sync 8",
                "case " + CASE_WITHOUT_TASKS + ": the primary has no task for it",
                "== IN_SYNC: 1 of 9 tasks.",
                "== REPLICA_BEHIND: 1 of 9 tasks.",
                "The changes missing on the replica were made from 2026-11-05T13:30 to 2026-11-05T13:30",
                "task cancelled-just-now: primary CANCELLED",
                "== LOST_IN_GAP: 2 of 9 tasks.",
                "The changes missing on the replica were made from 2026-11-05T10:00 to 2026-11-05T10:00:05",
                "task completed-in-gap: primary TERMINATED (completed), created at 2026-11-05T08:00, last changed"
                    + " by Terminate at 2026-11-05T10:00:05; replica tasks ASSIGNED at 2026-11-05T08:30,"
                    + " task_history ASSIGNED at 2026-11-05T08:30, reportable_task ASSIGNED at 2026-11-05T08:30",
                "task created-in-gap: primary CANCELLED, created at 2026-11-05T10:00, last changed by Cancel at"
                    + " 2026-11-05T13:00; replica tasks has no row, task_history has no row, reportable_task has"
                    + " no row",
                "== LOST_OUTSIDE_GAP: 1 of 9 tasks.",
                "The changes missing on the replica were made from 2026-11-05T12:10 to 2026-11-05T12:10",
                "task cancelled-after-gap: primary CANCELLED",
                "replica tasks UNASSIGNED at 2026-11-05T08:00:10",
                "== HISTORY_ROW_MISSING: 1 of 9 tasks.",
                "task history-row-missing: primary COMPLETED",
                "replica tasks COMPLETED at 2026-11-05T08:40, task_history ASSIGNED at 2026-11-05T08:30",
                "== HISTORY_OUT_OF_ORDER: 1 of 9 tasks.",
                "task history-out-of-order: primary COMPLETED",
                "replica tasks COMPLETED at 2026-11-05T08:40, task_history ASSIGNED at 2026-11-05T08:45",
                "== NO_REPORT_RECORD: 1 of 9 tasks.",
                "task no-report-record: primary UNASSIGNED",
                "task_history UNASSIGNED at 2026-11-05T08:00:10, reportable_task has no row",
                "== REPORT_RECORD_STALE: 1 of 9 tasks.",
                "task report-record-stale: primary COMPLETED",
                "task_history COMPLETED at 2026-11-05T08:40, reportable_task ASSIGNED at",
                "== Each task's last change in the order the primary made them: what reached the replica",
                "arrived: changes 7, made from 2026-11-05T08:00:10 to 2026-11-05T08:40, history rows ",
                "MISSING: changes 3, made from 2026-11-05T10:00 to 2026-11-05T12:10",
                "arrived: changes 1, made from 2026-11-05T12:30 to 2026-11-05T12:30, history rows ",
                "MISSING: changes 1, made from 2026-11-05T13:30 to 2026-11-05T13:30",
                "== App Insights: what Task Management did to these tasks after the last change the replica has",
                "task completed-in-gap: 2026-11-05T09:59:59.500 POST /task/{task-id}/complete, answered HTTP 204",
                "task completed-in-gap: 2026-11-05T10:00:04 DELETE /task/{task-id}, answered HTTP 204",
                // From the oldest change the replica has of a task not in sync until now.
                "== App Insights: what Task Management logged about replication from 2026-11-05T08:00:10 to ",
                "2026-11-05T09:00:20 to 2026-11-05T11:59:40: 310 x TASK_REPLICATION_ERROR: Task replication not"
                    + " found",
                "2026-11-05T12:00 to 2026-11-05T12:00: 1 x Created logical replication slot main_slot_v1")
            .doesNotContain("task in-sync:")
            .doesNotContain("/claim")
            .doesNotContain("task-of-another-case");
        assertThat(everyRow(replica)).isEqualTo(replicaBefore);
    }

    private static QueryResponse result(List<String> columns, List<List<Object>> rows) {
        List<Column> named = columns.stream().map(name -> new Column(name, "string")).toList();
        return new QueryResponse(List.of(new Table("PrimaryResult", named, rows)), null);
    }

    private static Change configured(String taskId) {
        return Change.of(taskId, CREATED, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10"));
    }

    private static Change claimed(String taskId) {
        return change(taskId, "ASSIGNED", "Claim", at("08:30:00"));
    }

    private static Change change(String taskId, String state, String action, LocalDateTime at) {
        return Change.of(taskId, CREATED, state, ALICE, action, ALICE, at);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }

    private static List<String> everyRow(JdbcTemplate jdbc) {
        return TASK_TABLES.stream()
            .flatMap(table -> jdbc.queryForList(
                "select '%1$s ' || to_jsonb(r)::text from cft_task_db.%1$s r order by 1".formatted(table),
                String.class).stream())
            .toList();
    }
}
