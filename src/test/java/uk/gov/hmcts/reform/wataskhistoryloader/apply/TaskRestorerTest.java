package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The order in which one task touches the replica and the audit in the work database.
 */
@ExtendWith(MockitoExtension.class)
class TaskRestorerTest {

    private static final String TASK_ID = "t1";
    private static final String LOCK_TIMEOUT = "canceling statement due to lock timeout";
    private static final LocalDateTime SNAPSHOT_TIME = LocalDateTime.parse("2026-11-05T10:00:00");
    private static final PlannedTask PLANNED = new PlannedTask(
        TASK_ID, true, false, SNAPSHOT_TIME, "{}", new HistoryRows("[]", 0), new HistoryRows("[]", 0));
    private static final AppliedTask APPLIED = new AppliedTask(TASK_ID, false, List.of(7L), ReportRecords.NONE);

    @Mock
    private PlatformTransactionManager replicaTransactions;
    @Mock
    private ReplicaWriter replicaWriter;
    @Mock
    private ApplyRepository applyRepository;
    @Mock
    private PrimaryStateRepository primaryState;

    private final SimpleTransactionStatus replicaTransaction = new SimpleTransactionStatus();
    private TaskRestorer restorer;

    @BeforeEach
    void setUp() {
        when(replicaTransactions.getTransaction(any())).thenReturn(replicaTransaction);
        restorer = new TaskRestorer(
            new TransactionTemplate(replicaTransactions), replicaWriter, applyRepository, primaryState);
    }

    @Test
    void savesTheAuditBeforeTheReplicaCommits() {
        ApplyResult result = result(ApplyOutcome.INSERTED);
        when(replicaWriter.apply(PLANNED, RebuildMode.REPLACE)).thenReturn(result);

        assertThat(restorer.apply(PLANNED, RebuildMode.REPLACE)).isEqualTo(ApplyOutcome.INSERTED);

        InOrder order = inOrder(replicaWriter, applyRepository, replicaTransactions);
        order.verify(replicaWriter).apply(PLANNED, RebuildMode.REPLACE);
        order.verify(applyRepository).recordApplied(TASK_ID, result, RebuildMode.REPLACE);
        order.verify(replicaTransactions).commit(replicaTransaction);
        assertThat(replicaTransaction.isRollbackOnly()).isFalse();
        verifyNoInteractions(primaryState);
    }

    @Test
    void taskTheReplicaChangedSincePlanningIsNotRecorded() {
        when(replicaWriter.apply(PLANNED, RebuildMode.MERGE)).thenReturn(ApplyResult.skipped());

        assertThat(restorer.apply(PLANNED, RebuildMode.MERGE)).isEqualTo(ApplyOutcome.SKIPPED_REPLICA_CHANGED);

        verifyNoInteractions(applyRepository, primaryState);
    }

    @Test
    void createdTaskIsKeptWhenThePrimaryStillHasTheRowThatWasRead() {
        ApplyResult result = result(ApplyOutcome.SEEDED);
        when(replicaWriter.apply(PLANNED, RebuildMode.REPLACE)).thenReturn(result);
        when(primaryState.isUnchanged(TASK_ID, SNAPSHOT_TIME)).thenReturn(true);

        assertThat(restorer.apply(PLANNED, RebuildMode.REPLACE)).isEqualTo(ApplyOutcome.SEEDED);

        verify(applyRepository).recordApplied(TASK_ID, result, RebuildMode.REPLACE);
        assertThat(replicaTransaction.isRollbackOnly()).isFalse();
    }

    @Test
    void createdTaskIsTakenOutAgainAndDeferredWhenThePrimaryHasChangedIt() {
        when(replicaWriter.apply(PLANNED, RebuildMode.REPLACE)).thenReturn(result(ApplyOutcome.SEEDED));
        when(primaryState.isUnchanged(TASK_ID, SNAPSHOT_TIME)).thenReturn(false);

        assertThat(restorer.apply(PLANNED, RebuildMode.REPLACE))
            .isEqualTo(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT);

        assertThat(replicaTransaction.isRollbackOnly()).isTrue();
        verify(applyRepository).defer(TASK_ID);
        verify(applyRepository, never()).recordApplied(any(), any(), any());
    }

    @Test
    void taskThatFailsIsRolledBackAndTheReasonRecorded() {
        when(replicaWriter.apply(PLANNED, RebuildMode.REPLACE))
            .thenThrow(new IllegalStateException("the history row the plan copies from no longer exists"));

        assertThat(restorer.apply(PLANNED, RebuildMode.REPLACE)).isEqualTo(ApplyOutcome.FAILED);

        verify(replicaTransactions).rollback(replicaTransaction);
        verify(applyRepository).recordFailure(
            TASK_ID, "APPLY", "the history row the plan copies from no longer exists");
        verify(applyRepository, never()).recordApplied(any(), any(), any());
    }

    @Test
    void recordedReasonOfADatabaseFailureIsWhatTheDatabaseSaid() {
        when(replicaWriter.apply(PLANNED, RebuildMode.REPLACE)).thenThrow(new CannotAcquireLockException(
            "PreparedStatementCallback; SQL [select ...]", new SQLException(LOCK_TIMEOUT)));

        assertThat(restorer.apply(PLANNED, RebuildMode.REPLACE)).isEqualTo(ApplyOutcome.FAILED);

        verify(applyRepository).recordFailure(TASK_ID, "APPLY", LOCK_TIMEOUT);
    }

    @Test
    void rollbackForgetsTheTaskOnlyAfterTheReplicaHasCommitted() {
        assertThat(restorer.rollback(APPLIED)).isTrue();

        InOrder order = inOrder(replicaWriter, replicaTransactions, applyRepository);
        order.verify(replicaWriter).rollback(APPLIED);
        order.verify(replicaTransactions).commit(replicaTransaction);
        order.verify(applyRepository).forget(TASK_ID);
    }

    @Test
    void rollbackThatFailsKeepsTheTaskInTheAuditAndRecordsTheReason() {
        doThrow(new CannotAcquireLockException("locked", new SQLException(LOCK_TIMEOUT)))
            .when(replicaWriter).rollback(APPLIED);

        assertThat(restorer.rollback(APPLIED)).isFalse();

        verify(replicaTransactions).rollback(replicaTransaction);
        verify(applyRepository).recordFailure(TASK_ID, "ROLLBACK", LOCK_TIMEOUT);
        verify(applyRepository, never()).forget(any());
    }

    private static ApplyResult result(ApplyOutcome outcome) {
        return new ApplyResult(outcome, List.of(7L), List.of(), ReportRecords.NONE);
    }
}
