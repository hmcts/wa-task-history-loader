package uk.gov.hmcts.reform.wataskhistoryloader.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Mode;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanSettingsFactory;

/**
 * Measures the rebuild against real history. Run SNAPSHOT, EXTRACT and PLAN in BACKTEST mode over an intact
 * period first; this step then compares the planned rows with the real rows that were hidden from the plan.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class BacktestStep implements LoaderStep {

    private final LoaderProperties properties;
    private final PlanSettingsFactory settingsFactory;
    private final ReportRepository reportRepository;

    @Override
    public Command command() {
        return Command.BACKTEST;
    }

    @Override
    public void run() {
        if (properties.getMode() != Mode.BACKTEST) {
            throw new IllegalStateException(
                "BACKTEST compares a plan made in BACKTEST mode with real history. Set history-loader.mode=BACKTEST"
                    + " and a separate history-loader.work-schema, then run SNAPSHOT, EXTRACT and PLAN first.");
        }
        reportRepository.compareWithRealHistory(settingsFactory.create());
        ReportStep.print("Rebuilt rows against real rows, by action (recovered = real rows that were rebuilt,"
                             + " correct = rebuilt rows that have a real counterpart)",
                         reportRepository.backtestResult());
        ReportStep.print("Evidence left out, and tasks that could not be planned", reportRepository.issues());
    }
}
