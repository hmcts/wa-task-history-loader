package uk.gov.hmcts.reform.wataskhistoryloader.report;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanMode;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanSettingsFactory;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanStep;
import uk.gov.hmcts.reform.wataskhistoryloader.snapshot.PrimaryTaskSnapshotStep;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryExtractStep;

/**
 * Measures the rebuild against real history, in one run. Over an intact period it rebuilds the tasks from the
 * replica's own history, extracts the telemetry, plans with the real rows of the period hidden, and compares
 * the planned rows with those real rows. It only reads the replica, and works in its own work schema
 * (history-loader.backtest-work-schema), so it never touches a restore.
 */
@Component
@RequiredArgsConstructor
public class BacktestStep implements LoaderStep {

    private final PrimaryTaskSnapshotStep snapshotStep;
    private final TelemetryExtractStep extractStep;
    private final PlanStep planStep;
    private final PlanSettingsFactory settingsFactory;
    private final ReportRepository reportRepository;

    @Override
    public Command command() {
        return Command.BACKTEST;
    }

    @Override
    public void run() {
        snapshotStep.rebuildFromReplicaHistory();
        extractStep.run();
        planStep.plan(PlanMode.BACKTEST);

        reportRepository.compareWithRealHistory(settingsFactory.create());
        ReportStep.print("Rebuilt rows against real rows, by action (recovered = real rows that were rebuilt,"
                             + " correct = rebuilt rows that have a real counterpart)",
                         reportRepository.backtestResult());
        ReportStep.print("Tasks by plan outcome (detail says why a task was left out)",
                         reportRepository.tasksByOutcome());
        ReportStep.print("Evidence left out", reportRepository.issues());
    }
}
