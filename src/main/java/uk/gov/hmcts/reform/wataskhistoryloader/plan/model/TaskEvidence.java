package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Everything known about one task when its missing history is worked out.
 *
 * @param onReplica         whether the task has a row in the replica's tasks table
 * @param replicaRowUpdated last_updated_timestamp of that replica row, if there is one
 * @param existingRows      the task's real history rows: the latest one before the gap and every later one,
 *                          oldest first
 * @param events            App Insights records for the task, oldest first
 */
public record TaskEvidence(TaskSnapshot snapshot,
                           boolean onReplica,
                           LocalDateTime replicaRowUpdated,
                           List<HistoryRow> existingRows,
                           List<TelemetryEvent> events) {
}
