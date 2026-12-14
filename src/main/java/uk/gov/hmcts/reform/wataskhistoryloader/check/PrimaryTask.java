package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;

/**
 * A task as the primary had it when CHECK read it: its state, and when it was last changed.
 */
record PrimaryTask(String taskId, String state, LocalDateTime lastUpdated) {
}
