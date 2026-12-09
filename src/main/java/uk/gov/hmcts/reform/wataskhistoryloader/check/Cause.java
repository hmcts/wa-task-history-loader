package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Why a task's state on the replica is not the primary's: the first place where the state is lost on its way
 * from the primary's row to the replica's tasks row, from there to task_history, and from there to
 * reportable_task.
 */
enum Cause {

    IN_SYNC("The replica shows the primary's state."),

    REPLICA_BEHIND("The primary changed the task after the newest change the replica has of any task:"
        + " replication has not delivered that change yet, because it is behind or has stopped."),

    LOST_IN_GAP("The primary changed the task during the replication gap, and the replica never received that"
        + " change. Nothing repairs this by itself: a row the replica has stays as it was until the primary"
        + " changes the task again, and a task whose creation was lost gets no later change either, because"
        + " replication skips a change to a row the replica does not have."),

    LOST_OUTSIDE_GAP("The replica never received a change the primary made outside the replication gap,"
        + " although it has newer changes of other tasks: replication lost changes at another time too. As in"
        + " the gap, nothing repairs this by itself."),

    HISTORY_ROW_MISSING("The replica's tasks row is up to date, but task_history has no row for its last change."),

    HISTORY_OUT_OF_ORDER("task_history has a row stamped later than the task's last change. The report record is"
        + " built from history in time order, so it ends on that row."),

    NO_REPORT_RECORD("History ends in the primary's state, but the task has no reportable_task row: the report"
        + " functions leave out a task whose history does not start with its creation."),

    REPORT_RECORD_STALE("History ends in the primary's state, but reportable_task was not rebuilt from it.");

    private final String explanation;

    Cause(String explanation) {
        this.explanation = explanation;
    }

    String explanation() {
        return explanation;
    }

    /**
     * Replication delivers changes in the order the primary made them. So a change made after the newest one the
     * replica has is still on its way, and an older one that is not there was passed over for good.
     */
    static Cause of(PrimaryTask primary, ReplicaTask replica, Gap gap, LocalDateTime replicaReached) {
        String state = primary.state();
        if (replica.isBehind(primary)) {
            LocalDateTime lacking = replica.lacks(primary);
            if (lacking.isAfter(replicaReached)) {
                return REPLICA_BEHIND;
            }
            return gap.contains(lacking) ? LOST_IN_GAP : LOST_OUTSIDE_GAP;
        }
        if (!Objects.equals(state, replica.historyState())) {
            return replica.historyRunsPastTaskRow() ? HISTORY_OUT_OF_ORDER : HISTORY_ROW_MISSING;
        }
        if (replica.reportState() == null) {
            return NO_REPORT_RECORD;
        }
        return Objects.equals(state, replica.reportState()) ? IN_SYNC : REPORT_RECORD_STALE;
    }
}
