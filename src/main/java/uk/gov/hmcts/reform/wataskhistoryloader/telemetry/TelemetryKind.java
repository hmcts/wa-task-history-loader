package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

/**
 * The kinds of App Insights record that tell us a task changed.
 */
public enum TelemetryKind {
    /** POST /task/{id}/initiation: the task was created in Task Management. */
    INITIATION,
    /** POST /task/{id}/claim. */
    CLAIM,
    /** POST /task/{id}/unclaim. */
    UNCLAIM,
    /** POST /task/{id}/assign; the log line also names the new assignee. */
    ASSIGN,
    /** POST /task/{id}/complete. */
    COMPLETE,
    /** POST /task/{id}/cancel. */
    CANCEL,
    /** POST /task/{id}/notes: a warning was added. */
    WARNING,
    /** Log line "Mark task-id {} to reconfigure". */
    MARK_RECONFIGURE,
    /** Log line "Re-configure task-id {}". */
    RECONFIGURE
}
