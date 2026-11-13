package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.LocalDateTime;

/**
 * A history row to insert. The fields listed here are the ones an event changes; every other column is
 * copied from the template row.
 *
 * @param baseUpdateId  the real history row used as template when {@code template} is BASE
 * @param snapshotNotes take notes and has_warnings from the primary row even when the template is BASE
 * @param snapshotRow   this row is the primary's current row itself
 * @param rule          short name of the rule that produced the row, for the report
 */
public record PlannedRow(String taskId,
                         LocalDateTime updated,
                         String action,
                         String updatedBy,
                         String state,
                         String assignee,
                         String terminationReason,
                         String terminationProcess,
                         LocalDateTime lastReconfigurationTime,
                         LocalDateTime reconfigureRequestTime,
                         Template template,
                         Long baseUpdateId,
                         boolean snapshotNotes,
                         boolean snapshotRow,
                         RowSource source,
                         Confidence confidence,
                         String rule) {

    /** Where the columns an event does not change are copied from. */
    public enum Template {
        /** The task's last real history row before the gap. */
        BASE,
        /** The task's current primary row. */
        SNAPSHOT
    }

    /** The evidence a row rests on. */
    public enum RowSource {
        PRIMARY, APP_INSIGHTS, RULE
    }

    /** How close to the lost row the rebuilt row is expected to be. */
    public enum Confidence {
        /** Taken from the primary: time, user and state are the real ones. */
        EXACT,
        /** Recorded by App Insights: the time is within the length of the request. */
        OBSERVED,
        /** Worked out by a rule from surrounding rows: the event is certain, its time or user is an estimate. */
        INFERRED
    }
}
