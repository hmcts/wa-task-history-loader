package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Target;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A work area serves one target at a time: its audit holds update ids of the database APPLY wrote to, and on
 * another database those are other rows.
 */
@SpringBootTest(classes = Application.class)
class ApplyRepositoryIntegrationTest {

    private static final String SCHEMA = "apply_repository_it";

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
    void workAreaWithNothingAppliedCanGoToEitherTarget() {
        applyRepository.claimFor(Target.LOCAL);
        applyRepository.claimFor(Target.REPLICA);
        applyRepository.claimFor(Target.LOCAL);

        assertThat(work.queryForObject(
            "select value from " + SCHEMA + ".setting where name = 'apply_target'", String.class)).isEqualTo("LOCAL");
    }

    @Test
    void workAreaWithAnAuditStaysWithTheTargetItWasAppliedTo() {
        applyRepository.claimFor(Target.LOCAL);
        applied("t1");

        assertThatThrownBy(() -> applyRepository.claimFor(Target.REPLICA))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL")
            .hasMessageContaining("ROLLBACK with history-loader.apply.target=LOCAL");
        assertThatCode(() -> applyRepository.claimFor(Target.LOCAL)).doesNotThrowAnyException();
    }

    @Test
    void afterARollbackThePlanHasToBeMadeAgainBeforeTheTargetChanges() {
        applyRepository.claimFor(Target.LOCAL);
        // What a rollback leaves: no audit, and a plan that still says the task was applied.
        work.update("insert into " + SCHEMA + ".task_plan (task_id, on_replica, status, sync_task_row, planned_rows)"
                        + " values ('t1', true, 'APPLIED', false, 1)");

        assertThatThrownBy(() -> applyRepository.claimFor(Target.REPLICA))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("run PLAN again");

        // PLAN starts by emptying the plan.
        work.execute("truncate " + SCHEMA + ".task_plan");
        assertThatCode(() -> applyRepository.claimFor(Target.REPLICA)).doesNotThrowAnyException();
    }

    @Test
    void workAreaThatDoesNotSayWhereItWasAppliedIsTheReplicas() {
        applied("t1");

        assertThatThrownBy(() -> applyRepository.claimFor(Target.LOCAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to REPLICA");
        assertThatCode(() -> applyRepository.claimFor(Target.REPLICA)).doesNotThrowAnyException();
    }

    private void applied(String taskId) {
        work.update("insert into " + SCHEMA + ".applied_task"
                        + " (task_id, seeded, synced, rebuild_mode, task_assignments_before)"
                        + " values (?, false, false, 'REPLACE', '[]')", taskId);
    }
}
