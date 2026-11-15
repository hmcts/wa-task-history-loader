package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Copies the current row of every task that may have lost history into the work database. The SNAPSHOT
 * command reads them from the primary; a back-test rebuilds them from the replica's own history instead.
 */
@Component
@Slf4j
public class PrimaryTaskSnapshotStep implements LoaderStep {

    private static final String SNAPSHOT_TABLE = "primary_task";
    private static final String PRIMARY_CLOCK = "select (now() at time zone 'utc')::timestamp";
    private static final String PRIMARY_WAL_POSITION = "select pg_current_wal_lsn()::text";

    private final LoaderProperties properties;
    private final NamedParameterJdbcTemplate primaryJdbc;
    private final DataSource primary;
    private final DataSource replica;
    private final TransactionTemplate workTransaction;
    private final WorkTableCopier copier;
    private final SettingRepository settings;

    PrimaryTaskSnapshotStep(LoaderProperties properties,
                            @Qualifier("primaryJdbc") NamedParameterJdbcTemplate primaryJdbc,
                            @Qualifier(DataSourceConfiguration.PRIMARY) DataSource primary,
                            @Qualifier(DataSourceConfiguration.REPLICA) DataSource replica,
                            @Qualifier("workTransaction") TransactionTemplate workTransaction,
                            WorkTableCopier copier,
                            SettingRepository settings) {
        this.properties = properties;
        this.primaryJdbc = primaryJdbc;
        this.primary = primary;
        this.replica = replica;
        this.workTransaction = workTransaction;
        this.copier = copier;
        this.settings = settings;
    }

    @Override
    public LoaderProperties.Command command() {
        return LoaderProperties.Command.SNAPSHOT;
    }

    /**
     * Reads the tasks from the primary, and records when it read them.
     */
    @Override
    public void run() {
        LocalDateTime gapStart = gapStart();
        LocalDateTime gapEnd = gapEnd(gapStart);
        LocalDateTime asOf = Objects.requireNonNull(
            primaryJdbc.queryForObject(PRIMARY_CLOCK, Map.of(), LocalDateTime.class));

        // One work transaction, so a failed copy leaves the previous snapshot and its as-of time in place.
        Long copied = workTransaction.execute(status -> {

            long rows = copier.replace(
                SNAPSHOT_TABLE, primary, SnapshotQueries.tasksAffectedByTheGap(gapStart, gapEnd));

            settings.putAsOf(asOf);
            // Every change in the snapshot was committed before this position. Once replication has passed it,
            // a task the replica still lacks was lost and is not merely late.
            settings.put(SettingRepository.SNAPSHOT_LSN,
                         primaryJdbc.queryForObject(PRIMARY_WAL_POSITION, Map.of(), String.class));
            return rows;
        });
        log.info("Copied {} task rows from the primary, read at {}", copied, asOf);
    }

    /**
     * For a back-test: rebuilds the tasks from the replica's own history as it stood at history-loader.as-of,
     * and records that time as the moment the primary was read. Never touches the primary.
     */
    public void rebuildFromReplicaHistory() {
        LocalDateTime gapStart = gapStart();
        LocalDateTime gapEnd = gapEnd(gapStart);
        LocalDateTime asOf = require(properties.getAsOf(), "as-of");
        if (asOf.isBefore(gapEnd)) {
            throw new IllegalStateException(
                "history-loader.as-of (" + asOf + ") must not be before history-loader.gap-end (" + gapEnd + ")");
        }
        Long rebuilt = workTransaction.execute(status -> {
            long rows = copier.replace(
                SNAPSHOT_TABLE, replica, SnapshotQueries.tasksAsHistoryLeftThem(gapStart, asOf));
            settings.putAsOf(asOf);
            return rows;
        });
        log.info("Rebuilt {} task rows from replica history as they stood at {}", rebuilt, asOf);
    }

    private LocalDateTime gapStart() {
        return require(properties.getGapStart(), "gap-start");
    }

    private LocalDateTime gapEnd(LocalDateTime gapStart) {
        LocalDateTime gapEnd = require(properties.getGapEnd(), "gap-end");
        if (!gapEnd.isAfter(gapStart)) {
            throw new IllegalStateException(
                "history-loader.gap-end (" + gapEnd + ") must be after history-loader.gap-start (" + gapStart + ")");
        }
        return gapEnd;
    }

    private static LocalDateTime require(LocalDateTime value, String name) {
        if (value == null) {
            throw new IllegalStateException("history-loader." + name + " is required; "
                + "set it, for example with --history-loader." + name + "=2026-11-03T14:08:00");
        }
        return value;
    }
}
