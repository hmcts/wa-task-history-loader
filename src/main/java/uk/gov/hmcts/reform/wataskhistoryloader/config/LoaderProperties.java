package uk.gov.hmcts.reform.wataskhistoryloader.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Settings for one restore, or back-test, of replica task history. All times are UTC.
 */
@Component
@ConfigurationProperties(prefix = "history-loader")
@Data
public class LoaderProperties {

    /**
     * The single step to run. Nothing runs unless a command is given.
     */
    private Command command = Command.NONE;

    /**
     * Schema of the work database that holds every working table of a restore.
     */
    private String workSchema = "task_history_restore";

    /**
     * Schema of the work database that BACKTEST works in, kept apart so a back-test never touches a restore.
     */
    private String backtestWorkSchema = "task_history_backtest";

    /**
     * Time of the last change the replica received before replication stopped.
     */
    private LocalDateTime gapStart;

    /**
     * Time from which the replica receives changes again.
     */
    private LocalDateTime gapEnd;

    /**
     * Only for BACKTEST: the moment to pretend the primary was read. A restore records the real moment itself.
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

    /**
     * The work schema this run uses.
     */
    public String workSchemaInUse() {
        return command == Command.BACKTEST ? backtestWorkSchema : workSchema;
    }

    /**
     * SNAPSHOT, EXTRACT, PLAN, REPORT, APPLY and ROLLBACK are the steps of a restore of the real gap. BACKTEST
     * is a whole back-test in one run: it hides an intact period of real history, rebuilds it and compares,
     * and never changes replica data.
     */
    public enum Command {
        NONE, SNAPSHOT, EXTRACT, PLAN, REPORT, APPLY, ROLLBACK, BACKTEST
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
         * The local replica, the cft_task_db schema of the work database: an end-to-end trial. Each task's rows
         * are copied there from the replica first, and the replica itself is only read.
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
         * Length of the intact period before the gap that Task Management's system user id is learnt from.
         */
        private Duration lookback = Duration.ofDays(7);
    }

    @Data
    public static class Planning {
        private int batchSize = 2000;
        /**
         * How long after an App Insights record its history row can have been stamped. A real row of the
         * same action within this time of a record is the row that record reports, and is not rebuilt;
         * reconfiguration log lines this close together are one reconfiguration.
         */
        private Duration matchTolerance = Duration.ofMinutes(1);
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
