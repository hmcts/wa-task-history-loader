package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import java.util.List;

/**
 * A task APPLY changed, as the audit recorded it and ROLLBACK undoes it.
 *
 * @param seeded       the replica did not have the task and APPLY created it
 * @param insertedRows update_id of the history rows APPLY inserted
 * @param before       the task's report records as they were before APPLY first touched it
 */
record AppliedTask(String taskId, boolean seeded, List<Long> insertedRows, ReportRecords before) {
}
