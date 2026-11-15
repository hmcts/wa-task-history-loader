package uk.gov.hmcts.reform.wataskhistoryloader.plan;

/**
 * What a plan is made for, which decides what the planner may see of the replica.
 */
public enum PlanMode {
    /**
     * The real gap: the replica's own rows say what it already has.
     */
    RESTORE,
    /**
     * An intact period whose real rows are hidden from the planner, so the rebuild can be compared with them.
     */
    BACKTEST
}
