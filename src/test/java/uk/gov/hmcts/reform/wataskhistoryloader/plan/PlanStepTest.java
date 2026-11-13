package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.GAP_END;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.GAP_START;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.calibration;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.settings;

@ExtendWith(MockitoExtension.class)
class PlanStepTest {

    private static final PlanSettings SETTINGS = settings().build();
    private static final Calibration CALIBRATION = calibration().build();

    @Mock
    private PlanSettingsFactory settingsFactory;
    @Mock
    private CalibrationRepository calibrationRepository;
    @Mock
    private PlanRepository planRepository;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Captor
    private ArgumentCaptor<List<TaskPlan>> savedPlans;

    private LoaderProperties properties;
    private PlanStep step;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.getPlanning().setBatchSize(2);
        step = new PlanStep(properties, settingsFactory, calibrationRepository, planRepository,
                            new TransactionTemplate(transactionManager));
    }

    private void settingsAndCalibrationAreAvailable() {
        when(settingsFactory.create()).thenReturn(SETTINGS);
        when(calibrationRepository.calibrate(any(), any(), any(), any())).thenReturn(CALIBRATION);
    }

    @Test
    void runsThePlanCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.PLAN);
    }

    @Test
    void clearsTheOldPlanBeforePlanningAnything() {
        settingsAndCalibrationAreAvailable();
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of());

        step.run();

        InOrder order = inOrder(planRepository);
        order.verify(planRepository).clearPlan();
        order.verify(planRepository).nextTaskIds("", 2);
    }

    @Test
    void pagesThroughTaskIdsUntilAnEmptyPage() {
        settingsAndCalibrationAreAvailable();
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of("t1", "t2"));
        when(planRepository.nextTaskIds("t2", 2)).thenReturn(List.of("t3"));
        when(planRepository.nextTaskIds("t3", 2)).thenReturn(List.of());
        stubEvidence(List.of("t1", "t2"));
        stubEvidence(List.of("t3"));

        step.run();

        InOrder order = inOrder(planRepository);
        order.verify(planRepository).nextTaskIds("", 2);
        order.verify(planRepository).nextTaskIds("t2", 2);
        order.verify(planRepository).nextTaskIds("t3", 2);
        verify(planRepository, times(3)).nextTaskIds(anyString(), anyInt());
    }

    @Test
    void savesOnePlanPerTaskIdOfEachBatchInItsOwnTransaction() {
        settingsAndCalibrationAreAvailable();
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of("t1", "t2"));
        when(planRepository.nextTaskIds("t2", 2)).thenReturn(List.of("t3"));
        when(planRepository.nextTaskIds("t3", 2)).thenReturn(List.of());
        stubEvidence(List.of("t1", "t2"));
        stubEvidence(List.of("t3"));

        step.run();

        verify(planRepository, times(2)).save(savedPlans.capture());
        assertThat(savedPlans.getAllValues())
            .extracting(plans -> plans.stream().map(TaskPlan::taskId).toList())
            .containsExactly(List.of("t1", "t2"), List.of("t3"));
        verify(transactionManager, times(2)).commit(any());
    }

    @Test
    void loadsEvidenceForEachBatchWithTheResolvedSettingsAndMode() {
        settingsAndCalibrationAreAvailable();
        properties.setMode(LoaderProperties.Mode.BACKTEST);
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of("t1"));
        when(planRepository.nextTaskIds("t1", 2)).thenReturn(List.of());
        stubEvidence(List.of("t1"), LoaderProperties.Mode.BACKTEST);

        step.run();

        verify(planRepository).loadEvidence(List.of("t1"), SETTINGS, LoaderProperties.Mode.BACKTEST);
    }

    @Test
    void calibratesOnTheLookbackWindowBeforeTheGapWithTheConfiguredDefaults() {
        settingsAndCalibrationAreAvailable();
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of());

        step.run();

        verify(calibrationRepository).calibrate(
            GAP_START.minusDays(7), GAP_START, Duration.ofSeconds(10), Duration.ofSeconds(62));
    }

    @Test
    void passesCustomCalibrationSettingsThrough() {
        settingsAndCalibrationAreAvailable();
        properties.getCalibration().setLookback(Duration.ofHours(36));
        properties.getCalibration().setDefaultCreationLag(Duration.ofSeconds(4));
        properties.getCalibration().setDefaultCompletionLag(Duration.ofSeconds(90));
        when(planRepository.nextTaskIds("", 2)).thenReturn(List.of());

        step.run();

        verify(calibrationRepository).calibrate(
            GAP_START.minusHours(36), GAP_START, Duration.ofSeconds(4), Duration.ofSeconds(90));
    }

    @Test
    void doesNotTouchThePlanWhenTheSettingsAreIncomplete() {
        doThrow(new IllegalStateException("Set history-loader.gap-start")).when(settingsFactory).create();

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Set history-loader.gap-start");

        verifyNoInteractions(planRepository);
        verify(calibrationRepository, never()).calibrate(any(), any(), any(), any());
    }

    private void stubEvidence(List<String> taskIds) {
        stubEvidence(taskIds, LoaderProperties.Mode.RESTORE);
    }

    private void stubEvidence(List<String> taskIds, LoaderProperties.Mode mode) {
        Map<String, TaskEvidence> evidence = new HashMap<>();
        taskIds.forEach(taskId -> evidence.put(taskId, createdAfterTheGap(taskId)));
        when(planRepository.loadEvidence(taskIds, SETTINGS, mode)).thenReturn(evidence);
    }

    /** A task the replica lacks that was created after the gap ended: planned as UNRESOLVED, no rows. */
    private static TaskEvidence createdAfterTheGap(String taskId) {
        TaskSnapshot snapshot = new TaskSnapshot(taskId, GAP_END.plusHours(1), "UNASSIGNED", null, false, null,
                                                 null, GAP_END.plusHours(2), "system", "Configure", null, null);
        return new TaskEvidence(snapshot, false, null, List.of(), List.of());
    }
}
