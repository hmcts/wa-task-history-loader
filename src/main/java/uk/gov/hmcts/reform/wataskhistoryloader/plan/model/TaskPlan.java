package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.util.List;

/**
 * The outcome of planning one task.
 *
 * @param syncTaskRow the replica's tasks row is missing or out of date and must be copied from the primary
 */
public record TaskPlan(String taskId,
                       boolean onReplica,
                       Status status,
                       boolean syncTaskRow,
                       List<PlannedRow> rows,
                       List<PlanIssue> issues,
                       String detail) {

    /**
     * What PLAN decides. APPLY later moves a PLANNED task in task_plan on to APPLIED, or to DEFERRED when the
     * primary changed it after the snapshot.
     */
    public enum Status {
        /** There are rows to insert, or the task row needs copying. */
        PLANNED,
        /** The replica already has everything. */
        NOTHING_TO_DO,
        /** The start of the task's history cannot be established from the available evidence. */
        UNRESOLVED
    }
}
