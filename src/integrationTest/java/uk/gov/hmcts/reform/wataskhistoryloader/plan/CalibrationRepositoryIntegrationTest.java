package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The calibration queries against the real task_history table. History rows are inserted straight into it,
 * which fires no triggers.
 */
class CalibrationRepositoryIntegrationTest {

    private static final LocalDateTime FROM = LocalDateTime.parse("2026-10-29T09:00:00");
    private static final LocalDateTime TO = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime INSIDE = LocalDateTime.parse("2026-11-01T10:00:00");
    private static final Duration DEFAULT_CREATION_LAG = Duration.ofSeconds(99);
    private static final Duration DEFAULT_COMPLETION_LAG = Duration.ofSeconds(88);

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private CalibrationRepository repository;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset();
        repository = new CalibrationRepository(new NamedParameterJdbcTemplate(ReplicaDatabase.replica()));
    }

    @Test
    void theSystemUserOfEachActionIsTheMostFrequentUpdaterInTheWindow() {
        history("t1", "Configure", "configure-main", INSIDE);
        history("t2", "Configure", "configure-main", INSIDE.plusMinutes(1));
        history("t3", "Configure", "configure-main", INSIDE.plusMinutes(2));
        history("t4", "Configure", "configure-minority", INSIDE.plusMinutes(3));
        history("t1", "AutoAssign", "auto-main", INSIDE.plusMinutes(4));
        history("t2", "AutoAssign", "auto-main", INSIDE.plusMinutes(5));
        history("t3", "AutoAssign", "auto-minority", INSIDE.plusMinutes(6));
        history("t1", "AddWarning", "warning-only", INSIDE.plusMinutes(7));

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.systemUsers()).isEqualTo(Map.of(
            "Configure", "configure-main", "AutoAssign", "auto-main", "AddWarning", "warning-only"));
    }

    @Test
    void rowsOutsideTheWindowAndOfOtherActionsAndWithoutAUserAreIgnoredForSystemUsers() {
        history("t1", "Configure", "inside-user", INSIDE);
        for (int i = 0; i < 5; i++) {
            history("early-" + i, "Configure", "before-window-user", FROM.minusSeconds(1));
            history("late-" + i, "Configure", "after-window-user", TO);
            history("claim-" + i, "Claim", "claim-user", INSIDE);
            history("anon-" + i, "Configure", null, INSIDE);
        }

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.systemUsers()).isEqualTo(Map.of("Configure", "inside-user"));
    }

    @Test
    void theWindowIncludesItsStartAndExcludesItsEnd() {
        history("at-start", "MarkForReconfigure", "start-user", FROM);
        history("at-end", "AddWarning", "end-user", TO);

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.systemUsers()).isEqualTo(Map.of("MarkForReconfigure", "start-user"));
    }

    @Test
    void creationLagIsTheMedianDelayBetweenCreatedAndTheFirstHistoryRowOfTasksCreatedInTheWindow() {
        firstRowAfterCreation("lag-4s", INSIDE, Duration.ofSeconds(4));
        firstRowAfterCreation("lag-10s", INSIDE.plusHours(1), Duration.ofSeconds(10));
        firstRowAfterCreation("lag-6s", INSIDE.plusHours(2), Duration.ofSeconds(6));
        // Later rows of a task are not its first row.
        history("lag-4s", "Claim", "user", INSIDE.plusHours(5), INSIDE);
        // A first row stamped before the task was created is clock noise and is left out.
        firstRowAfterCreation("clock-noise", INSIDE.plusHours(3), Duration.ofSeconds(-5));
        // Created outside the window.
        firstRowAfterCreation("created-too-early", FROM.minusMinutes(1), Duration.ofSeconds(100));
        firstRowAfterCreation("created-too-late", TO, Duration.ofSeconds(100));

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.creationLag()).isEqualTo(Duration.ofSeconds(6));
        assertThat(calibration.completionLag()).isEqualTo(DEFAULT_COMPLETION_LAG);
    }

    @Test
    void completionLagIsTheMedianDelayBetweenCompleteAndTerminateOfTerminationsInTheWindow() {
        completedThenTerminated("lag-60s", INSIDE, Duration.ofSeconds(60));
        completedThenTerminated("lag-20s", INSIDE.plusHours(1), Duration.ofSeconds(20));
        completedThenTerminated("lag-100s", INSIDE.plusHours(2), Duration.ofSeconds(100));
        // A termination after the window ended, and one without a completion (a cancellation), are left out.
        completedThenTerminated("terminated-too-late", TO.minusSeconds(30), Duration.ofSeconds(500));
        history("cancelled", "Terminate", "system", INSIDE.plusHours(3));

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.completionLag()).isEqualTo(Duration.ofSeconds(60));
        assertThat(calibration.creationLag()).isEqualTo(DEFAULT_CREATION_LAG);
    }

    @Test
    void anEvenNumberOfMeasurementsGivesTheirMidpoint() {
        completedThenTerminated("lag-10s", INSIDE, Duration.ofSeconds(10));
        completedThenTerminated("lag-20s", INSIDE.plusHours(1), Duration.ofSeconds(20));

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration.completionLag()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void anEmptyWindowGivesTheDefaultsAndNoSystemUsers() {
        history("outside", "Configure", "someone", FROM.minusDays(1));

        Calibration calibration = repository.calibrate(FROM, TO, DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG);

        assertThat(calibration).usingRecursiveComparison()
            .isEqualTo(new Calibration(Map.of(), DEFAULT_CREATION_LAG, DEFAULT_COMPLETION_LAG));
    }

    private void firstRowAfterCreation(String taskId, LocalDateTime created, Duration lag) {
        history(taskId, "Configure", "system", created.plus(lag), created);
    }

    private void completedThenTerminated(String taskId, LocalDateTime completed, Duration lag) {
        history(taskId, "Complete", "user", completed);
        history(taskId, "Terminate", "system", completed.plus(lag));
    }

    private void history(String taskId, String action, String user, LocalDateTime updated) {
        history(taskId, action, user, updated, null);
    }

    private void history(String taskId, String action, String user, LocalDateTime updated, LocalDateTime created) {
        replica.update("""
            insert into cft_task_db.task_history (task_id, update_action, updated_by, updated, created)
            values (?, ?, ?, ?, ?)""", taskId, action, user, Timestamp.valueOf(updated),
                       created == null ? null : Timestamp.valueOf(created));
    }
}
