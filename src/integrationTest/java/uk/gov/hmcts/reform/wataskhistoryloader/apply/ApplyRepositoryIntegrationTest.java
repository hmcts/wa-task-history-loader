package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A work area serves the local replica or the real one, one at a time: its audit holds update ids of the
 * database APPLY wrote to, and on the other those are other rows. It also says how many tasks APPLY and ROLLBACK
 * have ahead of them, which is what their progress is measured against.
 */
@SpringBootTest(classes = Application.class)
class ApplyRepositoryIntegrationTest {

    private static final String SCHEMA = "apply_repository_it";
    private static final boolean LOCAL = false;
    private static final boolean REAL = true;

    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private ApplyRepository applyRepository;

    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
    }

    @Test
    void workAreaWithNothingAppliedCanGoToEitherReplica() {
        applyRepository.claimFor(LOCAL);
        applyRepository.claimFor(REAL);
        applyRepository.claimFor(LOCAL);

        assertThat(work.queryForObject(
            "select value from " + SCHEMA + ".setting where name = 'apply_target'", String.class)).isEqualTo("LOCAL");
    }

    @Test
    void workAreaWithAnAuditStaysWithTheReplicaItWasAppliedTo() {
        applyRepository.claimFor(LOCAL);
        applied("t1");

        assertThatThrownBy(() -> applyRepository.claimFor(REAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL")
            .hasMessageContaining("ROLLBACK with history-loader.apply.real-replica=false");
        assertThatCode(() -> applyRepository.claimFor(LOCAL)).doesNotThrowAnyException();
    }

    @Test
    void afterARollbackThePlanHasToBeMadeAgainBeforeTheReplicaChanges() {
        applyRepository.claimFor(LOCAL);
        // What a rollback leaves: no audit, and a plan that still says the task was applied.
        work.update("insert into " + SCHEMA + ".task_plan (task_id, on_replica, status, planned_rows)"
                        + " values ('t1', true, 'APPLIED', 1)");

        assertThatThrownBy(() -> applyRepository.claimFor(REAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("run PLAN again");

        // PLAN starts by emptying the plan.
        work.execute("truncate " + SCHEMA + ".task_plan");
        assertThatCode(() -> applyRepository.claimFor(REAL)).doesNotThrowAnyException();
    }

    @Test
    void workAreaThatDoesNotSayWhereItWasAppliedIsTheRealReplicas() {
        applied("t1");

        assertThatThrownBy(() -> applyRepository.claimFor(LOCAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to REPLICA")
            .hasMessageContaining("ROLLBACK with history-loader.apply.real-replica=true");
        assertThatCode(() -> applyRepository.claimFor(REAL)).doesNotThrowAnyException();
    }

    @Test
    void countsTheTasksApplyHasAheadWhichAreTheOnesItIsHandedPageByPage() {
        planned("t1", "PLANNED");
        planned("t2", "APPLIED");
        planned("t3", "PLANNED");
        planned("t4", "DEFERRED");

        assertThat(applyRepository.countPlanned()).isEqualTo(2);
        assertThat(applyRepository.nextPlanned("", ApplyRepository.PAGE_SIZE))
            .extracting(PlannedTask::taskId).containsExactly("t1", "t3");
    }

    @Test
    void countsTheTasksRollbackHasAheadWhichAreTheOnesInTheAudit() {
        assertThat(applyRepository.countApplied()).isZero();

        applied("t1");
        applied("t2");

        assertThat(applyRepository.countApplied()).isEqualTo(2);
        assertThat(applyRepository.nextApplied("", ApplyRepository.PAGE_SIZE))
            .extracting(AppliedTask::taskId).containsExactly("t1", "t2");
    }

    private void planned(String taskId, String status) {
        work.update("insert into " + SCHEMA + ".primary_task (task_id, data) values (?, '{}')", taskId);
        work.update("insert into " + SCHEMA + ".task_plan (task_id, on_replica, status, planned_rows)"
                        + " values (?, true, ?, 0)", taskId, status);
    }

    private void applied(String taskId) {
        work.update("insert into " + SCHEMA + ".applied_task"
                        + " (task_id, seeded, synced, task_assignments_before)"
                        + " values (?, false, false, '[]')", taskId);
    }
}
