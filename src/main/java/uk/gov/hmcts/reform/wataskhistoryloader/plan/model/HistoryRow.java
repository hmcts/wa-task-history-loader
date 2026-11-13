package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.LocalDateTime;

/**
 * A real row of the replica's task_history, reduced to the fields the plan reasons about.
 */
public record HistoryRow(long updateId,
                         LocalDateTime updated,
                         String action,
                         String updatedBy,
                         String state,
                         String assignee,
                         String terminationReason,
                         String terminationProcess,
                         LocalDateTime lastReconfigurationTime,
                         LocalDateTime reconfigureRequestTime) {
}
