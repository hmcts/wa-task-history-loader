package uk.gov.hmcts.reform.wataskhistoryloader.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Settings for one restore (or back-test) of replica task history. All times are UTC.
 */
@Component
@ConfigurationProperties(prefix = "history-loader")
@Data
public class LoaderProperties {

    /**
     * The single step to run. Nothing runs unless a command is given.
     */
    private Command command = Command.NONE;

    private Mode mode = Mode.RESTORE;

    /**
     * Schema of the work database that holds every working table of this tool.
     */
    private String workSchema = "task_history_restore";

    /**
     * Time of the last change the replica received before replication stopped.
     */
    private LocalDateTime gapStart;

    /**
     * Time from which the replica receives changes again.
     */
    private LocalDateTime gapEnd;

    /**
     * The moment the primary was read. Required for a back-test; in a restore the snapshot step records it.
     */
    private LocalDateTime asOf;

    /**
     * How long one COPY that reads rows from the primary or the replica may run. It replaces the server's
     * statement_timeout (60 seconds on the production primary) for that statement alone. Zero means no limit.
     */
    private Duration copyTimeout = Duration.ofHours(1);

    private final Calibration calibration = new Calibration();
    private final Planning planning = new Planning();
    private final Apply apply = new Apply();

    public enum Command {
        NONE, SNAPSHOT, EXTRACT, PLAN, REPORT, BACKTEST, APPLY, ROLLBACK
    }

    public enum Mode {
        /**
         * Rebuild the real gap from the primary and App Insights.
         */
        RESTORE,
        /**
         * Hide an intact period of real history, rebuild it, and compare. Never changes replica data.
         */
        BACKTEST
    }

    public enum RebuildMode {
        /**
         * Back up and delete a task's report records, then rebuild them from the completed history.
         */
        REPLACE,
        /**
         * Re-run the report functions over the existing records, as the product's own refresh does.
         */
        MERGE
    }

    public enum Target {
        /**
         * The local replica in Docker (docker-compose.replica.yml): an end-to-end trial. Each task's rows are
         * copied there from the replica first, and the replica itself is only read.
         */
        LOCAL,
        /**
         * The replica itself.
         */
        REPLICA
    }

    @Data
    public static class Calibration {
        /**
         * Length of the intact period before the gap that typical delays and the system user are learnt from.
         */
        private Duration lookback = Duration.ofDays(7);
        private Duration defaultCreationLag = Duration.ofSeconds(10);
        private Duration defaultCompletionLag = Duration.ofSeconds(62);
    }

    @Data
    public static class Planning {
        private int batchSize = 2000;
        /**
         * Where inside a request the history time is taken to fall: 0 is its start, 1 its end.
         */
        private double requestTimeFraction = 0.5;
        /**
         * A rebuilt row is dropped when a real row with the same action exists this close to it.
         */
        private Duration matchTolerance = Duration.ofSeconds(5);
        /**
         * Reconfiguration log lines for one task this close together count as one reconfiguration.
         */
        private Duration reconfigureWindow = Duration.ofSeconds(60);
        /**
         * A primary row changed more recently than this may still be on its way to the replica.
         */
        private Duration settlePeriod = Duration.ofMinutes(15);
        private boolean duplicateCreationRow = true;
        private boolean includeWarnings = true;
        private boolean includeReconfiguration = true;
    }

    @Data
    public static class Apply {
        /**
         * The database APPLY and ROLLBACK change. The replica has to be named: left alone, they run a trial.
         */
        private Target target = Target.LOCAL;
        /**
         * Must be set to true, on the command line, for APPLY or ROLLBACK to change replica data. A trial on
         * the local replica does not need it.
         */
        private boolean enabled;
        private RebuildMode rebuildMode = RebuildMode.REPLACE;
        /**
         * How long a statement on the replica waits for a lock, a task's row held by replication above all,
         * before that task fails and is left for the next run.
         */
        private Duration lockTimeout = Duration.ofSeconds(5);
        /**
         * Name of the primary's replication slot that feeds the replica's tasks table. Apply copies task
         * rows to the replica only once this slot is active and has passed the point where the primary
         * was read.
         */
        private String replicationSlot;
        /**
         * For a rehearsal on a restored copy, which has no replication to check.
         */
        private boolean skipReplicationCheck;
        /**
         * Stop after this many tasks. Zero means no limit.
         */
        private int maxTasks;
    }
}
