package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Copies the task events of the gap from App Insights into the work database, slice by slice, so an
 * interrupted run resumes where it stopped.
 */
@Component
@Slf4j
public class TelemetryExtractStep implements LoaderStep {

    private static final Duration SMALLEST_SPLITTABLE = Duration.ofMinutes(1);

    private final LoaderProperties properties;
    private final AppInsightsProperties insightsProperties;
    private final SettingRepository settingRepository;
    private final AppInsightsClient client;
    private final TelemetryRowMapper rowMapper;
    private final TelemetryRepository repository;
    private final TransactionTemplate workTransaction;
    private final Clock clock;

    public TelemetryExtractStep(LoaderProperties properties,
                                AppInsightsProperties insightsProperties,
                                SettingRepository settingRepository,
                                AppInsightsClient client,
                                TelemetryRowMapper rowMapper,
                                TelemetryRepository repository,
                                @Qualifier("workTransaction") TransactionTemplate workTransaction,
                                Clock clock) {
        this.properties = properties;
        this.insightsProperties = insightsProperties;
        this.settingRepository = settingRepository;
        this.client = client;
        this.rowMapper = rowMapper;
        this.repository = repository;
        this.workTransaction = workTransaction;
        this.clock = clock;
    }

    @Override
    public LoaderProperties.Command command() {
        return LoaderProperties.Command.EXTRACT;
    }

    @Override
    public void run() {
        LocalDateTime from = properties.getGapStart();
        if (from == null) {
            throw new IllegalStateException(
                "history-loader.gap-start must be set to the last change the replica received before the gap");
        }
        LocalDateTime to = properties.getAsOf() != null
            ? properties.getAsOf()
            : settingRepository.findAsOf().orElse(null);
        if (to == null) {
            throw new IllegalStateException(
                "No as-of time: run SNAPSHOT first, or set history-loader.as-of");
        }
        if (!to.isAfter(from)) {
            throw new IllegalStateException(
                "As-of time " + to + " is not after gap-start " + from
                    + "; run SNAPSHOT first or correct the settings");
        }
        Duration ingestionDelay = insightsProperties.getIngestionDelay();
        if (to.isAfter(LocalDateTime.now(clock).minus(ingestionDelay))) {
            throw new IllegalStateException(
                "App Insights can take up to " + ingestionDelay + " to show new records, and the window ends at "
                    + to + " UTC. Run EXTRACT again after " + to.plus(ingestionDelay) + " UTC.");
        }

        Duration chunk = insightsProperties.getChunk();
        if (chunk.isZero() || chunk.isNegative()) {
            throw new IllegalStateException("azure.application-insights.chunk must be positive but was " + chunk);
        }

        Tally tally = new Tally();
        for (Slice slice : slices(from, to, chunk)) {
            for (TelemetryStream stream : TelemetryStream.values()) {
                load(stream, slice, tally);
            }
        }
        log.info("Telemetry extract finished: {} events stored, {} slices loaded, {} slices skipped as already loaded",
                 tally.events, tally.loaded, tally.alreadyLoaded);
    }

    /**
     * Cuts [from, to) into consecutive slices of at most chunk length, the last one clipped to the end.
     */
    static List<Slice> slices(LocalDateTime from, LocalDateTime to, Duration chunk) {
        List<Slice> slices = new ArrayList<>();
        for (LocalDateTime start = from; start.isBefore(to); start = start.plus(chunk)) {
            LocalDateTime end = start.plus(chunk);
            slices.add(new Slice(start, end.isAfter(to) ? to : end));
        }
        return slices;
    }

    private void load(TelemetryStream stream, Slice slice, Tally tally) {
        if (repository.isChunkLoaded(stream, slice.from(), slice.to())) {
            tally.alreadyLoaded++;
            log.info("{} [{}, {}) already loaded, skipped", stream, slice.from(), slice.to());
            return;
        }
        String kql = TelemetryQueries.forStream(stream, slice.from(), slice.to(), insightsProperties.getRoleName());
        Table table;
        try {
            table = client.query(kql).primaryTable();
        } catch (PartialResultException e) {
            log.warn("{} [{}, {}) came back partial: {}", stream, slice.from(), slice.to(), e.getMessage());
            split(stream, slice, tally);
            return;
        }
        if (table.rows().size() >= insightsProperties.getMaxRowsPerQuery()) {
            log.warn("{} [{}, {}) returned {} rows, the limit per query", stream, slice.from(), slice.to(),
                     table.rows().size());
            split(stream, slice, tally);
            return;
        }

        TelemetryRowMapper.MappedEvents mapped = rowMapper.map(table);
        // One transaction, so a crash can never leave a slice marked loaded with only some of its events.
        workTransaction.executeWithoutResult(status -> {
            repository.saveAll(mapped.events());
            repository.markChunkLoaded(stream, slice.from(), slice.to(), mapped.events().size());
        });
        tally.loaded++;
        tally.events += mapped.events().size();
        log.info("{} [{}, {}) loaded: {} rows, {} skipped", stream, slice.from(), slice.to(),
                 mapped.events().size(), mapped.skipped());
    }

    private void split(TelemetryStream stream, Slice slice, Tally tally) {
        Duration length = Duration.between(slice.from(), slice.to());
        if (length.compareTo(SMALLEST_SPLITTABLE) <= 0) {
            throw new IllegalStateException(
                stream + " slice [" + slice.from() + ", " + slice.to() + ") is too big or partial and cannot be "
                    + "split below one minute; reduce the telemetry volume asked for or raise "
                    + "azure.application-insights.max-rows-per-query");
        }
        LocalDateTime middle = slice.from().plus(length.dividedBy(2)).truncatedTo(ChronoUnit.SECONDS);
        load(stream, new Slice(slice.from(), middle), tally);
        load(stream, new Slice(middle, slice.to()), tally);
    }

    record Slice(LocalDateTime from, LocalDateTime to) {
    }

    private static final class Tally {
        private int events;
        private int loaded;
        private int alreadyLoaded;
    }
}
