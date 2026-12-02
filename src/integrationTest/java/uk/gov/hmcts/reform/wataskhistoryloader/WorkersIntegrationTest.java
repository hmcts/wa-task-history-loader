package uk.gov.hmcts.reform.wataskhistoryloader;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyStep;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.RollbackStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * APPLY and ROLLBACK with several workers against the real replica schema, its triggers and its report functions:
 * the same restore, and the same rollback, run with one worker and with four must leave the replica the same.
 */
@SpringBootTest(classes = Application.class)
class WorkersIntegrationTest {

    private static final String SCHEMA = "workers_it";
    private static final int WORKERS = 4;
    private static final int TASKS_OF_EACH_KIND = 8;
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
    private ApplyStep applyStep;
    @Autowired
    private RollbackStep rollbackStep;
    @Autowired
    @Qualifier(DataSourceConfiguration.REPLICA)
    private HikariDataSource replicaPool;
    @Autowired
    @Qualifier(DataSourceConfiguration.PRIMARY)
    private HikariDataSource primaryPool;
    @Autowired
    @Qualifier(DataSourceConfiguration.WORK)
    private HikariDataSource workPool;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
        registry.add("history-loader.apply.real-replica", () -> true);
        registry.add("history-loader.apply.workers", () -> WORKERS);
    }

    @Test
    void everyPoolHasAConnectionForEachWorker() {
        assertThat(List.of(replicaPool, primaryPool, workPool))
            .extracting(HikariDataSource::getMaximumPoolSize)
            .allSatisfy(connections -> assertThat(connections).isGreaterThanOrEqualTo(WORKERS));
    }

    @Test
    void fourWorkersLeaveTheReplicaExactlyAsOneWorkerDoes() {
        ReplicaState oneWorker = restoreWith(1);

        ReplicaState fourWorkers = restoreWith(WORKERS);

        assertThat(fourWorkers).isEqualTo(oneWorker);
        assertThat(work.queryForMap("""
            select count(*) as applied, count(*) filter (where seeded) as seeded,
                   count(*) filter (where synced) as synced
            from %s.applied_task""".formatted(SCHEMA)))
            .containsEntry("applied", 3L * TASKS_OF_EACH_KIND)
            .containsEntry("seeded", (long) TASKS_OF_EACH_KIND)
            .containsEntry("synced", (long) TASKS_OF_EACH_KIND);
        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".apply_failure", Integer.class)).isZero();
    }

    @Test
    void fourWorkersRollBackExactlyAsOneWorkerDoes() {
        restoreWith(1);
        rollbackStep.run();
        ReplicaState oneWorker = replicaState();

        restoreWith(WORKERS);
        rollbackStep.run();

        assertThat(replicaState()).isEqualTo(oneWorker);
        assertThat(replica.queryForObject("select count(*) from cft_task_db.tasks where task_id like 'task-new-%'",
                                          Integer.class)).isZero();
        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".applied_task", Integer.class)).isZero();
        assertThat(work.queryForObject("select count(*) from " + SCHEMA + ".apply_failure", Integer.class)).isZero();
    }

    /**
     * The same restore from nothing: tasks the replica never received, tasks with a gap in their history, and
     * tasks whose last change was lost.
     */
    private ReplicaState restoreWith(int workers) {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        properties.getApply().setWorkers(workers);

        LocalDateTime earlier = GAP_START.minusDays(1);
        replicated(Change.of("task-before-gap", earlier, "UNASSIGNED", null, "Configure", SYSTEM_USER,
                             earlier.plusSeconds(10)));
        for (int i = 0; i < TASKS_OF_EACH_KIND; i++) {
            neverReceived("task-new-" + i);
            withAGap("task-gap-" + i);
            lastChangeLost("task-stale-" + i);
        }

        snapshotStep.run();
        planStep.run();
        applyStep.run();
        return replicaState();
    }

    private void neverReceived(String taskId) {
        LocalDateTime created = at("10:00:00");
        lost(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("10:00:09")));
        lost(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("10:10:00.050")));
        telemetry("CLAIM", taskId, at("10:10:00"), ALICE);
    }

    private void withAGap(String taskId) {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:30:00")));
        lost(Change.of(taskId, created, "UNASSIGNED", null, "Unclaim", ALICE, at("09:30:00.020")));
        lost(Change.of(taskId, created, "ASSIGNED", BOB, "Claim", BOB, at("10:00:00.030")));
        replicated(Change.of(taskId, created, "COMPLETED", BOB, "Complete", BOB, at("12:30:00"))
                       .withProcess("EXUI_USER_COMPLETION"));
        telemetry("UNCLAIM", taskId, at("09:30:00"), ALICE);
        telemetry("CLAIM", taskId, at("10:00:00"), BOB);
    }

    private void lastChangeLost(String taskId) {
        LocalDateTime created = at("08:00:00");
        replicated(Change.of(taskId, created, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10")));
        replicated(Change.of(taskId, created, "ASSIGNED", ALICE, "Claim", ALICE, at("08:10:00")));
        lost(Change.of(taskId, created, "COMPLETED", ALICE, "Complete", ALICE, at("10:00:00"))
                 .withProcess("EXUI_USER_COMPLETION"));
    }

    /**
     * What the replica holds for the tasks, without the numbers its sequences hand out, which depend on the
     * order the workers happen to finish in.
     */
    private record ReplicaState(List<Map<String, Object>> tasks, List<Map<String, Object>> history,
                                List<Map<String, Object>> reports, List<Map<String, Object>> assignments) {
    }

    private ReplicaState replicaState() {
        return new ReplicaState(
            replica.queryForList("""
                select task_id, state, assignee, last_updated_timestamp, last_updated_user, last_updated_action
                from cft_task_db.tasks order by task_id"""),
            replica.queryForList("""
                select task_id, update_action, state, assignee, updated_by, updated, termination_reason,
                       termination_process
                from cft_task_db.task_history order by task_id, updated, update_id"""),
            replica.queryForList("""
                select task_id, state, final_state_label, outcome, agent_name, first_assigned_date_time,
                       number_of_reassignments, completed_date_time, wait_time
                from cft_task_db.reportable_task order by task_id"""),
            replica.queryForList("""
                select task_id, assignee, assignment_start, assignment_end, assignment_end_reason
                from cft_task_db.task_assignments order by task_id, assignment_start"""));
    }

    private void telemetry(String kind, String taskId, LocalDateTime start, String actor) {
        work.update("insert into " + SCHEMA + ".telemetry_event"
                        + " (kind, item_id, task_id, event_time, actor, assignee)"
                        + " values (?, ?, ?, ?, ?, null)",
                    kind, kind + "-" + taskId + "-" + start, taskId, Timestamp.valueOf(start), actor);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }
}
