package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * What has to be rebuilt for one task: the period to fill, and what to do with the primary's current row.
 *
 * @param absent             the replica has never seen the task, so its whole history is missing and every
 *                           later update has been skipped as well
 * @param fillStart          start of the period whose history is missing
 * @param fillEnd            end of that period: the end of the gap, or the moment the primary was read for a
 *                           task the replica has never seen
 * @param base               the task's last real history row before the period, if any
 * @param includeSnapshot    the primary's current row is a history row the replica lacks
 * @param snapshotIsCreation the primary's current row is still the task's first row
 * @param syncTaskRow        the replica's tasks row must be created or brought up to date from the primary
 * @param refusal            set when the task cannot be planned in this run
 * @param refusalReason      why
 */
record Scope(boolean absent,
             LocalDateTime fillStart,
             LocalDateTime fillEnd,
             HistoryRow base,
             boolean includeSnapshot,
             boolean snapshotIsCreation,
             boolean syncTaskRow,
             TaskPlan.Status refusal,
             String refusalReason) {

    static final String HISTORY_WITHOUT_TASK_ROW = "history-without-task-row";
    static final String CREATED_AFTER_GAP = "missing-on-replica-but-created-after-gap";

    static Scope of(TaskEvidence evidence, PlanSettings settings) {
        TaskSnapshot snapshot = evidence.snapshot();
        List<HistoryRow> existing = evidence.existingRows();
        boolean absent = !evidence.onReplica();

        if (absent && !existing.isEmpty()) {
            // History can only be written by the tasks row; having one without the other needs a person to look.
            return refused(TaskPlan.Status.UNRESOLVED, HISTORY_WITHOUT_TASK_ROW);
        }
        if (absent && !snapshot.created().isBefore(settings.gapEnd())) {
            // A task created after replication resumed should have arrived by itself; this is not the gap.
            return refused(TaskPlan.Status.UNRESOLVED, CREATED_AFTER_GAP);
        }

        LocalDateTime fillStart = settings.gapStart();
        LocalDateTime fillEnd = absent ? settings.asOf() : settings.gapEnd();
        HistoryRow base = existing.stream()
            .filter(row -> row.updated().isBefore(fillStart))
            .reduce((earlier, later) -> later)
            .orElse(null);

        boolean alreadyOnReplica = existing.stream().anyMatch(
            row -> row.updated().equals(snapshot.lastUpdated())
                && Objects.equals(row.action(), snapshot.lastUpdatedAction()));
        boolean changedInGap = !snapshot.lastUpdated().isBefore(fillStart)
            && snapshot.lastUpdated().isBefore(settings.gapEnd());
        boolean replicaBehind = evidence.replicaRowUpdated() == null
            || evidence.replicaRowUpdated().isBefore(snapshot.lastUpdated());

        // A task the replica never had was created while replication was down, and the replica skips every
        // later update to a row it does not have, so it can never arrive by itself: its current row is missing
        // however recently it changed. A task the replica has lacks its current row only when that change was
        // made in the gap; changes after the gap are replicated as usual, and one that has not arrived yet is
        // merely late. APPLY copies nothing until replication has passed the snapshot, and checks again that
        // the primary has not changed a task it creates.
        boolean includeSnapshot = !alreadyOnReplica && (absent || changedInGap);
        boolean snapshotIsCreation = absent
            && ActionRules.startsHistory(snapshot.lastUpdatedAction())
            && snapshot.lastReconfigurationTime() == null;
        boolean syncTaskRow = includeSnapshot && (absent || replicaBehind);

        return new Scope(absent, fillStart, fillEnd, base, includeSnapshot, snapshotIsCreation, syncTaskRow,
                         null, null);
    }

    boolean isRefused() {
        return refusal != null;
    }

    boolean covers(LocalDateTime time) {
        return !time.isBefore(fillStart) && time.isBefore(fillEnd);
    }

    private static Scope refused(TaskPlan.Status status, String reason) {
        return new Scope(false, null, null, null, false, false, false, status, reason);
    }
}
