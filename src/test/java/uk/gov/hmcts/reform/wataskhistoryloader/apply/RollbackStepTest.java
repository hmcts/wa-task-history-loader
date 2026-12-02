package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RollbackStepTest {

    private static final int PAGE = ApplyRepository.PAGE_SIZE;
    private static final AppliedTask T1 = task("t1");
    private static final AppliedTask T2 = task("t2");
    private static final AppliedTask T3 = task("t3");

    @Mock
    private ApplyRepository applyRepository;
    @Mock
    private TaskRestorer taskRestorer;

    private final MovableClock clock = new MovableClock();
    private final LogLines log = new LogLines();
    private LoaderProperties properties;
    private RollbackStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.getApply().setRealReplica(true);
        step = new RollbackStep(properties, applyRepository, taskRestorer, clock);
    }

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void runsTheRollbackCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.ROLLBACK);
    }

    @Test
    void claimsTheWorkAreaAndChecksTheReplicaBeforeFetchingAppliedTasks() {
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of());

        step.run();

        InOrder order = inOrder(taskRestorer, applyRepository);
        order.verify(applyRepository).claimFor(true);
        order.verify(taskRestorer).checkReplica();
        order.verify(applyRepository).nextApplied("", PAGE);
    }

    @Test
    void rollsNothingBackWhenTheAuditBelongsToTheOtherReplica() {
        doThrow(new IllegalStateException("holds the plan and the audit of an APPLY to LOCAL"))
            .when(applyRepository).claimFor(true);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL");

        verify(applyRepository, never()).nextApplied(anyString(), anyInt());
        verifyNoInteractions(taskRestorer);
    }

    @Test
    void trialIsRolledBackOnTheLocalReplica() {
        properties.getApply().setRealReplica(false);
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of(T1));
        when(applyRepository.nextApplied("t1", PAGE)).thenReturn(List.of());
        when(taskRestorer.rollback(T1)).thenReturn(true);

        step.run();

        verify(applyRepository).claimFor(false);
        verify(taskRestorer).rollback(T1);
    }

    @Test
    void rollsBackEveryAppliedTaskPageAfterPageUntilNoneRemain() {
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextApplied("t2", PAGE)).thenReturn(List.of(T3));
        when(applyRepository.nextApplied("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.rollback(any())).thenReturn(true);

        step.run();

        InOrder order = inOrder(taskRestorer);
        order.verify(taskRestorer).rollback(T1);
        order.verify(taskRestorer).rollback(T2);
        order.verify(taskRestorer).rollback(T3);
        verify(taskRestorer, times(3)).rollback(any());
    }

    @Test
    void carriesOnAndFinishesNormallyWhenATaskCannotBeRolledBack() {
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextApplied("t2", PAGE)).thenReturn(List.of());
        when(taskRestorer.rollback(T1)).thenReturn(false);
        when(taskRestorer.rollback(T2)).thenReturn(true);

        assertThatCode(() -> step.run()).doesNotThrowAnyException();

        verify(taskRestorer).rollback(T2);
    }

    @Test
    void doesNotRollBackAnythingWhenNothingWasApplied() {
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of());

        step.run();

        verify(taskRestorer, never()).rollback(any());
    }

    @Test
    void workersRollBackTheTasksOfAPageAtTheSameTimeEachOnce() {
        properties.getApply().setWorkers(3);
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextApplied("t3", PAGE)).thenReturn(List.of());
        // Each task waits until all three are in progress, which only happens if they run side by side.
        CyclicBarrier allThreeAtOnce = new CyclicBarrier(3);
        when(taskRestorer.rollback(any())).thenAnswer(call -> {
            allThreeAtOnce.await(5, TimeUnit.SECONDS);
            return true;
        });

        step.run();

        verify(taskRestorer).rollback(T1);
        verify(taskRestorer).rollback(T2);
        verify(taskRestorer).rollback(T3);
    }

    @Test
    void refusesToRunWithoutAWorker() {
        properties.getApply().setWorkers(0);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.workers must be at least 1");

        verify(applyRepository, never()).claimFor(anyBoolean());
        verifyNoInteractions(taskRestorer);
    }

    @Test
    void saysHowManyTasksThereAreToRollBackBeforeTheFirst() {
        when(applyRepository.countApplied()).thenReturn(3);
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of());

        step.run();

        assertThat(log.lines().getFirst())
            .isEqualTo("Rolling back on the real replica. Tasks to roll back: 3. Workers: 1");
    }

    @Test
    void saysHowFarItIsWhileItWorksAndHowLongItTookAtTheEnd() {
        when(applyRepository.countApplied()).thenReturn(3);
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextApplied("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.rollback(any())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(5));
            return call.getArgument(0) != T2;
        });

        step.run();

        assertThat(log.lines()).containsExactly(
            "Rolling back on the real replica. Tasks to roll back: 3. Workers: 1",
            "ROLLBACK: 2 of 3 tasks done (66.7%) in 10s. Speed: 0.2 tasks/s. About 5s left."
                + " Outcomes so far: {ROLLED_BACK=1, FAILED=1}",
            "Rolled back 2 tasks on the real replica in 15s",
            "1 tasks could not be rolled back and still carry the applied rows. The reasons are in the"
                + " apply_failure table.");
    }

    private static AppliedTask task(String taskId) {
        return new AppliedTask(taskId, false, List.of(), ReportRecords.NONE);
    }
}
