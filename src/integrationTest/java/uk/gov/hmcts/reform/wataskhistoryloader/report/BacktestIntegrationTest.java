package uk.gov.hmcts.reform.wataskhistoryloader.report;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.QueryResponse;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * A back-test over real history made by the replica's own triggers. The gap is an intact period: the test
 * knows the true rows, so it can say how many the rebuild recovers, and that replica data is never touched.
 * history-loader.apply.real-replica is left unset, as it is for every run that is not meant to change the
 * replica, so the replica's connections refuse writes. The App Insights records are put in the work database
 * directly, so the query API answers with nothing.
 */
@SpringBootTest(classes = Application.class)
class BacktestIntegrationTest {

    private static final String SCHEMA = "backtest_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final LocalDateTime AS_OF = LocalDateTime.parse("2026-11-06T00:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final List<String> REPLICA_TABLES = List.of(
        "cft_task_db.task_history update_id", "cft_task_db.tasks task_id", "cft_task_db.reportable_task task_id",
        "cft_task_db.task_assignments assignment_id");

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private BacktestStep backtestStep;
    @MockitoBean
    private AppInsightsClient appInsights;
    @Autowired
    @Qualifier("replicaJdbc")
    private NamedParameterJdbcTemplate replicaJdbc;
    @Autowired
    @Qualifier("replicaTransaction")
    private TransactionTemplate replicaTransaction;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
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
        properties.setAsOf(AS_OF);
        // The test triggers write one creation row, whereas production writes two, which the default duplicates.
        properties.getPlanning().setDuplicateCreationRow(false);
        realHistory();
        when(appInsights.query(anyString())).thenReturn(
            new QueryResponse(List.of(new Table("PrimaryResult", List.of(), List.of())), null));
    }

    @Test
    void scoresTheRebuiltRowsAgainstTheHiddenRealRowsForEachAction() {
        backtestStep.run();

        assertThat(work.queryForList("""
            select update_action, real_rows, rebuilt_rows, matched_rows, median_time_error_s
            from %s.backtest_result order by update_action""".formatted(SCHEMA)))
            .extracting(row -> row.get("update_action"), row -> row.get("real_rows"), row -> row.get("rebuilt_rows"),
                        row -> row.get("matched_rows"))
            .containsExactly(
                tuple("Claim", 2L, 2L, 2L),
                tuple("Complete", 1L, 1L, 1L),
                tuple("Configure", 1L, 1L, 1L),
                tuple("Terminate", 1L, 1L, 1L));
    }

    @Test
    void leavesOutATaskCreatedAfterThePeriodSoItsRowsAreNotScoredAsMissed() {
        backtestStep.run();

        assertThat(work.queryForList(
            "select task_id from %s.task_plan order by task_id".formatted(SCHEMA), String.class))
            .containsExactly("task-all-in-gap", "task-claim-in-gap");
        assertThat(work.queryForObject(
            "select real_rows from %s.backtest_result where update_action = 'Configure'".formatted(SCHEMA),
            Long.class)).isEqualTo(1L);
    }

    @Test
    void rebuiltRowsThatMatchAreOnTheSameSecondAsTheRealOnes() {
        backtestStep.run();

        assertThat(work.queryForObject(
            "select max(p95_time_error_s) from %s.backtest_result".formatted(SCHEMA), Double.class))
            .isLessThan(1.0);
    }

    @Test
    void theWholeBacktestLeavesEveryReplicaTableExactlyAsItWas() {
        final Map<String, List<Map<String, Object>>> before = replicaTables();

        backtestStep.run();

        assertThat(replicaTables()).isEqualTo(before);
        assertThat(count("cft_task_db.task_history")).isEqualTo(before.get("cft_task_db.task_history").size());
    }

    @Test
    void theReplicaRefusesWritesFromTheToolWhileApplyIsSwitchedOff() {
        assertThatThrownBy(() -> replicaJdbc.getJdbcOperations().execute(
            "delete from cft_task_db.task_history where task_id = 'task-before-gap'"))
            .hasMessageContaining("read-only transaction");
        assertThatThrownBy(() -> replicaTransaction.executeWithoutResult(status ->
            replicaJdbc.getJdbcOperations().execute("create table cft_task_db.left_behind (id integer)")))
            .hasMessageContaining("read-only transaction");
    }

    /**
     * Intact history: a task claimed during the gap and completed after it, and a task created, claimed,
     * completed and terminated inside the gap, each with the App Insights record of its requests. A third task
     * is created after the gap and before as-of: the replica received it normally, so it is no part of the test.
     */
    private void realHistory() {
        LocalDateTime yesterday = LocalDateTime.parse("2026-11-04T08:00:00");
        replicated(Change.of("task-before-gap", yesterday, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             yesterday.plusSeconds(10)));

        LocalDateTime createdA = at("08:00:00");
        replicated(Change.of("task-claim-in-gap", createdA, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             at("08:00:10")));
        replicated(Change.of("task-claim-in-gap", createdA, "ASSIGNED", ALICE, "Claim", ALICE, at("10:00:00.050")));
        replicated(Change.of("task-claim-in-gap", createdA, "COMPLETED", ALICE, "Complete", ALICE, at("13:00:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        telemetry("CLAIM", "task-claim-in-gap", at("10:00:00"), ALICE);

        LocalDateTime createdB = at("10:00:00");
        replicated(Change.of("task-all-in-gap", createdB, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             at("10:00:09")));
        replicated(Change.of("task-all-in-gap", createdB, "ASSIGNED", ALICE, "Claim", ALICE, at("10:10:00.050")));
        replicated(Change.of("task-all-in-gap", createdB, "COMPLETED", ALICE, "Complete", ALICE, at("10:30:00.100"))
                       .withProcess("EXUI_USER_COMPLETION"));
        replicated(Change.of("task-all-in-gap", createdB, "TERMINATED", ALICE, "Terminate", SYSTEM_USER,
                             at("10:31:02")).terminated("completed", "EXUI_USER_COMPLETION"));
        telemetry("INITIATION", "task-all-in-gap", at("10:00:08.800"), null);
        telemetry("CLAIM", "task-all-in-gap", at("10:10:00"), ALICE);
        telemetry("COMPLETE", "task-all-in-gap", at("10:30:00"), ALICE);

        LocalDateTime createdC = at("14:00:00");
        replicated(Change.of("task-after-gap", createdC, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             at("14:00:10")));
    }

    private Map<String, List<Map<String, Object>>> replicaTables() {
        Map<String, List<Map<String, Object>>> state = new LinkedHashMap<>();
        for (String spec : REPLICA_TABLES) {
            String[] tableAndKey = spec.split(" ");
            state.put(tableAndKey[0], replica.queryForList(
                "select * from " + tableAndKey[0] + " order by " + tableAndKey[1]));
        }
        return state;
    }

    private int count(String table) {
        return replica.queryForObject("select count(*) from " + table, Integer.class);
    }

    private void telemetry(String kind, String taskId, LocalDateTime start, String actor) {
        work.update("insert into " + SCHEMA + ".telemetry_event"
                        + " (kind, item_id, task_id, event_time, actor)"
                        + " values (?, ?, ?, ?, ?)",
                    kind, kind + "-" + taskId + "-" + start, taskId, Timestamp.valueOf(start), actor);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }
}
