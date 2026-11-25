package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Puts everything known about a task into time order.
 *
 * <p>The timestamp of an App Insights record is taken as the time of the change it reports. Task Management
 * stamps the history row a moment after it, so a row that is already known stands for the latest record
 * before it that can have written it, and that record is left out.
 */
final class Timeline {

    private static final Comparator<Step> IN_TIME_ORDER =
        Comparator.comparing(Step::time).thenComparingInt(Step::rank);

    private final TaskEvidence evidence;
    private final TaskSnapshot snapshot;
    private final Scope scope;
    private final PlanSettings settings;

    Timeline(TaskEvidence evidence, Scope scope, PlanSettings settings) {
        this.evidence = evidence;
        this.snapshot = evidence.snapshot();
        this.scope = scope;
        this.settings = settings;
    }

    /** A history row that needs no rebuilding: one the replica has, or the primary's current row. */
    private record KnownRow(String action, LocalDateTime time) {
    }

    List<Step> steps() {
        List<Step> steps = new ArrayList<>();
        List<KnownRow> knownRows = new ArrayList<>();

        // The task's last real row before the gap comes first, so the walk starts from the state it left.
        for (HistoryRow row : evidence.existingRows()) {
            knownRows.add(new KnownRow(row.action(), row.updated()));
            steps.add(new Step.Existing(row));
        }
        if (scope.includeSnapshot()) {
            knownRows.add(new KnownRow(snapshot.lastUpdatedAction(), snapshot.lastUpdated()));
            steps.add(new Step.Snapshot(snapshot));
        }
        if (lastReconfigurationIsMissing(knownRows)) {
            steps.add(new Step.LastReconfiguration(snapshot.lastReconfigurationTime()));
        }
        for (TelemetryEvent event : missingChanges(knownRows)) {
            steps.add(new Step.Observed(event));
        }
        if (scope.absent() && !scope.snapshotIsCreation()) {
            steps.add(creation());
        }
        steps.sort(IN_TIME_ORDER);
        return steps;
    }

    /**
     * Whether the task's latest reconfiguration, whose time the primary records exactly, fell in the missing
     * period and left no row that is already known. Task Management takes that time and the row's own a
     * moment apart, the row's first.
     */
    private boolean lastReconfigurationIsMissing(List<KnownRow> knownRows) {
        LocalDateTime reconfigured = snapshot.lastReconfigurationTime();
        return settings.includeReconfiguration()
            && reconfigured != null
            && scope.covers(reconfigured)
            && knownRows.stream().noneMatch(
                row -> ActionRules.actionsWrittenBy(TelemetryKind.RECONFIGURE).contains(row.action())
                    && isNear(reconfigured, row.time()));
    }

    /**
     * The App Insights records of the changes whose rows are missing, oldest first.
     */
    private List<TelemetryEvent> missingChanges(List<KnownRow> knownRows) {
        List<TelemetryEvent> records = new ArrayList<>();
        LocalDateTime lastReconfigureLine = null;

        List<TelemetryEvent> oldestFirst = evidence.events().stream()
            .filter(event -> isWanted(event.kind()))
            .sorted(Comparator.comparing(TelemetryEvent::eventTime))
            .toList();
        for (TelemetryEvent event : oldestFirst) {
            if (event.kind() == TelemetryKind.RECONFIGURE) {
                // Task Management logs the line twice per reconfiguration, and the primary may hold the
                // exact time of the same one.
                boolean repeat = lastReconfigureLine != null && isNear(lastReconfigureLine, event.eventTime());
                boolean knownExactly = snapshot.lastReconfigurationTime() != null
                    && isNear(event.eventTime(), snapshot.lastReconfigurationTime());
                if (repeat || knownExactly) {
                    continue;
                }
                lastReconfigureLine = event.eventTime();
            }
            records.add(event);
        }

        for (KnownRow row : knownRows) {
            // Each known row accounts for one record, so two changes of a kind are still told apart.
            records.stream()
                .filter(event -> ActionRules.actionsWrittenBy(event.kind()).contains(row.action())
                    && follows(event.eventTime(), row.time()))
                .max(Comparator.comparing(TelemetryEvent::eventTime))
                .ifPresent(records::remove);
        }
        records.removeIf(event -> !scope.covers(event.eventTime()));
        return records;
    }

    private boolean isWanted(TelemetryKind kind) {
        return switch (kind) {
            // Only ever used to time the first row; see creation().
            case INITIATION -> false;
            case WARNING -> settings.includeWarnings();
            case MARK_RECONFIGURE, RECONFIGURE -> settings.includeReconfiguration();
            default -> true;
        };
    }

    /**
     * The first row is timed by the initiation request, or by the task's created time when App Insights
     * kept no record of that request.
     */
    private Step.Creation creation() {
        return evidence.events().stream()
            .filter(event -> event.kind() == TelemetryKind.INITIATION)
            .map(TelemetryEvent::eventTime)
            .min(Comparator.naturalOrder())
            .map(initiated -> new Step.Creation(initiated, true))
            .orElseGet(() -> new Step.Creation(snapshot.created(), false));
    }

    /**
     * Whether a row stamped at {@code rowTime} can be the one a record made at {@code recordTime} reports:
     * Task Management writes the row after the request arrives or the line is logged, never before.
     */
    private boolean follows(LocalDateTime recordTime, LocalDateTime rowTime) {
        return !rowTime.isBefore(recordTime) && !rowTime.isAfter(recordTime.plus(settings.matchTolerance()));
    }

    /** Whether two times belong to one reconfiguration: its log lines, its exact time and its row. */
    private boolean isNear(LocalDateTime one, LocalDateTime other) {
        return Duration.between(one, other).abs().compareTo(settings.matchTolerance()) <= 0;
    }
}
