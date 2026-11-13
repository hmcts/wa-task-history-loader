package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.LocalDateTime;

/**
 * Evidence the plan could not use, or the reason a task could not be planned.
 */
public record PlanIssue(String taskId, String issue, String eventKind, LocalDateTime eventTime) {
}
