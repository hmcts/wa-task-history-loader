package uk.gov.hmcts.reform.wataskhistoryloader.apply;

/**
 * How APPLY left one task.
 */
enum ApplyOutcome {
    /** The missing history rows were inserted and the report records rebuilt from them. */
    INSERTED,
    /** The replica never had the task: its row was created from the primary's. */
    SEEDED,
    /** The replica's row of the task was behind: it was brought up to date from the primary's. */
    SYNCED,
    /** The task arrived on, or left, the replica after it was planned. Untouched; it needs planning again. */
    SKIPPED_REPLICA_CHANGED,
    /** The primary changed the task after the snapshot. Untouched; the next snapshot picks it up. */
    DEFERRED_CHANGED_SINCE_SNAPSHOT,
    /** Applying it failed. Untouched; the reason is in the apply_failure table. */
    FAILED
}
