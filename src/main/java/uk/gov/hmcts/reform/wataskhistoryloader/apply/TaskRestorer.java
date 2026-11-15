package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode;

import java.util.Objects;

/**
 * Applies or rolls back one task at a time: one replica transaction per task, so a task that fails is undone
 * on its own, and its row is locked no longer than it takes to change it. In a trial the local replica is
 * the replica meant here.
 *
 * <p>The replica and the audit in the work database cannot commit together. They are ordered so that the
 * audit always covers at least what the replica holds: APPLY saves it before the replica commits, ROLLBACK
 * removes it after. If the tool dies in between, the audit lists a task the replica did not change, which a
 * new PLAN or a ROLLBACK puts right; it never misses one that it did.
 */
@Component
@Slf4j
class TaskRestorer {

    private final TransactionTemplate targetTransaction;
    private final ReplicaWriter replicaWriter;
    private final ApplyRepository applyRepository;
    private final PrimaryStateRepository primaryState;

    TaskRestorer(@Qualifier("targetTransaction") TransactionTemplate targetTransaction,
                 ReplicaWriter replicaWriter,
                 ApplyRepository applyRepository,
                 PrimaryStateRepository primaryState) {
        this.targetTransaction = targetTransaction;
        this.replicaWriter = replicaWriter;
        this.applyRepository = applyRepository;
        this.primaryState = primaryState;
    }

    /**
     * Fails when the replica cannot be reached or does not look as expected. Called before the first task.
     */
    void checkReplica() {
        replicaWriter.checkReplica();
    }

    /**
     * Applies one planned task.
     *
     * <p>A task the replica never had is created from its snapshot row. If the primary changed the task after
     * it was read, the replica may already have skipped that change, and keeping the older row would lose it
     * for good. So once the task is created, and before it is committed, the primary is asked whether its
     * row is still the one that was read; if not, the task is taken out again and left for the next
     * snapshot. A change made after that question waits behind the uncommitted row and is applied normally.
     */
    ApplyOutcome apply(PlannedTask task, RebuildMode rebuildMode) {
        ApplyOutcome outcome;
        try {
            outcome = targetTransaction.execute(replica -> {
                ApplyResult result = replicaWriter.apply(task, rebuildMode);
                if (result.outcome() == ApplyOutcome.SEEDED
                    && !primaryState.isUnchanged(task.taskId(), task.snapshotTime())) {
                    replica.setRollbackOnly();
                    return ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT;
                }
                if (result.outcome() != ApplyOutcome.SKIPPED_REPLICA_CHANGED) {
                    applyRepository.recordApplied(task.taskId(), result, rebuildMode);
                }
                return result.outcome();
            });
        } catch (DataAccessException | TransactionException | IllegalStateException e) {
            fail(task.taskId(), "APPLY", e);
            return ApplyOutcome.FAILED;
        }
        if (outcome == ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT) {
            applyRepository.defer(task.taskId());
        }
        return outcome;
    }

    /**
     * Rolls one applied task back. Returns false when that failed and the task still carries the applied rows.
     */
    boolean rollback(AppliedTask task) {
        try {
            targetTransaction.executeWithoutResult(replica -> replicaWriter.rollback(task));
        } catch (DataAccessException | TransactionException e) {
            fail(task.taskId(), "ROLLBACK", e);
            return false;
        }
        applyRepository.forget(task.taskId());
        return true;
    }

    private void fail(String taskId, String step, RuntimeException failure) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
        log.warn("{} of task {} failed: {}", step, taskId, cause.getMessage());
        applyRepository.recordFailure(taskId, step, Objects.toString(cause.getMessage(), cause.toString()));
    }
}
