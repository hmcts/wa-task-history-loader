package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * What the replica holds for a task, table by table: the state and the time of its tasks row, of the last row
 * of its history, and of its report record. A state is null where the replica has no such row. The history row
 * comes with its number: the replica numbers history rows in the order it writes them.
 */
record ReplicaTask(String taskId,
                   String taskState,
                   LocalDateTime taskUpdated,
                   String historyState,
                   LocalDateTime historyUpdated,
                   Long historyRow,
                   String reportState,
                   LocalDateTime reportUpdated) {

    boolean hasTaskRow() {
        return taskState != null;
    }

    /** Whether the tasks row does not show the primary's state: it is missing, or lacks a change. */
    boolean isBehind(PrimaryTask primary) {
        return !Objects.equals(primary.state(), taskState);
    }

    /**
     * The time of the change the replica lacks of the task. A row the replica has would have been brought up
     * to date by any change it received, so it lacks the primary's last one. A task it has no row for lacks
     * its creation: replication skips a change to a row that is not there, so no later change arrives either.
     * The creation also stands in for a task so old that the primary does not say when it last changed.
     */
    LocalDateTime lacks(PrimaryTask primary) {
        LocalDateTime lastChange = primary.lastUpdatedTimestamp();
        return hasTaskRow() && lastChange != null ? lastChange : primary.created();
    }

    /** Whether history has a row stamped later than the last change of the tasks row. */
    boolean historyRunsPastTaskRow() {
        return historyUpdated != null && taskUpdated != null && historyUpdated.isAfter(taskUpdated);
    }

    /** As the report prints it. */
    @Override
    public String toString() {
        return "tasks %s, task_history %s, reportable_task %s".formatted(
            row(taskState, taskUpdated), row(historyState, historyUpdated), row(reportState, reportUpdated));
    }

    private static String row(String state, LocalDateTime updated) {
        return state == null ? "has no row" : state + " at " + updated;
    }
}
