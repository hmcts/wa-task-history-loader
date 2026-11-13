package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Puts everything known about a task into time order.
 */
final class Timeline {

    private static final Comparator<Step> IN_TIME_ORDER =
        Comparator.comparing(Step::time).thenComparingInt(Step::rank);

    private final TaskEvidence evidence;
    private final Scope scope;
    private final PlanSettings settings;
    private final Calibration calibration;

    Timeline(TaskEvidence evidence, Scope scope, PlanSettings settings, Calibration calibration) {
        this.evidence = evidence;
        this.scope = scope;
        this.settings = settings;
        this.calibration = calibration;
    }

    List<Step> steps() {
        TaskSnapshot snapshot = evidence.snapshot();
        List<Step> steps = new ArrayList<>();

        for (HistoryRow row : evidence.existingRows()) {
            if (!row.updated().isBefore(scope.fillStart())) {
                steps.add(new Step.Existing(row));
            }
        }
        if (scope.includeSnapshot()) {
            steps.add(new Step.Snapshot(snapshot));
        }

        List<LocalDateTime> exactReconfigurations = new ArrayList<>();
        if (settings.includeReconfiguration() && snapshot.lastReconfigurationTime() != null) {
            // Known exactly whether or not it falls in the missing period, so its log lines are never
            // turned into a second row.
            exactReconfigurations.add(snapshot.lastReconfigurationTime());
            if (!snapshotIsItsLastReconfiguration(snapshot) && scope.covers(snapshot.lastReconfigurationTime())) {
                steps.add(new Step.LastReconfiguration(snapshot.lastReconfigurationTime()));
            }
        }

        steps.addAll(observed(exactReconfigurations));

        if (scope.absent() && !scope.snapshotIsCreation()) {
            steps.add(creation(snapshot, steps));
        }
        steps.sort(IN_TIME_ORDER);
        return steps;
    }

    /**
     * Whether the primary's current row was written by the reconfiguration its last_reconfiguration_time
     * records. Task Management takes the two timestamps a moment apart.
     */
    private boolean snapshotIsItsLastReconfiguration(TaskSnapshot snapshot) {
        return scope.includeSnapshot()
            && ActionRules.CONFIGURE.equals(snapshot.lastUpdatedAction())
            && within(snapshot.lastReconfigurationTime(), snapshot.lastUpdated(), settings.matchTolerance());
    }

    private List<Step.Observed> observed(List<LocalDateTime> exactReconfigurations) {
        List<Step.Observed> observed = new ArrayList<>();
        LocalDateTime lastReconfigureLine = null;

        List<TelemetryEvent> oldestFirst = evidence.events().stream()
            .sorted(Comparator.comparing(TelemetryEvent::eventTime))
            .toList();
        for (TelemetryEvent event : oldestFirst) {
            if (!isWanted(event.kind())) {
                continue;
            }
            Step.Observed step = observedStep(event);
            if (!scope.covers(step.time())) {
                continue;
            }
            if (event.kind() == TelemetryKind.RECONFIGURE) {
                // Task Management logs the line twice per reconfiguration, and the primary may hold the
                // exact time of the same one.
                boolean repeat = lastReconfigureLine != null
                    && within(lastReconfigureLine, step.time(), settings.reconfigureWindow());
                boolean knownExactly = exactReconfigurations.stream()
                    .anyMatch(exact -> within(exact, step.time(), settings.reconfigureWindow()));
                if (repeat || knownExactly) {
                    continue;
                }
                lastReconfigureLine = step.time();
            }
            observed.add(step);
        }
        return observed;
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

    private Step.Observed observedStep(TelemetryEvent event) {
        long durationNanos = event.durationMs() == null ? 0 : Math.round(event.durationMs() * 1_000_000);
        LocalDateTime from = event.eventTime();
        // A reconfiguration is logged when it starts and writes its row when it ends.
        LocalDateTime to = event.kind() == TelemetryKind.RECONFIGURE
            ? from.plus(settings.reconfigureWindow())
            : from.plusNanos(durationNanos);
        LocalDateTime time = from.plusNanos(Math.round(durationNanos * settings.requestTimeFraction()))
            .truncatedTo(ChronoUnit.MICROS);
        return new Step.Observed(event, time, from, to);
    }

    private Step.Creation creation(TaskSnapshot snapshot, List<Step> others) {
        Optional<Step.Observed> initiation = evidence.events().stream()
            .filter(event -> event.kind() == TelemetryKind.INITIATION)
            .min(Comparator.comparing(TelemetryEvent::eventTime))
            .map(this::observedStep);

        LocalDateTime time = initiation.map(Step.Observed::time)
            .orElseGet(() -> snapshot.created().plus(calibration.creationLag()));

        // Whatever the estimate, the first row comes before everything else that happened to the task.
        Optional<LocalDateTime> firstOther = others.stream().map(Step::time).min(Comparator.naturalOrder());
        if (firstOther.isPresent() && !time.isBefore(firstOther.get())) {
            time = firstOther.get().minus(1, ChronoUnit.MILLIS);
        }
        return new Step.Creation(time, initiation.isPresent());
    }

    static boolean within(LocalDateTime left, LocalDateTime right, Duration tolerance) {
        return Duration.between(left, right).abs().compareTo(tolerance) <= 0;
    }
}
