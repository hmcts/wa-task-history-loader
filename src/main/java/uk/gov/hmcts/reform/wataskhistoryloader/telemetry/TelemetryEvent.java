package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import java.time.LocalDateTime;

/**
 * One successful task request, or one task log line, found in App Insights.
 *
 * @param itemId    App Insights' own id of the record; with the kind it makes loading repeatable
 * @param eventTime App Insights' timestamp of the request or log line (UTC), taken as the time of the change
 * @param actor     the user who made the request, when the matching log line was kept
 * @param assignee  for {@link TelemetryKind#ASSIGN}, the user the task was assigned to; null when unassigning
 * @param itemCount how many real records this sampled record stands for
 */
public record TelemetryEvent(TelemetryKind kind,
                             String itemId,
                             String taskId,
                             LocalDateTime eventTime,
                             String actor,
                             String assignee,
                             String operationId,
                             int itemCount) {
}
