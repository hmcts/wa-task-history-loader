package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PrimaryStateRepository.SlotState;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Target;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
    private static final String SLOT = "tm_slot";
    private static final String LSN = "0/16B3748";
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
    private PrimaryStateRepository primaryState;
    @Mock
    private SettingRepository settingRepository;

    private LoaderProperties properties;
    private ApplyStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.setMode(LoaderProperties.Mode.RESTORE);
        properties.getApply().setTarget(Target.REPLICA);
        properties.getApply().setEnabled(true);
        properties.getApply().setReplicationSlot(SLOT);
        step = new ApplyStep(
            properties, applyRepository, taskRestorer, localReplicaCopier, primaryState, settingRepository);
    }

    @Test
    void runsTheApplyCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.APPLY);
    }

    @Test
    void refusesToRunOutsideRestoreMode() {
        properties.setMode(LoaderProperties.Mode.BACKTEST);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY only runs in RESTORE mode");

        verifyNoInteractions(applyRepository, taskRestorer, primaryState, settingRepository);
    }

    @Test
    void refusesToRunWhenApplyIsNotSwitchedOn() {
        properties.getApply().setEnabled(false);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.enabled=true");

        verifyNoInteractions(applyRepository, taskRestorer, primaryState, settingRepository);
    }

    @Test
    void claimsTheWorkAreaAndChecksTheReplicaBeforeFetchingTasksToApply() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        InOrder order = inOrder(taskRestorer, applyRepository);
        order.verify(applyRepository).claimFor(Target.REPLICA);
        order.verify(taskRestorer).checkReplica();
        order.verify(applyRepository).nextPlanned("", PAGE);
    }

    @Test
    void appliesNothingWhenTheWorkAreaBelongsToAnotherTarget() {
        doThrow(new IllegalStateException("holds the plan and the audit of an APPLY to LOCAL"))
            .when(applyRepository).claimFor(Target.REPLICA);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("APPLY to LOCAL");

        nothingWasApplied();
    }

    // ---------------------------------------------------------------- a trial on the local replica

    @Test
    void theTargetIsTheLocalReplicaUnlessTheReplicaIsNamed() {
        assertThat(new LoaderProperties().getApply().getTarget()).isEqualTo(Target.LOCAL);
    }

    @Test
    void trialNeedsNoSwitchAndHasNoReplicationToWaitFor() {
        runAsTrial();
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        verify(applyRepository).claimFor(Target.LOCAL);
        verify(applyRepository, never()).hasPlannedTaskRowCopies();
        verifyNoInteractions(primaryState, settingRepository);
    }

    @Test
    void trialGivesTheLocalReplicaEachPageOfTasksBeforeApplyingThem() {
        runAsTrial();
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", PAGE)).thenReturn(List.of(T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any(), any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(localReplicaCopier, taskRestorer);
        order.verify(localReplicaCopier).copy(List.of("t1", "t2"));
        order.verify(taskRestorer).apply(T1, RebuildMode.REPLACE);
        order.verify(taskRestorer).apply(T2, RebuildMode.REPLACE);
        order.verify(localReplicaCopier).copy(List.of("t3"));
        order.verify(taskRestorer).apply(T3, RebuildMode.REPLACE);
    }

    // ---------------------------------------------------------------- replication gate

    @Test
    void skipsTheReplicationGateWhenItIsSwitchedOff() {
        properties.getApply().setSkipReplicationCheck(true);
        properties.getApply().setReplicationSlot(null);
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        verifyNoInteractions(primaryState, settingRepository);
    }

    @Test
    void skipsTheReplicationGateWhenNoTaskRowCopiesArePlanned() {
        properties.getApply().setReplicationSlot(null);
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(false);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        step.run();

        verifyNoInteractions(primaryState, settingRepository);
    }

    @Test
    void blankSlotNameFailsAndAppliesNothing() {
        properties.getApply().setReplicationSlot("  ");
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.replication-slot");

        nothingWasApplied();
    }

    @Test
    void missingSlotNameFails() {
        properties.getApply().setReplicationSlot(null);
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.apply.replication-slot");
    }

    @Test
    void missingStoredLogPositionTellsTheOperatorToRunSnapshotAndPlanAgain() {
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);
        when(settingRepository.find(SettingRepository.SNAPSHOT_LSN)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Run SNAPSHOT and PLAN again");

        verifyNoInteractions(primaryState);
    }

    @Test
    void anUnknownSlotFailsNamingTheSlot() {
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);
        when(settingRepository.find(SettingRepository.SNAPSHOT_LSN)).thenReturn(Optional.of(LSN));
        when(primaryState.slotState(SLOT, LSN)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("The primary has no replication slot named " + SLOT + ".");
    }

    @Test
    void anInactiveSlotFails() {
        slotIs(new SlotState(false, true));

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Replication slot " + SLOT + " is not active");

        nothingWasApplied();
    }

    @Test
    void anActiveSlotThatHasNotPassedTheSnapshotPositionFailsNamingThePosition() {
        slotIs(new SlotState(true, false));

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("has not yet confirmed")
            .hasMessageContaining(LSN);

        nothingWasApplied();
    }

    @Test
    void anActiveSlotThatHasPassedTheSnapshotPositionLetsApplyProceed() {
        slotIs(new SlotState(true, true));
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of());

        assertThatCode(() -> step.run()).doesNotThrowAnyException();

        verify(applyRepository).nextPlanned("", PAGE);
    }

    // ---------------------------------------------------------------- paging through the plan

    @Test
    void appliesEveryPlannedTaskPageAfterPageUntilNoneRemain() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", PAGE)).thenReturn(List.of(T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(any(), any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        InOrder order = inOrder(taskRestorer);
        order.verify(taskRestorer).apply(T1, RebuildMode.REPLACE);
        order.verify(taskRestorer).apply(T2, RebuildMode.REPLACE);
        order.verify(taskRestorer).apply(T3, RebuildMode.REPLACE);
        verify(taskRestorer, times(3)).apply(any(), any());
        verifyNoInteractions(localReplicaCopier);
    }

    @Test
    void stopsEarlyAtMaxTasksByAskingForOnlyTheRemainingTasks() {
        properties.getApply().setMaxTasks(3);
        when(applyRepository.nextPlanned("", 3)).thenReturn(List.of(T1, T2));
        when(applyRepository.nextPlanned("t2", 1)).thenReturn(List.of(T3));
        when(taskRestorer.apply(any(), any())).thenReturn(ApplyOutcome.INSERTED);

        step.run();

        verify(applyRepository, times(2)).nextPlanned(anyString(), anyInt());
        verify(taskRestorer, times(3)).apply(any(), any());
    }

    @Test
    void appliesWithTheConfiguredRebuildMode() {
        properties.getApply().setRebuildMode(RebuildMode.MERGE);
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1));
        when(applyRepository.nextPlanned("t1", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(T1, RebuildMode.MERGE)).thenReturn(ApplyOutcome.SYNCED);

        step.run();

        verify(taskRestorer).apply(T1, RebuildMode.MERGE);
    }

    @Test
    void carriesOnAndFinishesNormallyWhenSomeTasksFailOrAreDeferred() {
        when(applyRepository.nextPlanned("", PAGE)).thenReturn(List.of(T1, T2, T3));
        when(applyRepository.nextPlanned("t3", PAGE)).thenReturn(List.of());
        when(taskRestorer.apply(T1, RebuildMode.REPLACE)).thenReturn(ApplyOutcome.FAILED);
        when(taskRestorer.apply(T2, RebuildMode.REPLACE)).thenReturn(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT);
        when(taskRestorer.apply(T3, RebuildMode.REPLACE)).thenReturn(ApplyOutcome.SEEDED);

        assertThatCode(() -> step.run()).doesNotThrowAnyException();

        verify(taskRestorer).apply(T3, RebuildMode.REPLACE);
    }

    private void runAsTrial() {
        properties.getApply().setTarget(Target.LOCAL);
        properties.getApply().setEnabled(false);
        properties.getApply().setReplicationSlot(null);
    }

    private void slotIs(SlotState state) {
        when(applyRepository.hasPlannedTaskRowCopies()).thenReturn(true);
        when(settingRepository.find(SettingRepository.SNAPSHOT_LSN)).thenReturn(Optional.of(LSN));
        when(primaryState.slotState(SLOT, LSN)).thenReturn(Optional.of(state));
    }

    private void nothingWasApplied() {
        verify(applyRepository, never()).nextPlanned(anyString(), anyInt());
        verifyNoInteractions(taskRestorer);
    }

    private static PlannedTask task(String taskId) {
        HistoryRows none = new HistoryRows("[]", 0);
        return new PlannedTask(taskId, true, false, LocalDateTime.parse("2026-11-05T10:00:00"), "{}", none, none);
    }
}
