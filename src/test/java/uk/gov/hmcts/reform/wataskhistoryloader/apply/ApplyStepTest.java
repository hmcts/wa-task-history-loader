package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.time.Duration;
import java.time.LocalDateTime;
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
class ApplyStepTest {

    private static final int PAGE = ApplyRepository.PAGE_SIZE;
    private static final PlannedTask T1 = task("t1");
    private static final PlannedTask T2 = task("t2");
    private static final PlannedTask T3 = task("t3");

    @Mock
    private ApplyRepository applyRepository;
    @Mock
    private TaskRestorer taskRestorer;
    @Mock
    private LocalReplicaCopier localReplicaCopier;
    @Mock
    private FinalStateSync finalStateSync;

    private final MovableClock clock = new MovableClock();
    private final LogLines log = new LogLines();
    private LoaderProperties properties;
    private ApplyStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.getApply().setRealReplica(true);
        step = new ApplyStep(properties, applyRepository, taskRestorer, localReplicaCopier, finalStateSync, clock);
    }

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void runsTheApplyCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.APPLY);
    }

    @Test
    void claimsTheWorkAreaAndChecksTheReplicaBeforeFetchingTasksToApply() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        InOrder order = inOrder(taskRestorer, applyRepository);
        order.verify(applyRepository).claimFor(true);
        order.verify(taskRestorer).checkReplica();
        order.verify(applyRepository).nextPlanned("", PAGE);
    }

    @Test
    void appliesNothingWhenTheWorkAreaHoldsWorkAppliedToTheOtherReplica() {
        doThrow(new IllegalStateException("holds the plan and the audit of an APPLY to LOCAL"))
            .when(applyRepository).claimFor(true);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL");

        nothingWasApplied();
    }

    // ---------------------------------------------------------------- a trial on the local replica

    @Test
    void appliesToTheLocalReplicaUnlessTheRealOneIsAskedFor() {
        assertThat(new LoaderProperties().getApply().isRealReplica()).isFalse();
    }

    @Test
    void trialClaimsTheWorkAreaForTheLocalReplica() {
        runAsTrial();
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        verify(applyRepository).claimFor(false);
    }

    @Test
    void trialGivesTheLocalReplicaEachPageOfTasksBeforeApplyingThem() {
        runAsTrial();
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", PAGE)).thenReturn(List.of(T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(localReplicaCopier, taskRestorer);
        order.verify(localReplicaCopier).copy(List.of("t1", "t2"));
        order.verify(taskRestorer).apply(T1);
        order.verify(taskRestorer).apply(T2);
        order.verify(localReplicaCopier).copy(List.of("t3"));
        order.verify(taskRestorer).apply(T3);
    }

    // ---------------------------------------------------------------- paging through the plan

    @Test
    void appliesEveryPlannedTaskPageAfterPageUntilNoneRemain() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", PAGE)).thenReturn(List.of(T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(taskRestorer);
        order.verify(taskRestorer).apply(T1);
        order.verify(taskRestorer).apply(T2);
        order.verify(taskRestorer).apply(T3);
        verify(taskRestorer, times(3)).apply(any());
        verifyNoInteractions(localReplicaCopier);
    }

    @Test
    void stopsEarlyAtMaxTasksByAskingForOnlyTheRemainingTasks() {
        properties.getApply().setMaxTasks(3);
        when(applyRepository.nextPlanned("", 3)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", 1)).thenReturn(List.of(T3));
        when(taskRestorer.apply(any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        verify(applyRepository, times(2)).nextPlanned(anyString(), anyInt());
        verify(taskRestorer, times(3)).apply(any());
    }

    @Test
    void carriesOnAndFinishesNormallyWhenSomeTasksFailOrAreDeferred() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(T1)).thenReturn(ApplyOutcome.FAILED);
        when(taskRestorer.apply(T2)).thenReturn(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT);
        when(taskRestorer.apply(T3)).thenReturn(ApplyOutcome.SEEDED);

        assertThatCode(() -> step.run()).doesNotThrowAnyException();

        verify(taskRestorer).apply(T3);
    }

    @Test
    void bringsFinalStatesUpToDateOnceThePlanIsApplied() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1));
        when(applyRepository.nextPlanned("t1", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(T1)).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(taskRestorer, finalStateSync);
        order.verify(taskRestorer).apply(T1);
        order.verify(finalStateSync).run();
    }

    // ---------------------------------------------------------------- workers

    @Test
    void appliesOneTaskAtATimeUnlessMoreWorkersAreAskedFor() {
        assertThat(new LoaderProperties().getApply().getWorkers()).isEqualTo(1);
    }

    @Test
    void workersApplyTheTasksOfAPageAtTheSameTimeEachOnce() {
        properties.getApply().setWorkers(3);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        // Each task waits until all three are in progress, which only happens if they run side by side.
        CyclicBarrier allThreeAtOnce = new CyclicBarrier(3);
        when(taskRestorer.apply(any())).thenAnswer(call -> {
            allThreeAtOnce.await(5, TimeUnit.SECONDS);
            return ApplyOutcome.SEEDED;
        });

        step.run();

        verify(taskRestorer).apply(T1);
        verify(taskRestorer).apply(T2);
        verify(taskRestorer).apply(T3);
    }

    @Test
    void readsTheNextPageOnlyOnceEveryTaskOfThePageIsDone() {
        properties.getApply().setWorkers(2);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(taskRestorer, applyRepository);
        order.verify(taskRestorer, times(2)).apply(any());
        order.verify(applyRepository).nextPlanned("t2", PAGE);
    }

    @Test
    void stopsWhenSomethingOtherThanTheTaskFails() {
        properties.getApply().setWorkers(2);
        DataAccessResourceFailureException workDatabaseGone = new DataAccessResourceFailureException("gone");
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(taskRestorer.apply(T1)).thenThrow(workDatabaseGone);
        when(taskRestorer.apply(T2)).thenReturn(ApplyOutcome.INSERTED);

        assertThatThrownBy(() -> step.run()).isSameAs(workDatabaseGone);

        verify(applyRepository, never()).nextPlanned("t2", PAGE);
    }

    @Test
    void refusesToRunWithoutAWorker() {
        properties.getApply().setWorkers(0);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.workers must be at least 1");

        verify(applyRepository, never()).claimFor(anyBoolean());
        nothingWasApplied();
    }

    // ---------------------------------------------------------------- what the log says

    @Test
    void saysHowManyTasksThereAreToApplyBeforeTheFirst() {
        when(applyRepository.countPlanned()).thenReturn(3);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        assertThat(log.lines().getFirst())
            .isEqualTo("Applying the plan to the real replica. Tasks to apply: 3. Workers: 1");
    }

    @Test
    void saysWhenMaxTasksStopsTheRunBeforeThePlanIsDone() {
        properties.getApply().setMaxTasks(2);
        when(applyRepository.countPlanned()).thenReturn(3);
        when(applyRepository.nextPlanned("", 2)).thenReturn(List.of());

        step.run();

        assertThat(log.lines()).startsWith(
            "Applying the plan to the real replica. Tasks to apply: 2. Workers: 1",
            "3 tasks are planned. This run stops after 2, as history-loader.apply.max-tasks says.");
    }

    @Test
    void saysHowFarItIsWhileItWorksAndHowLongItTookAtTheEnd() {
        when(applyRepository.countPlanned()).thenReturn(3);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(5));
            return ApplyOutcome.INSERTED;
        });

        step.run();

        assertThat(log.lines()).containsExactly(
            "Applying the plan to the real replica. Tasks to apply: 3. Workers: 1",
            "APPLY: 2 of 3 tasks done (66.7%) in 10s. Speed: 0.2 tasks/s. About 5s left."
                + " Outcomes so far: {INSERTED=2}",
            "Applied 3 tasks to the real replica in 15s. Outcomes: {INSERTED=3}");
    }

    @Test
    void countsEveryOutcomeAndWarnsAboutTheTasksLeftUntouched() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(T1)).thenReturn(ApplyOutcome.FAILED);
        when(taskRestorer.apply(T2)).thenReturn(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT);
        when(taskRestorer.apply(T3)).thenReturn(ApplyOutcome.SEEDED);

        step.run();

        assertThat(log.lines()).endsWith(
            "Applied 3 tasks to the real replica in 0s."
                + " Outcomes: {SEEDED=1, DEFERRED_CHANGED_SINCE_SNAPSHOT=1, FAILED=1}",
            "1 tasks failed and were left untouched. The reasons are in the apply_failure table.",
            "1 tasks changed on the primary after the snapshot. Run SNAPSHOT, EXTRACT, PLAN and APPLY again to"
                + " pick them up.");
    }

    private void runAsTrial() {
        properties.getApply().setRealReplica(false);
    }

    private void nothingWasApplied() {
        verify(applyRepository, never()).nextPlanned(anyString(), anyInt());
        verifyNoInteractions(taskRestorer, finalStateSync);
    }

    private static PlannedTask task(String taskId) {
        HistoryRows none = new HistoryRows("[]", 0);
        return new PlannedTask(taskId, true, LocalDateTime.parse("2026-11-05T10:00:00"), "{}", none, none);
    }
}
