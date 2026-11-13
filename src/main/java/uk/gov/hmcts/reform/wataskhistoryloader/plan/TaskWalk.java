package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanIssue;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow.Confidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow.RowSource;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow.Template;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_ASSIGNED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_CANCELLED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_COMPLETED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_UNASSIGNED;

/**
 * Walks one task's steps in time order, keeping track of the task's state the way Task Management would
 * have, and writes down each history row that is missing from the replica.
 *
 * <p>Evidence that does not fit (a request with no user, an event on a closed task) is recorded as an issue
 * and left out. Nothing is guessed to make it fit.
 */
final class TaskWalk {

    private static final String COMPLETION_PROCESS = "_COMPLETION";
    private static final String CANCELLATION_PROCESS = "_CANCELLATION";

    private final TaskEvidence evidence;
    private final TaskSnapshot snapshot;
    private final Scope scope;
    private final List<Step> steps;
    private final PlanSettings settings;
    private final Calibration calibration;

    private final List<PlannedRow> rows = new ArrayList<>();
    private final List<PlanIssue> issues = new ArrayList<>();
    private final List<HistoryRow> unmatchedExisting;
    private boolean snapshotMatched;
    private boolean snapshotWritten;
    private String unresolved;

    // The task as it stood after the step last walked. A null state means the task does not exist yet.
    private String state;
    private String assignee;
    private String terminationReason;
    private String terminationProcess;
    private LocalDateTime lastReconfigurationTime;
    private LocalDateTime reconfigureRequestTime;
    private boolean reconfigured;
    private boolean warned;
    private LocalDateTime previousTime;
    // The latest real row walked so far: the best source for the columns an event does not change.
    private HistoryRow latestRealRow;

    TaskWalk(TaskEvidence evidence, Scope scope, List<Step> steps, PlanSettings settings, Calibration calibration) {
        this.evidence = evidence;
        this.snapshot = evidence.snapshot();
        this.scope = scope;
        this.steps = steps;
        this.settings = settings;
        this.calibration = calibration;
        this.unmatchedExisting = new ArrayList<>(evidence.existingRows());
        if (scope.base() != null) {
            follow(scope.base());
            previousTime = scope.base().updated();
        }
    }

    TaskPlan run() {
        for (int index = 0; index < steps.size() && unresolved == null; index++) {
            Step step = steps.get(index);
            switch (step) {
                case Step.Existing existing -> {
                    HistoryRow row = existing.row();
                    completeBeforeTermination(row.updated(), row.state(), row.terminationReason(),
                                              row.assignee(), row.terminationProcess());
                    follow(row);
                }
                case Step.Creation creation -> create(index, creation);
                case Step.Observed observed -> observe(index, observed);
                case Step.LastReconfiguration last -> reconfigure(
                    last.time(), last.time(), last.time(),
                    RowSource.PRIMARY, Confidence.EXACT, "primary-last-reconfiguration-time");
                case Step.Snapshot ignored -> writeSnapshot();
            }
            previousTime = step.time();
        }

        if (unresolved != null) {
            issues.add(new PlanIssue(snapshot.taskId(), unresolved, null, null));
            return new TaskPlan(snapshot.taskId(), evidence.onReplica(), TaskPlan.Status.UNRESOLVED, false,
                                List.of(), issues, unresolved);
        }
        boolean nothingToDo = rows.isEmpty() && !scope.syncTaskRow();
        return new TaskPlan(snapshot.taskId(), evidence.onReplica(),
                            nothingToDo ? TaskPlan.Status.NOTHING_TO_DO : TaskPlan.Status.PLANNED,
                            scope.syncTaskRow(), rows, issues, null);
    }

    private void create(int index, Step.Creation creation) {
        String action = snapshot.autoAssigned() ? ActionRules.AUTO_ASSIGN : ActionRules.CONFIGURE;
        Optional<String> user = calibration.systemUser(action).or(() -> calibration.systemUser(ActionRules.CONFIGURE));
        if (user.isEmpty()) {
            unresolved = "system-user-unknown";
            return;
        }
        if (snapshot.autoAssigned()) {
            Optional<String> firstAssignee = assigneeBeforeNextChange(index);
            if (firstAssignee.isEmpty()) {
                // Who the task was first given to is recorded nowhere we can read.
                unresolved = "auto-assignee-unknown";
                return;
            }
            state = STATE_ASSIGNED;
            assignee = firstAssignee.get();
        } else {
            state = STATE_UNASSIGNED;
            assignee = null;
        }
        RowSource source = creation.observed() ? RowSource.APP_INSIGHTS : RowSource.RULE;
        Confidence confidence = creation.observed() ? Confidence.OBSERVED : Confidence.INFERRED;
        String rule = creation.observed() ? "initiation-request" : "created-plus-typical-delay";
        LocalDateTime time = creation.time();
        add(time, time, time, action, user.get(), source, confidence, rule);
        if (settings.duplicateCreationRow()) {
            // Task Management updates a new task once more without changing its action, so a first row
            // normally appears twice. Reports count rows, so the pair is kept.
            add(time, time, time, action, user.get(), source, confidence, rule);
        }
    }

    private void observe(int index, Step.Observed observed) {
        TelemetryEvent event = observed.event();
        if (isAlreadyAccountedFor(observed)) {
            // The row this request wrote is on the replica, or is the primary's current row. That row
            // sets the task's state when the walk reaches it; the request adds nothing.
            return;
        }
        if (state == null) {
            issue("event-before-creation", event.kind(), observed.time());
            return;
        }
        if (snapshotWritten) {
            // The primary's row is the task's last change, so a request placed after it wrote no row.
            issue("event-after-last-update", event.kind(), observed.time());
            return;
        }
        if (ActionRules.isClosed(state)) {
            // Task Management accepts such a request but changes nothing.
            issue("event-after-task-closed", event.kind(), observed.time());
            return;
        }
        switch (event.kind()) {
            case CLAIM -> claim(index, observed);
            case UNCLAIM -> unclaim(observed);
            case ASSIGN -> assign(observed);
            case COMPLETE -> complete(index, observed);
            case CANCEL -> cancel(index, observed);
            case WARNING -> warn(observed);
            case MARK_RECONFIGURE -> markForReconfigure(observed);
            case RECONFIGURE -> reconfigure(observed.time(), observed.from(), observed.to(),
                                            RowSource.APP_INSIGHTS, Confidence.OBSERVED, "reconfigure-log-line");
            case INITIATION -> throw new IllegalStateException("Initiation requests only time the first row");
        }
    }

    private void claim(int index, Step.Observed observed) {
        String actor = observed.event().actor();
        boolean userRecorded = actor != null;
        if (!userRecorded) {
            actor = settledAssigneeAfter(index).orElse(null);
        }
        if (actor == null) {
            issue("claim-without-user", TelemetryKind.CLAIM, observed.time());
            return;
        }
        state = STATE_ASSIGNED;
        assignee = actor;
        add(observed, ActionRules.CLAIM, actor,
            userRecorded ? Confidence.OBSERVED : Confidence.INFERRED,
            userRecorded ? "claim-request" : "claim-user-from-next-row");
    }

    private void unclaim(Step.Observed observed) {
        String actor = observed.event().actor();
        boolean userRecorded = actor != null;
        if (!userRecorded) {
            actor = assignee;
        }
        if (actor == null) {
            issue("unclaim-without-user", TelemetryKind.UNCLAIM, observed.time());
            return;
        }
        state = STATE_UNASSIGNED;
        assignee = null;
        add(observed, ActionRules.UNCLAIM, actor,
            userRecorded ? Confidence.OBSERVED : Confidence.INFERRED,
            userRecorded ? "unclaim-request" : "unclaim-user-assumed-assignee");
    }

    private void assign(Step.Observed observed) {
        TelemetryEvent event = observed.event();
        if (event.actor() == null) {
            // The log line that names the assigner also names the new assignee; without it neither is known.
            issue("assign-without-user", TelemetryKind.ASSIGN, observed.time());
            return;
        }
        String oldAssignee = STATE_ASSIGNED.equals(state) ? assignee : null;
        Optional<String> action = ActionRules.forAssign(event.actor(), event.assignee(), oldAssignee);
        if (action.isEmpty()) {
            issue("assign-without-effect", TelemetryKind.ASSIGN, observed.time());
            return;
        }
        state = event.assignee() == null ? STATE_UNASSIGNED : STATE_ASSIGNED;
        assignee = event.assignee();
        add(observed, action.get(), event.actor(), Confidence.OBSERVED, "assign-request");
    }

    private void complete(int index, Step.Observed observed) {
        // Completing does not change the assignee, so a later real row tells us who it was even when the
        // claim itself left no record.
        String assigneeAtCompletion = settledAssigneeAfter(index).orElse(assignee);
        String actor = observed.event().actor();
        boolean userRecorded = actor != null;
        if (!userRecorded) {
            actor = assigneeAtCompletion;
        }
        if (actor == null) {
            issue("complete-without-user", TelemetryKind.COMPLETE, observed.time());
            return;
        }
        state = STATE_COMPLETED;
        assignee = assigneeAtCompletion;
        terminationProcess = processAfter(index, COMPLETION_PROCESS).orElse(terminationProcess);
        add(observed, ActionRules.COMPLETE, actor,
            userRecorded ? Confidence.OBSERVED : Confidence.INFERRED,
            userRecorded ? "complete-request" : "complete-user-assumed-assignee");
    }

    private void cancel(int index, Step.Observed observed) {
        String actor = observed.event().actor();
        if (actor == null) {
            // The following Terminate row still reports the task as cancelled.
            issue("cancel-without-user", TelemetryKind.CANCEL, observed.time());
            return;
        }
        state = STATE_CANCELLED;
        terminationProcess = processAfter(index, CANCELLATION_PROCESS).orElse(terminationProcess);
        add(observed, ActionRules.CANCEL, actor, Confidence.OBSERVED, "cancel-request");
    }

    private void warn(Step.Observed observed) {
        Optional<String> user = calibration.systemUser(ActionRules.ADD_WARNING);
        if (user.isEmpty()) {
            issue("system-user-unknown", TelemetryKind.WARNING, observed.time());
            return;
        }
        warned = true;
        add(observed, ActionRules.ADD_WARNING, user.get(), Confidence.OBSERVED, "notes-request");
    }

    private void markForReconfigure(Step.Observed observed) {
        Optional<String> user = calibration.systemUser(ActionRules.MARK_FOR_RECONFIGURE);
        if (user.isEmpty()) {
            issue("system-user-unknown", TelemetryKind.MARK_RECONFIGURE, observed.time());
            return;
        }
        reconfigureRequestTime = observed.time();
        add(observed, ActionRules.MARK_FOR_RECONFIGURE, user.get(), Confidence.OBSERVED, "mark-log-line");
    }

    private void reconfigure(LocalDateTime time, LocalDateTime from, LocalDateTime to,
                             RowSource source, Confidence confidence, String rule) {
        Optional<String> user = calibration.systemUser(ActionRules.CONFIGURE);
        if (state == null || ActionRules.isClosed(state) || user.isEmpty()) {
            issue(user.isEmpty() ? "system-user-unknown" : "reconfiguration-without-open-task",
                  TelemetryKind.RECONFIGURE, time);
            return;
        }
        reconfigured = true;
        lastReconfigurationTime = time;
        reconfigureRequestTime = null;
        add(time, from, to, ActionRules.CONFIGURE, user.get(), source, confidence, rule);
    }

    private void writeSnapshot() {
        completeBeforeTermination(snapshot.lastUpdated(), snapshot.state(), snapshot.terminationReason(),
                                  snapshot.assignee(), snapshot.terminationProcess());
        state = snapshot.state();
        assignee = snapshot.assignee();
        terminationReason = snapshot.terminationReason();
        terminationProcess = snapshot.terminationProcess();
        lastReconfigurationTime = snapshot.lastReconfigurationTime();
        reconfigureRequestTime = snapshot.reconfigureRequestTime();

        if (scope.snapshotIsCreation() && settings.duplicateCreationRow()) {
            rows.add(snapshotRow(false, "creation-row-pair"));
        }
        rows.add(snapshotRow(true, "primary-current-row"));
        snapshotWritten = true;
    }

    private PlannedRow snapshotRow(boolean isSnapshotRow, String rule) {
        return new PlannedRow(snapshot.taskId(), snapshot.lastUpdated(), snapshot.lastUpdatedAction(),
                              snapshot.lastUpdatedUser(), state, assignee, terminationReason, terminationProcess,
                              lastReconfigurationTime, reconfigureRequestTime, Template.SNAPSHOT, null, true,
                              isSnapshotRow, RowSource.PRIMARY, Confidence.EXACT, rule);
    }

    /**
     * A task terminated as completed always has a Complete row first. When no record of that completion
     * survives, the row is placed the typical delay before the termination, with the assignee as completer.
     */
    private void completeBeforeTermination(LocalDateTime terminated, String terminatedState, String reason,
                                           String terminatedAssignee, String process) {
        if (!ActionRules.isCompletedTermination(terminatedState, reason) || state == null
            || ActionRules.isClosed(state)) {
            return;
        }
        LocalDateTime time = terminated.minus(calibration.completionLag());
        if (previousTime != null && !time.isAfter(previousTime)) {
            time = previousTime.plus(Duration.between(previousTime, terminated).dividedBy(2))
                .truncatedTo(ChronoUnit.MICROS);
        }
        if (previousTime != null && !time.isAfter(previousTime) || !time.isBefore(terminated)) {
            // The report functions order rows by time alone, so a Complete row sharing its time with a
            // neighbour could be read after the Terminate row.
            issue("no-room-for-complete-row", TelemetryKind.COMPLETE, time);
            return;
        }
        if (!scope.covers(time)) {
            // Outside the missing period the row would have been replicated normally.
            return;
        }
        if (terminatedAssignee == null) {
            issue("completer-unknown", TelemetryKind.COMPLETE, time);
            return;
        }
        state = STATE_COMPLETED;
        assignee = terminatedAssignee;
        if (process != null && process.endsWith(COMPLETION_PROCESS)) {
            terminationProcess = process;
        }
        add(time, time, time, ActionRules.COMPLETE, terminatedAssignee, RowSource.RULE, Confidence.INFERRED,
            "complete-before-terminate");
    }

    /**
     * The assignee a later exact row shows, provided nothing between here and that row can have changed it.
     */
    private Optional<String> settledAssigneeAfter(int index) {
        for (Step later : steps.subList(index + 1, steps.size())) {
            switch (later) {
                case Step.Observed observed when changesAssignee(observed.event().kind()) -> {
                    return Optional.empty();
                }
                case Step.Existing existing -> {
                    return unchangedAssignee(existing.row().action(), existing.row().assignee());
                }
                case Step.Snapshot ignored -> {
                    return unchangedAssignee(snapshot.lastUpdatedAction(), snapshot.assignee());
                }
                default -> {
                    // Steps that leave the assignee alone are looked past.
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The assignee an auto-assigned task started with: whoever still holds it at the next exact row, or
     * whoever gave it up first.
     */
    private Optional<String> assigneeBeforeNextChange(int index) {
        for (Step later : steps.subList(index + 1, steps.size())) {
            if (later instanceof Step.Observed observed && changesAssignee(observed.event().kind())) {
                // An unclaim is made by the assignee; a claim or assign does not say who held the task before.
                return observed.event().kind() == TelemetryKind.UNCLAIM
                    ? Optional.ofNullable(observed.event().actor())
                    : Optional.empty();
            }
            if (later instanceof Step.Existing || later instanceof Step.Snapshot) {
                break;
            }
        }
        return settledAssigneeAfter(index);
    }

    private static Optional<String> unchangedAssignee(String action, String assigneeOnRow) {
        return ActionRules.changesAssignee(action) ? Optional.empty() : Optional.ofNullable(assigneeOnRow);
    }

    private static boolean changesAssignee(TelemetryKind kind) {
        return kind == TelemetryKind.CLAIM || kind == TelemetryKind.UNCLAIM || kind == TelemetryKind.ASSIGN;
    }

    /**
     * The termination process the next exact row carries, when it is of the wanted kind.
     */
    private Optional<String> processAfter(int index, String suffix) {
        for (Step later : steps.subList(index + 1, steps.size())) {
            if (later instanceof Step.Existing existing) {
                return Optional.ofNullable(existing.row().terminationProcess()).filter(it -> it.endsWith(suffix));
            }
            if (later instanceof Step.Snapshot) {
                return Optional.ofNullable(snapshot.terminationProcess()).filter(it -> it.endsWith(suffix));
            }
        }
        return Optional.empty();
    }

    private void follow(HistoryRow row) {
        latestRealRow = row;
        state = row.state();
        assignee = row.assignee();
        terminationReason = row.terminationReason();
        terminationProcess = row.terminationProcess();
        lastReconfigurationTime = row.lastReconfigurationTime();
        reconfigureRequestTime = row.reconfigureRequestTime();
    }

    private void add(Step.Observed observed, String action, String user, Confidence confidence, String rule) {
        add(observed.time(), observed.from(), observed.to(), action, user, RowSource.APP_INSIGHTS, confidence, rule);
    }

    /**
     * Records a missing row, unless the replica already has it. The row was written somewhere between
     * {@code from} and {@code to}; a real row with the same action in that span is the same row.
     */
    private void add(LocalDateTime time, LocalDateTime from, LocalDateTime to, String action, String user,
                     RowSource source, Confidence confidence, String rule) {
        if (isAlreadyOnReplica(action, from, to) || isTheSnapshotRow(action, from, to)) {
            return;
        }
        boolean fromBase = latestRealRow != null && !reconfigured;
        rows.add(new PlannedRow(snapshot.taskId(), time, action, user, state, assignee, terminationReason,
                                terminationProcess, lastReconfigurationTime, reconfigureRequestTime,
                                fromBase ? Template.BASE : Template.SNAPSHOT,
                                fromBase ? latestRealRow.updateId() : null,
                                warned, false, source, confidence, rule));
    }

    private boolean isAlreadyAccountedFor(Step.Observed observed) {
        return ActionRules.actionsWrittenBy(observed.event().kind()).stream().anyMatch(
            action -> isAlreadyOnReplica(action, observed.from(), observed.to())
                || isTheSnapshotRow(action, observed.from(), observed.to()));
    }

    private boolean isAlreadyOnReplica(String action, LocalDateTime from, LocalDateTime to) {
        // Each real row accounts for one rebuilt row, so a genuine pair is still written as a pair.
        return unmatchedExisting.stream()
            .filter(row -> action.equals(row.action()) && isInSpan(row.updated(), from, to))
            .findFirst()
            .map(unmatchedExisting::remove)
            .orElse(false);
    }

    private boolean isTheSnapshotRow(String action, LocalDateTime from, LocalDateTime to) {
        if (!scope.includeSnapshot() || snapshotMatched
            || !action.equals(snapshot.lastUpdatedAction()) || !isInSpan(snapshot.lastUpdated(), from, to)) {
            return false;
        }
        snapshotMatched = true;
        return true;
    }

    private boolean isInSpan(LocalDateTime rowTime, LocalDateTime from, LocalDateTime to) {
        return !rowTime.isBefore(from.minus(settings.matchTolerance()))
            && !rowTime.isAfter(to.plus(settings.matchTolerance()));
    }

    private void issue(String issue, TelemetryKind kind, LocalDateTime time) {
        issues.add(new PlanIssue(snapshot.taskId(), issue, kind.name(), time));
    }
}
