package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Works out, task by task, the history rows the replica is missing, and stores them in the work database.
 * The replica is only read.
 */
@Component
@Slf4j
public class PlanStep implements LoaderStep {

    private final LoaderProperties properties;
    private final PlanSettingsFactory settingsFactory;
    private final CalibrationRepository calibrationRepository;
    private final PlanRepository planRepository;
    private final TransactionTemplate workTransaction;

    public PlanStep(LoaderProperties properties,
                    PlanSettingsFactory settingsFactory,
                    CalibrationRepository calibrationRepository,
                    PlanRepository planRepository,
                    @Qualifier("workTransaction") TransactionTemplate workTransaction) {
        this.properties = properties;
        this.settingsFactory = settingsFactory;
        this.calibrationRepository = calibrationRepository;
        this.planRepository = planRepository;
        this.workTransaction = workTransaction;
    }

    @Override
    public Command command() {
        return Command.PLAN;
    }

    @Override
    public void run() {
        plan(PlanMode.RESTORE);
    }

    public void plan(PlanMode mode) {
        PlanSettings settings = settingsFactory.create();

        //Find the system user by checking configure action
        HistoryPlanner planner = new HistoryPlanner(settings, systemUser(settings));

        planRepository.clearPlan();

        Map<TaskPlan.Status, Integer> tasksByStatus = new EnumMap<>(TaskPlan.Status.class);

        int rows = 0;
        String lastTaskId = "";

        // Get the first batch from primary_task
        List<String> taskIds = planRepository.nextTaskIds(lastTaskId, properties.getPlanning().getBatchSize());

        while (!taskIds.isEmpty()) {
            //Gathers everything known about the given tasks.
            //Load the evidence in the map
            Map<String, TaskEvidence> evidence = planRepository.loadEvidence(taskIds, settings, mode);
            List<TaskPlan> plans = taskIds.stream().map(evidence::get).map(planner::plan).toList();
            workTransaction.executeWithoutResult(status -> planRepository.save(plans));

            for (TaskPlan plan : plans) {
                tasksByStatus.merge(plan.status(), 1, Integer::sum);
                rows += plan.rows().size();
            }
            lastTaskId = taskIds.getLast();
            taskIds = planRepository.nextTaskIds(lastTaskId, properties.getPlanning().getBatchSize());
        }
        log.info("Planned {} history rows. Tasks by outcome: {}", rows, tasksByStatus);
    }

    // Find system user in task management. Without it no first row of a task can be rebuilt, so the run stops.
    private String systemUser(PlanSettings settings) {
        Duration lookback = properties.getCalibration().getLookback();

        String systemUser = calibrationRepository
            .findSystemUser(settings.gapStart().minus(lookback), settings.gapStart())
            .orElseThrow(() -> new IllegalStateException(
                "The replica has no Configure row in the " + lookback + " before the gap, so the user id Task"
                    + " Management writes on its own rows is unknown. Check history-loader.gap-start, or"
                    + " lengthen history-loader.calibration.lookback."));

        log.info("Calibrated on the {} before the gap: system user {}", lookback, systemUser);

        return systemUser;
    }
}
