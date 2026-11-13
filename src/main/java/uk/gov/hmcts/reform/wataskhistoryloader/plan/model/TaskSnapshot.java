package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.LocalDateTime;

/**
 * The fields of a task's current primary row that the plan reasons about. The row is the exact record
 * of the task's last change.
 */
public record TaskSnapshot(String taskId,
                           LocalDateTime created,
                           String state,
                           String assignee,
                           boolean autoAssigned,
                           String terminationReason,
                           String terminationProcess,
                           LocalDateTime lastUpdated,
                           String lastUpdatedUser,
                           String lastUpdatedAction,
                           LocalDateTime lastReconfigurationTime,
                           LocalDateTime reconfigureRequestTime) {
}
