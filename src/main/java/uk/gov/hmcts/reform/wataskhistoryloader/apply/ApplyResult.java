package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import java.util.List;

/**
 * What APPLY did to one task on the replica, as the audit records it.
 *
 * @param insertedRows update_id of every history row that was inserted
 * @param triggerRows  update_id of every history row the replica's triggers wrote when the tasks row was copied
 * @param before       the task's report records as they were before anything was changed
 */
record ApplyResult(ApplyOutcome outcome, List<Long> insertedRows, List<Long> triggerRows, ReportRecords before) {

    static ApplyResult skipped() {
        return new ApplyResult(ApplyOutcome.SKIPPED_REPLICA_CHANGED, List.of(), List.of(), ReportRecords.NONE);
    }
}
