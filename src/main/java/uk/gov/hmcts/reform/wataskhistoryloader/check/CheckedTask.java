package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;

/**
 * A task with what each database holds for it, and why the two differ.
 */
record CheckedTask(PrimaryTask primary, ReplicaTask replica, Cause cause) {

    static CheckedTask of(PrimaryTask primary, ReplicaTask replica, Gap gap, LocalDateTime replicaReached) {
        return new CheckedTask(primary, replica, Cause.of(primary, replica, gap, replicaReached));
    }

    String taskId() {
        return primary.taskId();
    }

    String caseId() {
        return primary.caseId();
    }

    boolean inSync() {
        return cause == Cause.IN_SYNC;
    }

    /** Whether the replica's tasks row itself is behind, rather than what the replica builds from it. */
    boolean rowIsBehind() {
        return replica.isBehind(primary);
    }

    /**
     * The time of the last change the replica has of the task: what the primary did to the task after it never
     * arrived. For a task the replica does not have, that is everything since the task was created.
     */
    LocalDateTime replicaLastChanged() {
        return replica.taskUpdated() == null ? primary.created() : replica.taskUpdated();
    }

    /** The time of the change the replica lacks of the task. */
    LocalDateTime lostChange() {
        return replica.lacks(primary);
    }

    /** As the report prints it. */
    @Override
    public String toString() {
        return "case %s task %s: primary %s; replica %s".formatted(caseId(), taskId(), primary, replica);
    }
}
