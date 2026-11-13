package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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

    private LoaderProperties properties;
    private RollbackStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.getApply().setEnabled(true);
        step = new RollbackStep(properties, applyRepository, taskRestorer);
    }

    @Test
    void runsTheRollbackCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.ROLLBACK);
    }

    @Test
    void refusesToRunWhenApplyIsNotSwitchedOn() {
        properties.getApply().setEnabled(false);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.enabled=true");

        verifyNoInteractions(applyRepository, taskRestorer);
    }

    @Test
    void checksTheReplicaBeforeFetchingAppliedTasks() {
        when(applyRepository.nextApplied("", PAGE)).thenReturn(List.of());

        step.run();

        InOrder order = inOrder(taskRestorer, applyRepository);
        order.verify(taskRestorer).checkReplica();
        order.verify(applyRepository).nextApplied("", PAGE);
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

    private static AppliedTask task(String taskId) {
        return new AppliedTask(taskId, false, List.of(), ReportRecords.NONE);
    }
}
