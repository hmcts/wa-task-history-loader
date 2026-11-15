package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;

import java.time.LocalDateTime;

/**
 * One dated piece of evidence about a task. A task's steps, in time order, are what the plan walks.
 */
sealed interface Step {

    LocalDateTime time();

    /**
     * Order of steps that share a time: what is already on the replica first, the primary's current row last.
     */
    int rank();

    /** A real history row that is already on the replica. */
    record Existing(HistoryRow row) implements Step {
        @Override
        public LocalDateTime time() {
            return row.updated();
        }

        @Override
        public int rank() {
            return 0;
        }
    }

    /**
     * The task's first history row, for a task the replica has never seen.
     *
     * @param observed whether the time is that of the initiation request rather than the task's created time
     */
    record Creation(LocalDateTime time, boolean observed) implements Step {
        @Override
        public int rank() {
            return 1;
        }
    }

    /** A request or log line from App Insights. Its timestamp is the time of the change it reports. */
    record Observed(TelemetryEvent event) implements Step {
        @Override
        public LocalDateTime time() {
            return event.eventTime();
        }

        @Override
        public int rank() {
            return 2;
        }
    }

    /** The task's latest reconfiguration, whose time the primary row records exactly. */
    record LastReconfiguration(LocalDateTime time) implements Step {
        @Override
        public int rank() {
            return 3;
        }
    }

    /** The primary's current row: the exact record of the task's last change. */
    record Snapshot(TaskSnapshot snapshot) implements Step {
        @Override
        public LocalDateTime time() {
            return snapshot.lastUpdated();
        }

        @Override
        public int rank() {
            return 4;
        }
    }
}
