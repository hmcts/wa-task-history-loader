package uk.gov.hmcts.reform.wataskhistoryloader.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.util.List;
import java.util.Map;

/**
 * Prints what the plan would do, and what has been applied so far. Changes nothing.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ReportStep implements LoaderStep {

    private final ReportRepository reportRepository;

    @Override
    public Command command() {
        return Command.REPORT;
    }

    @Override
    public void run() {
        print("App Insights records loaded (stored is what App Insights kept of the estimated real number)",
              reportRepository.telemetryCoverage());
        print("Tasks by plan outcome (detail says why a task was left out)", reportRepository.tasksByOutcome());
        print("History rows to insert, by action and how they were established",
              reportRepository.rowsByActionAndConfidence());
        print("Evidence left out", reportRepository.issues());
        print("Applied so far", reportRepository.applied());
    }

    static void print(String title, List<Map<String, Object>> rows) {
        log.info("== {} ==", title);
        if (rows.isEmpty()) {
            log.info("(none)");
        }
        rows.forEach(row -> log.info("{}", row));
    }
}
