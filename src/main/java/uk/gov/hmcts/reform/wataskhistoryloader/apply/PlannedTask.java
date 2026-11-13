package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import java.time.LocalDateTime;

/**
 * One planned task as APPLY sends it to the replica. Its rows are JSON documents built in the work database,
 * which the replica turns into rows of its own tables.
 *
 * @param onReplica    whether the replica had a row for the task when it was planned
 * @param copyTaskRow  the plan found that row missing or out of date
 * @param snapshotTime when the primary last changed the task, as the snapshot saw it
 * @param taskRow      the primary's row of the task
 * @param historyRows  the missing history rows, oldest first
 * @param snapshotRows the history row that records the primary's row itself, which the replica's own trigger
 *                     writes when the tasks row is copied
 */
record PlannedTask(String taskId,
                   boolean onReplica,
                   boolean copyTaskRow,
                   LocalDateTime snapshotTime,
                   String taskRow,
                   HistoryRows historyRows,
                   HistoryRows snapshotRows) {

    /**
     * History rows to insert, as a JSON array. Each element names the replica's row it is a copy of, if any
     * ({@code base_update_id}), and the {@code values} laid over that copy.
     */
    record HistoryRows(String json, int count) {

        boolean isEmpty() {
            return count == 0;
        }
    }
}
