package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;

/**
 * A task's report record on a replica, its row of reportable_task, which is what the reports show: the task's
 * state, and when the change the record was last built from was made. Both are null where the replica has no
 * report record of the task.
 */
record ReplicaTask(String taskId, String state, LocalDateTime lastUpdated) {

    /**
     * Whether the report record shows the primary's state. A record built from a later change than the last
     * one the primary had when it was read is in sync as well: the primary has changed the task again since,
     * and the replica has it.
     */
    boolean isInSyncWith(PrimaryTask primary) {
        if (state == null) {
            return false;
        }
        return state.equals(primary.state()) || isNewerThan(primary);
    }

    private boolean isNewerThan(PrimaryTask primary) {
        return lastUpdated != null && lastUpdated.isAfter(primary.lastUpdated());
    }
}
