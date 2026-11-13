package uk.gov.hmcts.reform.wataskhistoryloader.apply;

/**
 * The report records the replica keeps for one task, as JSON the replica wrote and can read back.
 *
 * @param reportableTask  the task's reportable_task row, or null when it has none
 * @param taskAssignments the task's task_assignments rows, as an array
 */
record ReportRecords(String reportableTask, String taskAssignments) {

    static final ReportRecords NONE = new ReportRecords(null, "[]");

    boolean hasReportableTask() {
        return reportableTask != null;
    }
}
