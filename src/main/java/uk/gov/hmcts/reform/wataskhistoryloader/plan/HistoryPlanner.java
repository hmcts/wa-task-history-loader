package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanIssue;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;

import java.util.List;

/**
 * Works out which history rows one task is missing on the replica.
 *
 * <p>The evidence, in order of trust: the task's real history rows, the primary's current row (the exact
 * record of the task's last change), App Insights requests and log lines, whose timestamps are taken as
 * the time of the change, and finally rules for what App Insights did not keep. The planner reads nothing
 * and writes nothing; it only reasons.
 */
public class HistoryPlanner {

    private final PlanSettings settings;
    private final Calibration calibration;

    public HistoryPlanner(PlanSettings settings, Calibration calibration) {
        this.settings = settings;
        this.calibration = calibration;
    }

    public TaskPlan plan(TaskEvidence evidence) {
        Scope scope = Scope.of(evidence, settings);
        if (scope.isRefused()) {

            String taskId = evidence.snapshot().taskId();

            return new TaskPlan(taskId, evidence.onReplica(), scope.refusal(), false, List.of(),
                                List.of(new PlanIssue(taskId, scope.refusalReason(), null, null)),
                                scope.refusalReason());
        }
        List<Step> steps = new Timeline(evidence, scope, settings).steps();
        return new TaskWalk(evidence, scope, steps, settings, calibration).run();
    }
}
