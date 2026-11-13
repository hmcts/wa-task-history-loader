package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fluent, typed builders for the planner's inputs and for the rows it is expected to produce.
 * Every time is a fixed constant; nothing reads the clock.
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.GodClass", "PMD.AvoidFieldNameMatchingMethodName"})
public final class PlanFixtures {

    public static final String TASK_ID = "11111111-2222-3333-4444-555555555555";

    public static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-03T14:08:00");
    public static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-10T09:00:00");
    public static final LocalDateTime AS_OF = LocalDateTime.parse("2026-11-12T10:00:00");

    public static final String SYSTEM_CONFIGURE = "system-configure";
    public static final String SYSTEM_AUTO_ASSIGN = "system-auto-assign";
    public static final String SYSTEM_WARNING = "system-warning";
    public static final String SYSTEM_MARK = "system-mark";

    private PlanFixtures() {
    }

    public static LocalDateTime ts(String isoDateTime) {
        return LocalDateTime.parse(isoDateTime);
    }

    public static SettingsBuilder settings() {
        return new SettingsBuilder();
    }

    public static CalibrationBuilder calibration() {
        return new CalibrationBuilder();
    }

    /** A task created on 5 November and last changed (a warning) on 8 November: all inside the gap. */
    public static SnapshotBuilder snapshot() {
        return new SnapshotBuilder();
    }

    public static HistoryRowBuilder historyRow() {
        return new HistoryRowBuilder();
    }

    public static EventBuilder event(TelemetryKind kind) {
        return new EventBuilder(kind);
    }

    /** Evidence for a task the replica has never seen. */
    public static EvidenceBuilder evidence(TaskSnapshot snapshot) {
        return new EvidenceBuilder(snapshot);
    }

    public static PlannedRowBuilder expectedRow() {
        return new PlannedRowBuilder();
    }

    /** The row the planner must write for the primary's current row: every column comes from the snapshot. */
    public static PlannedRow expectedSnapshotRow(TaskSnapshot snapshot) {
        return snapshotCopy(snapshot, true, "primary-current-row");
    }

    /** The extra copy of a first row that is still the primary's current row. */
    public static PlannedRow expectedCreationCopy(TaskSnapshot snapshot) {
        return snapshotCopy(snapshot, false, "creation-row-pair");
    }

    private static PlannedRow snapshotCopy(TaskSnapshot snapshot, boolean snapshotRow, String rule) {
        return expectedRow()
            .at(snapshot.lastUpdated())
            .action(snapshot.lastUpdatedAction())
            .by(snapshot.lastUpdatedUser())
            .state(snapshot.state())
            .assignee(snapshot.assignee())
            .terminationReason(snapshot.terminationReason())
            .terminationProcess(snapshot.terminationProcess())
            .reconfiguredAt(snapshot.lastReconfigurationTime())
            .reconfigureRequestedAt(snapshot.reconfigureRequestTime())
            .snapshotNotes(true)
            .snapshotRow(snapshotRow)
            .exact()
            .rule(rule)
            .build();
    }

    /** What the replica would hold if a planned row had been inserted. */
    public static HistoryRow asHistoryRow(PlannedRow row, long updateId) {
        return new HistoryRow(updateId, row.updated(), row.action(), row.updatedBy(), row.state(), row.assignee(),
                              row.terminationReason(), row.terminationProcess(), row.lastReconfigurationTime(),
                              row.reconfigureRequestTime());
    }

    /** Plan settings: a seven day gap, half-way request timing, two second row matching. */
    public static final class SettingsBuilder {
        private double requestTimeFraction = 0.5;
        private Duration matchTolerance = Duration.ofSeconds(2);
        private Duration reconfigureWindow = Duration.ofSeconds(5);
        private Duration settlePeriod = Duration.ofHours(1);
        private boolean duplicateCreationRow = true;
        private boolean includeWarnings = true;
        private boolean includeReconfiguration = true;

        public SettingsBuilder requestTimeFraction(double value) {
            this.requestTimeFraction = value;
            return this;
        }

        public SettingsBuilder matchTolerance(Duration value) {
            this.matchTolerance = value;
            return this;
        }

        public SettingsBuilder reconfigureWindow(Duration value) {
            this.reconfigureWindow = value;
            return this;
        }

        public SettingsBuilder settlePeriod(Duration value) {
            this.settlePeriod = value;
            return this;
        }

        public SettingsBuilder duplicateCreationRow(boolean value) {
            this.duplicateCreationRow = value;
            return this;
        }

        public SettingsBuilder includeWarnings(boolean value) {
            this.includeWarnings = value;
            return this;
        }

        public SettingsBuilder includeReconfiguration(boolean value) {
            this.includeReconfiguration = value;
            return this;
        }

        public PlanSettings build() {
            return new PlanSettings(GAP_START, GAP_END, AS_OF, requestTimeFraction, matchTolerance,
                                    reconfigureWindow, settlePeriod, duplicateCreationRow, includeWarnings,
                                    includeReconfiguration);
        }
    }

    /** Calibration with a system user for each action the planner may need to write. */
    public static final class CalibrationBuilder {
        private final Map<String, String> systemUsers = new HashMap<>(Map.of(
            ActionRules.CONFIGURE, SYSTEM_CONFIGURE,
            ActionRules.AUTO_ASSIGN, SYSTEM_AUTO_ASSIGN,
            ActionRules.ADD_WARNING, SYSTEM_WARNING,
            ActionRules.MARK_FOR_RECONFIGURE, SYSTEM_MARK));
        private Duration creationLag = Duration.ofSeconds(3);
        private Duration completionLag = Duration.ofSeconds(5);

        public CalibrationBuilder systemUser(String action, String user) {
            systemUsers.put(action, user);
            return this;
        }

        public CalibrationBuilder withoutSystemUser(String action) {
            systemUsers.remove(action);
            return this;
        }

        public CalibrationBuilder withoutSystemUsers() {
            systemUsers.clear();
            return this;
        }

        public CalibrationBuilder creationLag(Duration value) {
            this.creationLag = value;
            return this;
        }

        public CalibrationBuilder completionLag(Duration value) {
            this.completionLag = value;
            return this;
        }

        public Calibration build() {
            return new Calibration(Map.copyOf(systemUsers), creationLag, completionLag);
        }
    }

    /** The primary's current row. */
    public static final class SnapshotBuilder {
        private LocalDateTime created = ts("2026-11-05T09:00:00");
        private String state = ActionRules.STATE_UNASSIGNED;
        private String assignee;
        private boolean autoAssigned;
        private String terminationReason;
        private String terminationProcess;
        private LocalDateTime lastUpdated = ts("2026-11-08T12:00:00");
        private String lastUpdatedUser = SYSTEM_WARNING;
        private String lastUpdatedAction = ActionRules.ADD_WARNING;
        private LocalDateTime lastReconfigurationTime;
        private LocalDateTime reconfigureRequestTime;

        public SnapshotBuilder created(String value) {
            this.created = ts(value);
            return this;
        }

        public SnapshotBuilder created(LocalDateTime value) {
            this.created = value;
            return this;
        }

        public SnapshotBuilder state(String value) {
            this.state = value;
            return this;
        }

        public SnapshotBuilder assignee(String value) {
            this.assignee = value;
            return this;
        }

        public SnapshotBuilder autoAssigned(boolean value) {
            this.autoAssigned = value;
            return this;
        }

        public SnapshotBuilder terminated(String reason, String process) {
            this.state = ActionRules.STATE_TERMINATED;
            this.terminationReason = reason;
            this.terminationProcess = process;
            return this;
        }

        public SnapshotBuilder lastUpdated(String value) {
            this.lastUpdated = ts(value);
            return this;
        }

        public SnapshotBuilder lastUpdated(LocalDateTime value) {
            this.lastUpdated = value;
            return this;
        }

        public SnapshotBuilder lastUpdatedBy(String value) {
            this.lastUpdatedUser = value;
            return this;
        }

        public SnapshotBuilder lastUpdatedAction(String value) {
            this.lastUpdatedAction = value;
            return this;
        }

        public SnapshotBuilder reconfiguredAt(String value) {
            this.lastReconfigurationTime = ts(value);
            return this;
        }

        public SnapshotBuilder reconfigureRequestedAt(String value) {
            this.reconfigureRequestTime = ts(value);
            return this;
        }

        public TaskSnapshot build() {
            return new TaskSnapshot(TASK_ID, created, state, assignee, autoAssigned, terminationReason,
                                    terminationProcess, lastUpdated, lastUpdatedUser, lastUpdatedAction,
                                    lastReconfigurationTime, reconfigureRequestTime);
        }
    }

    /** A real task_history row. */
    public static final class HistoryRowBuilder {
        private long updateId = 1;
        private LocalDateTime updated = ts("2026-11-03T10:00:00");
        private String action = ActionRules.CONFIGURE;
        private String updatedBy = SYSTEM_CONFIGURE;
        private String state = ActionRules.STATE_UNASSIGNED;
        private String assignee;
        private String terminationReason;
        private String terminationProcess;
        private LocalDateTime lastReconfigurationTime;
        private LocalDateTime reconfigureRequestTime;

        public HistoryRowBuilder id(long value) {
            this.updateId = value;
            return this;
        }

        public HistoryRowBuilder updated(String value) {
            this.updated = ts(value);
            return this;
        }

        public HistoryRowBuilder updated(LocalDateTime value) {
            this.updated = value;
            return this;
        }

        public HistoryRowBuilder action(String value) {
            this.action = value;
            return this;
        }

        public HistoryRowBuilder by(String value) {
            this.updatedBy = value;
            return this;
        }

        public HistoryRowBuilder state(String value) {
            this.state = value;
            return this;
        }

        public HistoryRowBuilder assignee(String value) {
            this.assignee = value;
            return this;
        }

        public HistoryRowBuilder terminated(String reason, String process) {
            this.state = ActionRules.STATE_TERMINATED;
            this.terminationReason = reason;
            this.terminationProcess = process;
            return this;
        }

        public HistoryRowBuilder terminationProcess(String value) {
            this.terminationProcess = value;
            return this;
        }

        public HistoryRowBuilder reconfiguredAt(String value) {
            this.lastReconfigurationTime = ts(value);
            return this;
        }

        public HistoryRow build() {
            return new HistoryRow(updateId, updated, action, updatedBy, state, assignee, terminationReason,
                                  terminationProcess, lastReconfigurationTime, reconfigureRequestTime);
        }
    }

    /** An App Insights record. */
    public static final class EventBuilder {
        private final TelemetryKind kind;
        private LocalDateTime eventTime = ts("2026-11-05T10:00:00");
        private Double durationMs = 0.0;
        private String actor;
        private String assignee;

        private EventBuilder(TelemetryKind kind) {
            this.kind = kind;
        }

        public EventBuilder at(String value) {
            this.eventTime = ts(value);
            return this;
        }

        public EventBuilder at(LocalDateTime value) {
            this.eventTime = value;
            return this;
        }

        public EventBuilder lasting(double milliseconds) {
            this.durationMs = milliseconds;
            return this;
        }

        public EventBuilder withoutDuration() {
            this.durationMs = null;
            return this;
        }

        public EventBuilder by(String value) {
            this.actor = value;
            return this;
        }

        public EventBuilder assignedTo(String value) {
            this.assignee = value;
            return this;
        }

        public TelemetryEvent build() {
            return new TelemetryEvent(kind, kind.name() + "-" + eventTime, TASK_ID, eventTime, durationMs, actor,
                                      assignee, "operation", 1);
        }
    }

    /** Everything known about one task. Starts out as a task the replica has never seen. */
    public static final class EvidenceBuilder {
        private final TaskSnapshot snapshot;
        private boolean onReplica;
        private LocalDateTime replicaRowUpdated;
        private final List<HistoryRow> existingRows = new ArrayList<>();
        private final List<TelemetryEvent> events = new ArrayList<>();

        private EvidenceBuilder(TaskSnapshot snapshot) {
            this.snapshot = snapshot;
        }

        /** The task has a tasks row on the replica that is as new as the primary's. */
        public EvidenceBuilder onReplica() {
            this.onReplica = true;
            this.replicaRowUpdated = snapshot.lastUpdated();
            return this;
        }

        public EvidenceBuilder onReplica(LocalDateTime replicaRowUpdated) {
            this.onReplica = true;
            this.replicaRowUpdated = replicaRowUpdated;
            return this;
        }

        public EvidenceBuilder onReplica(String replicaRowUpdated) {
            return onReplica(ts(replicaRowUpdated));
        }

        public EvidenceBuilder rows(HistoryRow... rows) {
            existingRows.addAll(List.of(rows));
            return this;
        }

        public EvidenceBuilder rows(List<HistoryRow> rows) {
            existingRows.addAll(rows);
            return this;
        }

        public EvidenceBuilder events(TelemetryEvent... telemetry) {
            events.addAll(List.of(telemetry));
            return this;
        }

        public TaskEvidence build() {
            return new TaskEvidence(snapshot, onReplica, replicaRowUpdated, List.copyOf(existingRows),
                                    List.copyOf(events));
        }
    }

    /** The row the planner is expected to write. Defaults to an observed row copied from the snapshot. */
    public static final class PlannedRowBuilder {
        private LocalDateTime updated;
        private String action;
        private String updatedBy;
        private String state;
        private String assignee;
        private String terminationReason;
        private String terminationProcess;
        private LocalDateTime lastReconfigurationTime;
        private LocalDateTime reconfigureRequestTime;
        private PlannedRow.Template template = PlannedRow.Template.SNAPSHOT;
        private Long baseUpdateId;
        private boolean snapshotNotes;
        private boolean snapshotRow;
        private PlannedRow.RowSource source = PlannedRow.RowSource.APP_INSIGHTS;
        private PlannedRow.Confidence confidence = PlannedRow.Confidence.OBSERVED;
        private String rule;

        public PlannedRowBuilder at(String value) {
            this.updated = ts(value);
            return this;
        }

        public PlannedRowBuilder at(LocalDateTime value) {
            this.updated = value;
            return this;
        }

        public PlannedRowBuilder action(String value) {
            this.action = value;
            return this;
        }

        public PlannedRowBuilder by(String value) {
            this.updatedBy = value;
            return this;
        }

        public PlannedRowBuilder state(String value) {
            this.state = value;
            return this;
        }

        public PlannedRowBuilder assignee(String value) {
            this.assignee = value;
            return this;
        }

        public PlannedRowBuilder terminationReason(String value) {
            this.terminationReason = value;
            return this;
        }

        public PlannedRowBuilder terminationProcess(String value) {
            this.terminationProcess = value;
            return this;
        }

        public PlannedRowBuilder reconfiguredAt(String value) {
            this.lastReconfigurationTime = ts(value);
            return this;
        }

        public PlannedRowBuilder reconfiguredAt(LocalDateTime value) {
            this.lastReconfigurationTime = value;
            return this;
        }

        public PlannedRowBuilder reconfigureRequestedAt(String value) {
            this.reconfigureRequestTime = ts(value);
            return this;
        }

        public PlannedRowBuilder reconfigureRequestedAt(LocalDateTime value) {
            this.reconfigureRequestTime = value;
            return this;
        }

        /** Template BASE, copying the given real history row. */
        public PlannedRowBuilder base(long updateId) {
            this.template = PlannedRow.Template.BASE;
            this.baseUpdateId = updateId;
            return this;
        }

        public PlannedRowBuilder snapshotNotes(boolean value) {
            this.snapshotNotes = value;
            return this;
        }

        public PlannedRowBuilder snapshotRow(boolean value) {
            this.snapshotRow = value;
            return this;
        }

        public PlannedRowBuilder exact() {
            this.source = PlannedRow.RowSource.PRIMARY;
            this.confidence = PlannedRow.Confidence.EXACT;
            return this;
        }

        public PlannedRowBuilder observed() {
            this.source = PlannedRow.RowSource.APP_INSIGHTS;
            this.confidence = PlannedRow.Confidence.OBSERVED;
            return this;
        }

        public PlannedRowBuilder inferred() {
            this.source = PlannedRow.RowSource.RULE;
            this.confidence = PlannedRow.Confidence.INFERRED;
            return this;
        }

        public PlannedRowBuilder inferredFromApplicationInsights() {
            this.source = PlannedRow.RowSource.APP_INSIGHTS;
            this.confidence = PlannedRow.Confidence.INFERRED;
            return this;
        }

        public PlannedRowBuilder rule(String value) {
            this.rule = value;
            return this;
        }

        public PlannedRow build() {
            return new PlannedRow(TASK_ID, updated, action, updatedBy, state, assignee, terminationReason,
                                  terminationProcess, lastReconfigurationTime, reconfigureRequestTime, template,
                                  baseUpdateId, snapshotNotes, snapshotRow, source, confidence, rule);
        }
    }
}
