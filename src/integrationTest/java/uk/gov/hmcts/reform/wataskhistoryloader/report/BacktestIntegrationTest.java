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
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * A back-test over real history made by the replica's own triggers. The gap is an intact period: the test
 * knows the true rows, so it can say how many the rebuild recovers, and that replica data is never touched.
 * APPLY is left switched off, as it is for every run that is not meant to change the replica, so the
 * replica's connections refuse writes.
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
    private PrimaryTaskSnapshotStep snapshotStep;
    @Autowired
    private PlanStep planStep;
    @Autowired
    private BacktestStep backtestStep;
    @Autowired
    private ApplyStep applyStep;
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
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        properties.setAsOf(AS_OF);
        // The test triggers write one creation row, whereas production writes two, which the default duplicates.
        properties.getPlanning().setDuplicateCreationRow(false);
        realHistory();
    }

    @Test
    void scoresTheRebuiltRowsAgainstTheHiddenRealRowsForEachAction() {
        snapshotStep.run();
        planStep.run();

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
    void rebuiltRowsThatMatchAreOnTheSameSecondAsTheRealOnes() {
        snapshotStep.run();
        planStep.run();

        backtestStep.run();

        assertThat(work.queryForObject(
            "select max(p95_time_error_s) from %s.backtest_result".formatted(SCHEMA), Double.class))
            .isLessThan(1.0);
    }

    @Test
    void theWholeBacktestLeavesEveryReplicaTableExactlyAsItWas() {
        final Map<String, List<Map<String, Object>>> before = replicaTables();

        snapshotStep.run();
        planStep.run();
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

    @Test
    void applyRefusesToRunInBacktestModeAndChangesNothing() {
        snapshotStep.run();
        planStep.run();
        backtestStep.run();
        Map<String, List<Map<String, Object>>> before = replicaTables();

        assertThatThrownBy(() -> applyStep.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY only runs in RESTORE mode");

        assertThat(replicaTables()).isEqualTo(before);
    }

    /**
     * Intact history: a task claimed during the gap and completed after it, and a task created, claimed,
     * completed and terminated inside the gap, each with the App Insights record of its requests.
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
        telemetry("CLAIM", "task-claim-in-gap", at("10:00:00"), 100.0, ALICE);

        LocalDateTime createdB = at("10:00:00");
        replicated(Change.of("task-all-in-gap", createdB, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             at("10:00:09")));
        replicated(Change.of("task-all-in-gap", createdB, "ASSIGNED", ALICE, "Claim", ALICE, at("10:10:00.050")));
        replicated(Change.of("task-all-in-gap", createdB, "COMPLETED", ALICE, "Complete", ALICE, at("10:30:00.100"))
                       .withProcess("EXUI_USER_COMPLETION"));
        replicated(Change.of("task-all-in-gap", createdB, "TERMINATED", ALICE, "Terminate", SYSTEM_USER,
                             at("10:31:02")).terminated("completed", "EXUI_USER_COMPLETION"));
        telemetry("INITIATION", "task-all-in-gap", at("10:00:08"), 2000.0, null);
        telemetry("CLAIM", "task-all-in-gap", at("10:10:00"), 100.0, ALICE);
        telemetry("COMPLETE", "task-all-in-gap", at("10:30:00"), 200.0, ALICE);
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

    private void telemetry(String kind, String taskId, LocalDateTime start, Double durationMs, String actor) {
        work.update("insert into " + SCHEMA + ".telemetry_event"
                        + " (kind, item_id, task_id, event_time, duration_ms, actor)"
                        + " values (?, ?, ?, ?, ?, ?)",
                    kind, kind + "-" + taskId + "-" + start, taskId, Timestamp.valueOf(start), durationMs, actor);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }
}
