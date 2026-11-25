package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.LocalDateTime;

/**
 * A piece of evidence the plan could not use, and why.
 */
public record PlanIssue(String taskId, String issue, String eventKind, LocalDateTime eventTime) {
}
