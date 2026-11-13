package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier;

import java.time.LocalDateTime;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class PrimaryTaskSnapshotStepTest {

    private static final LocalDateTime GAP_START = LocalDateTime.of(2026, 11, 3, 14, 8);
    private static final LocalDateTime GAP_END = LocalDateTime.of(2026, 11, 4, 9, 0);

    @Mock
    private NamedParameterJdbcTemplate primaryJdbc;
    @Mock
    private DataSource primary;
    @Mock
    private DataSource replica;
    @Mock
    private TransactionTemplate workTransaction;
    @Mock
    private WorkTableCopier copier;
    @Mock
    private SettingRepository settings;

    private LoaderProperties properties;
    private PrimaryTaskSnapshotStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        step = new PrimaryTaskSnapshotStep(
            properties, primaryJdbc, primary, replica, workTransaction, copier, settings);
    }

    @Test
    void runsTheSnapshotCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.SNAPSHOT);
    }

    @Test
    void restoreNeedsGapStart() {
        properties.setGapEnd(GAP_END);

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.gap-start is required for the SNAPSHOT step; "
                            + "set it, for example with --history-loader.gap-start=2026-11-03T14:08:00");
        verifyNoInteractions(primaryJdbc, primary, replica, workTransaction, copier, settings);
    }

    @Test
    void restoreNeedsGapEnd() {
        properties.setGapStart(GAP_START);

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("history-loader.gap-end is required for the SNAPSHOT step");
        verifyNoInteractions(primaryJdbc, primary, replica, workTransaction, copier, settings);
    }

    @Test
    void gapEndMustBeAfterGapStart() {
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_START);

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.gap-end (2026-11-03T14:08) must be after "
                            + "history-loader.gap-start (2026-11-03T14:08)");
        verifyNoInteractions(primaryJdbc, primary, replica, workTransaction, copier, settings);
    }

    @Test
    void backtestNeedsAsOf() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("history-loader.as-of is required for the SNAPSHOT step");
        verifyNoInteractions(primaryJdbc, primary, replica, workTransaction, copier, settings);
    }

    @Test
    void backtestAsOfMustNotBeBeforeGapEnd() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        properties.setAsOf(GAP_END.minusNanos(1_000));

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.as-of (2026-11-04T08:59:59.999999) must not be before "
                            + "history-loader.gap-end (2026-11-04T09:00)");
        verifyNoInteractions(primaryJdbc, primary, replica, workTransaction, copier, settings);
    }
}
