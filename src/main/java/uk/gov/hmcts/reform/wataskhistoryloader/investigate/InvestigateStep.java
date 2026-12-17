package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsQueryException;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.PartialResultException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Looks in App Insights for the reason replication stopped at the gap start. It puts the questions of
 * {@link Probes} to App Insights one by one and writes each answer as a small table, to the log and to a report
 * file. It draws no conclusion: every table comes with a line on how to read it.
 *
 * <p>Reads App Insights only. It asks neither the primary nor the replica, and keeps nothing in the work
 * database.
 */
@Component
@Slf4j
public class InvestigateStep implements LoaderStep {

    private static final Path REPORTS = Path.of("build", "investigation");

    private final LoaderProperties properties;
    private final AppInsightsProperties insightsProperties;
    private final AppInsightsClient client;
    private final Path reports;

    @Autowired
    public InvestigateStep(LoaderProperties properties,
                           AppInsightsProperties insightsProperties,
                           AppInsightsClient client) {
        this(properties, insightsProperties, client, REPORTS);
    }

    /**
     * The report directory is a parameter so tests can write somewhere of their own.
     */
    InvestigateStep(LoaderProperties properties,
                    AppInsightsProperties insightsProperties,
                    AppInsightsClient client,
                    Path reports) {
        this.properties = properties;
        this.insightsProperties = insightsProperties;
        this.client = client;
        this.reports = reports;
    }

    @Override
    public Command command() {
        return Command.INVESTIGATE;
    }

    @Override
    public void run() {
        LocalDateTime gapStart = properties.getGapStart();
        LocalDateTime gapEnd = properties.getGapEnd();
        if (gapStart == null || gapEnd == null || !gapEnd.isAfter(gapStart)) {
            throw new IllegalStateException("history-loader.gap-start and history-loader.gap-end must be set, the"
                + " end after the start, but were " + gapStart + " and " + gapEnd);
        }
        List<String> report = new ArrayList<>();
        report.add("Replication gap " + gapStart + " to " + gapEnd + ", as App Insights saw it. All times are UTC.");
        report.add("Looked at: 7 days before the gap start to 1 day after the gap end. App Insights keeps a sample"
                       + " of what the apps send, so counts are estimates.");
        report.forEach(log::info);

        List<Probe> probes = Probes.forGap(gapStart, gapEnd, insightsProperties.getRoleName());
        for (int i = 0; i < probes.size(); i++) {
            List<String> section = section(i + 1, probes.get(i));
            section.forEach(log::info);
            report.addAll(section);
        }
        log.info("The report is in {}", save(report, gapStart).toAbsolutePath());
    }

    private List<String> section(int number, Probe probe) {
        List<String> section = new ArrayList<>();
        section.add("");
        section.add(number + ". " + probe.title());
        section.add(probe.reading());
        section.addAll(answer(probe));
        return section;
    }

    /**
     * A question App Insights cannot answer must not cost the answers to the others, so its failure becomes its
     * answer. A refused login fails every question alike, and stops the run.
     */
    private List<String> answer(Probe probe) {
        try {
            return TextTable.lines(client.query(probe.kql()).primaryTable());
        } catch (PartialResultException e) {
            return List.of("No answer: " + e.getMessage());
        } catch (AppInsightsQueryException e) {
            if (e.getStatusCode() == 401 || e.getStatusCode() == 403) {
                throw e;
            }
            return List.of("No answer: " + e.getMessage());
        }
    }

    private Path save(List<String> report, LocalDateTime gapStart) {
        Path file = reports.resolve("gap-" + gapStart.toLocalDate() + ".txt");
        try {
            Files.createDirectories(reports);
            return Files.write(file, report);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the report to " + file, e);
        }
    }
}
