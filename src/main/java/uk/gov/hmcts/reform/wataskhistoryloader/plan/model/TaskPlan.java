package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.util.List;

/**
 * The outcome of planning one task.
 *
 * @param issues evidence that was left out, with the reason
 * @param detail why the task is UNRESOLVED; null for any other status
 */
public record TaskPlan(String taskId,
                       boolean onReplica,
                       Status status,
                       List<PlannedRow> rows,
                       List<PlanIssue> issues,
                       String detail) {

    /**
     * The plan of a task that cannot be planned: nothing is inserted for it.
     */
    public static TaskPlan unresolved(String taskId, boolean onReplica, List<PlanIssue> issues, String reason) {
        return new TaskPlan(taskId, onReplica, Status.UNRESOLVED, List.of(), issues, reason);
    }

    /**
     * What PLAN decides. APPLY later moves a PLANNED task in task_plan on to APPLIED, or to DEFERRED when the
     * primary changed it after the snapshot.
     */
    public enum Status {
        /** There are history rows to add. */
        PLANNED,
        /** The replica already has everything. */
        NOTHING_TO_DO,
        /** The start of the task's history cannot be established from the available evidence. */
        UNRESOLVED
    }
}
