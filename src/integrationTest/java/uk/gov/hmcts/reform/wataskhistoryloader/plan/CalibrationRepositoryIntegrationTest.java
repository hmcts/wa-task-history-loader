package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.sql.Timestamp;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The calibration query against the real task_history table. History rows are inserted straight into it,
 * which fires no triggers.
 */
class CalibrationRepositoryIntegrationTest {

    private static final LocalDateTime FROM = LocalDateTime.parse("2026-10-29T09:00:00");
    private static final LocalDateTime TO = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime INSIDE = LocalDateTime.parse("2026-11-01T10:00:00");

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private CalibrationRepository repository;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset();
        repository = new CalibrationRepository(new NamedParameterJdbcTemplate(ReplicaDatabase.replica()));
    }

    @Test
    void theSystemUserIsTheMostFrequentWriterOfConfigureRowsInTheWindow() {
        history("t1", "Configure", "configure-main", INSIDE);
        history("t2", "Configure", "configure-main", INSIDE.plusMinutes(1));
        history("t3", "Configure", "configure-main", INSIDE.plusMinutes(2));
        history("t4", "Configure", "configure-minority", INSIDE.plusMinutes(3));

        Calibration calibration = repository.calibrate(FROM, TO);

        assertThat(calibration.systemUser()).contains("configure-main");
    }

    @Test
    void rowsOutsideTheWindowAndOfOtherActionsAndWithoutAUserAreIgnored() {
        history("t1", "Configure", "inside-user", INSIDE);
        for (int i = 0; i < 5; i++) {
            history("early-" + i, "Configure", "before-window-user", FROM.minusSeconds(1));
            history("late-" + i, "Configure", "after-window-user", TO);
            history("auto-" + i, "AutoAssign", "auto-assign-user", INSIDE);
            history("claim-" + i, "Claim", "claim-user", INSIDE);
            history("anon-" + i, "Configure", null, INSIDE);
        }

        Calibration calibration = repository.calibrate(FROM, TO);

        assertThat(calibration.systemUser()).contains("inside-user");
    }

    @Test
    void theWindowIncludesItsStartAndExcludesItsEnd() {
        history("at-start", "Configure", "start-user", FROM);
        history("at-end-1", "Configure", "end-user", TO);
        history("at-end-2", "Configure", "end-user", TO);

        Calibration calibration = repository.calibrate(FROM, TO);

        assertThat(calibration.systemUser()).contains("start-user");
    }

    @Test
    void windowWithoutConfigureRowsGivesNoSystemUser() {
        history("outside", "Configure", "someone", FROM.minusDays(1));
        history("warning", "AddWarning", "someone", INSIDE);

        Calibration calibration = repository.calibrate(FROM, TO);

        assertThat(calibration.systemUser()).isEmpty();
    }

    private void history(String taskId, String action, String user, LocalDateTime updated) {
        replica.update("""
            insert into cft_task_db.task_history (task_id, update_action, updated_by, updated)
            values (?, ?, ?, ?)""", taskId, action, user, Timestamp.valueOf(updated));
    }
}
