package uk.gov.hmcts.reform.wataskhistoryloader.report;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanSettingsFactory;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;

import java.time.Duration;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BacktestStepTest {

    private static final PlanSettings SETTINGS = new PlanSettings(
        LocalDateTime.parse("2026-11-03T14:08:00"), LocalDateTime.parse("2026-11-04T09:00:00"),
        LocalDateTime.parse("2026-11-05T12:00:00"), 0.5, Duration.ofSeconds(5), Duration.ofSeconds(60),
        Duration.ofMinutes(15), true, true, true);

    @Mock
    private PlanSettingsFactory settingsFactory;
    @Mock
    private ReportRepository reportRepository;

    private LoaderProperties properties;
    private BacktestStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        step = new BacktestStep(properties, settingsFactory, reportRepository);
    }

    @Test
    void runsTheBacktestCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.BACKTEST);
    }

    @Test
    void refusesToRunOutsideBacktestMode() {
        properties.setMode(LoaderProperties.Mode.RESTORE);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.mode=BACKTEST");

        verifyNoInteractions(settingsFactory, reportRepository);
    }

    @Test
    void comparesWithRealHistoryUsingTheSettingsFromTheFactoryThenReadsTheResult() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        when(settingsFactory.create()).thenReturn(SETTINGS);

        step.run();

        InOrder order = inOrder(reportRepository);
        order.verify(reportRepository).compareWithRealHistory(SETTINGS);
        order.verify(reportRepository).backtestResult();
        order.verify(reportRepository).issues();
        verifyNoMoreInteractions(reportRepository);
    }

    @Test
    void doesNotCompareWhenTheSettingsAreIncomplete() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        doThrow(new IllegalStateException("Set history-loader.gap-start")).when(settingsFactory).create();

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Set history-loader.gap-start");

        verifyNoInteractions(reportRepository);
    }

    @Test
    void theComparisonIsTheOnlyReportWriteAndFailuresPropagate() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        when(settingsFactory.create()).thenReturn(SETTINGS);
        doThrow(new IllegalStateException("boom")).when(reportRepository).compareWithRealHistory(SETTINGS);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");

        verify(reportRepository).compareWithRealHistory(SETTINGS);
        verifyNoMoreInteractions(reportRepository);
    }
}
