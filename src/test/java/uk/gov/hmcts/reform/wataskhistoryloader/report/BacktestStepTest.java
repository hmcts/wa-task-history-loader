package uk.gov.hmcts.reform.wataskhistoryloader.report;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanMode;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanSettingsFactory;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryExtractStep;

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
        LocalDateTime.parse("2026-11-05T12:00:00"), Duration.ofMinutes(1), true, true, true);

    @Mock
    private PrimaryTaskSnapshotStep snapshotStep;
    @Mock
    private TelemetryExtractStep extractStep;
    @Mock
    private PlanStep planStep;
    @Mock
    private PlanSettingsFactory settingsFactory;
    @Mock
    private ReportRepository reportRepository;

    private BacktestStep step;

    @BeforeEach
    void setUp() {
        step = new BacktestStep(snapshotStep, extractStep, planStep, settingsFactory, reportRepository);
    }

    @Test
    void runsTheBacktestCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.BACKTEST);
    }

    @Test
    void rebuildsFromReplicaHistoryThenExtractsPlansAndCompares() {
        when(settingsFactory.create()).thenReturn(SETTINGS);

        step.run();

        InOrder order = inOrder(snapshotStep, extractStep, planStep, reportRepository);
        order.verify(snapshotStep).rebuildFromReplicaHistory();
        order.verify(extractStep).run();
        order.verify(planStep).plan(PlanMode.BACKTEST);
        order.verify(reportRepository).compareWithRealHistory(SETTINGS);
        order.verify(reportRepository).backtestResult();
        order.verify(reportRepository).tasksByOutcome();
        order.verify(reportRepository).issues();
        verifyNoMoreInteractions(snapshotStep, extractStep, planStep, reportRepository);
    }

    @Test
    void stopsBeforeAnythingElseWhenTheSnapshotFails() {
        doThrow(new IllegalStateException("history-loader.as-of is required")).when(snapshotStep)
            .rebuildFromReplicaHistory();

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.as-of is required");

        verifyNoInteractions(extractStep, planStep, settingsFactory, reportRepository);
    }

    @Test
    void theComparisonIsTheOnlyReportWriteAndFailuresPropagate() {
        when(settingsFactory.create()).thenReturn(SETTINGS);
        doThrow(new IllegalStateException("boom")).when(reportRepository).compareWithRealHistory(SETTINGS);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");

        verify(reportRepository).compareWithRealHistory(SETTINGS);
        verifyNoMoreInteractions(reportRepository);
    }
}
