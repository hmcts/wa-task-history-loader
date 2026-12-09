package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;

/**
 * A task as the primary has it now, under the names of its columns.
 */
record PrimaryTask(String taskId,
                   String caseId,
                   String state,
                   String terminationReason,
                   LocalDateTime created,
                   String lastUpdatedAction,
                   LocalDateTime lastUpdatedTimestamp) {

    /** As the report prints it: a terminated task says whether it was completed or cancelled. */
    @Override
    public String toString() {
        String reason = terminationReason == null ? "" : " (" + terminationReason + ")";
        return "%s%s, created at %s, last changed by %s at %s"
            .formatted(state, reason, created, lastUpdatedAction, lastUpdatedTimestamp);
    }
}
