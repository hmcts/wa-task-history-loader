package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.CalibrationBuilder;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.EvidenceBuilder;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.SettingsBuilder;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanIssue;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan.Status;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_ASSIGNED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_CANCELLED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_COMPLETED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.ActionRules.STATE_UNASSIGNED;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.AS_OF;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.GAP_END;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.GAP_START;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.SYSTEM_AUTO_ASSIGN;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.SYSTEM_CONFIGURE;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.SYSTEM_MARK;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.SYSTEM_WARNING;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.TASK_ID;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.asHistoryRow;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.calibration;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.event;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.evidence;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.expectedCreationCopy;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.expectedRow;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.expectedSnapshotRow;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.historyRow;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.settings;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.snapshot;
import static uk.gov.hmcts.reform.wataskhistoryloader.plan.PlanFixtures.ts;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.ASSIGN;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.CANCEL;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.CLAIM;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.COMPLETE;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.INITIATION;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.MARK_RECONFIGURE;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.RECONFIGURE;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.UNCLAIM;
import static uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind.WARNING;

@SuppressWarnings({"PMD.TooManyMethods", "PMD.GodClass", "PMD.ExcessiveClassLength", "PMD.ExcessivePublicCount"})
class HistoryPlannerTest {

    private static final long BASE_ID = 100;
    private static final String BASE_TIME = "2026-11-03T10:00:00";
    private static final String TAIL_TIME = "2026-11-10T09:30:00";
    private static final String T1 = "2026-11-04T10:00:00";
    private static final String T2 = "2026-11-04T11:00:00";
    private static final String T3 = "2026-11-04T12:00:00";
    private static final String CREATED = "2026-11-05T09:00:00";
    private static final String TERMINATE_USER = "system-terminate";
    private static final String COMPLETION_PROCESS = "EXUI_CASE-EVENT_COMPLETION";
    private static final String CANCELLATION_PROCESS = "EXUI_CASE-EVENT_CANCELLATION";

    // ---------------------------------------------------------------- helpers

    private static TaskPlan plan(EvidenceBuilder evidence) {
        return plan(settings(), calibration(), evidence);
    }

    private static TaskPlan plan(SettingsBuilder settings, EvidenceBuilder evidence) {
        return plan(settings, calibration(), evidence);
    }

    private static TaskPlan plan(CalibrationBuilder calibration, EvidenceBuilder evidence) {
        return plan(settings(), calibration, evidence);
    }

    private static TaskPlan plan(SettingsBuilder settings, CalibrationBuilder calibration, EvidenceBuilder evidence) {
        return new HistoryPlanner(settings.build(), calibration.build()).plan(evidence.build());
    }

    private static List<PlannedRow> rowsBeforeSnapshot(TaskPlan plan) {
        return plan.rows().stream().filter(row -> !row.snapshotRow()).toList();
    }

    private static PlanIssue issue(String issue, String kind, String time) {
        return new PlanIssue(TASK_ID, issue, kind, ts(time));
    }

    private static HistoryRow baseRow(String assignee) {
        return historyRow().id(BASE_ID).updated(BASE_TIME)
            .action(assignee == null ? ActionRules.CONFIGURE : ActionRules.CLAIM)
            .by(assignee == null ? SYSTEM_CONFIGURE : assignee)
            .state(assignee == null ? STATE_UNASSIGNED : STATE_ASSIGNED).assignee(assignee).build();
    }

    private static HistoryRow tailRow(String assignee) {
        return historyRow().id(BASE_ID + 1).updated(TAIL_TIME).action(ActionRules.ADD_WARNING).by(SYSTEM_WARNING)
            .state(assignee == null ? STATE_UNASSIGNED : STATE_ASSIGNED).assignee(assignee).build();
    }

    private static HistoryRow terminateRow(String assignee, String reason, String process) {
        return historyRow().id(BASE_ID + 1).updated(TAIL_TIME).action(ActionRules.TERMINATE).by(TERMINATE_USER)
            .terminated(reason, process).assignee(assignee).build();
    }

    private static TaskSnapshot snapshotOf(HistoryRow row) {
        PlanFixtures.SnapshotBuilder builder = snapshot().created("2026-11-01T09:00:00")
            .lastUpdated(row.updated()).lastUpdatedAction(row.action()).lastUpdatedBy(row.updatedBy())
            .assignee(row.assignee()).state(row.state());
        if (ActionRules.STATE_TERMINATED.equals(row.state())) {
            builder.terminated(row.terminationReason(), row.terminationProcess());
        }
        return builder.build();
    }

    /** A task on the replica, assigned to baseAssignee before the gap, whose real rows resume after the gap. */
    private static EvidenceBuilder presentTask(String baseAssignee, String tailAssignee) {
        return presentTaskThen(baseAssignee, tailRow(tailAssignee));
    }

    private static EvidenceBuilder presentTaskThen(String baseAssignee, HistoryRow tail) {
        return evidence(snapshotOf(tail)).onReplica().rows(baseRow(baseAssignee), tail);
    }

    /** A task on the replica whose latest change is its last real row before the gap. */
    private static EvidenceBuilder presentTaskWithoutLaterRows(HistoryRow base) {
        return evidence(snapshotOf(base)).onReplica().rows(base);
    }

    /** Expected-row starting point for present tasks: the template is the last real row before the gap. */
    private static PlanFixtures.PlannedRowBuilder fromBase() {
        return expectedRow().base(BASE_ID);
    }

    private static PlanFixtures.PlannedRowBuilder baseRowOf(String action, String by, String state,
                                                           String assignee, String at) {
        return fromBase().at(at).action(action).by(by).state(state).assignee(assignee);
    }

    private static void assertUnresolved(TaskPlan plan, String reason) {
        assertThat(plan.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(plan.detail()).isEqualTo(reason);
        assertThat(plan.rows()).isEmpty();
        assertThat(plan.syncTaskRow()).isFalse();
        assertThat(plan.issues()).containsExactly(new PlanIssue(TASK_ID, reason, null, null));
    }

    // ---------------------------------------------------------------- absent tasks: creation

    @Nested
    class AbsentTaskCreation {

        @Test
        void first_row_is_written_twice_at_the_time_of_the_initiation_request() {
            TaskSnapshot snapshot = snapshot().build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(INITIATION).at("2026-11-05T09:00:10").build()));

            PlannedRow configure = expectedRow().at("2026-11-05T09:00:10").action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).observed().rule("initiation-request").build();
            assertThat(plan.rows()).containsExactly(configure, configure, expectedSnapshotRow(snapshot));
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.syncTaskRow()).isTrue();
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void first_row_without_initiation_request_is_at_the_created_time_and_inferred() {
            TaskSnapshot snapshot = snapshot().build();

            TaskPlan plan = plan(evidence(snapshot));

            PlannedRow configure = expectedRow().at(CREATED).action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).inferred().rule("task-created-time").build();
            assertThat(plan.rows()).containsExactly(configure, configure, expectedSnapshotRow(snapshot));
        }

        @Test
        void earliest_initiation_request_times_the_first_row() {
            TaskSnapshot snapshot = snapshot().build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(INITIATION).at("2026-11-05T09:00:20").build(),
                event(INITIATION).at("2026-11-05T09:00:10").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated).startsWith(ts("2026-11-05T09:00:10"));
        }

        @Test
        void first_row_is_written_once_when_task_management_does_not_duplicate_it() {
            TaskSnapshot snapshot = snapshot().build();

            TaskPlan plan = plan(settings().duplicateCreationRow(false), evidence(snapshot));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::snapshotRow)
                .containsExactly(tuple(ActionRules.CONFIGURE, false),
                                 tuple(ActionRules.ADD_WARNING, true));
        }

        @Test
        void first_row_user_is_the_configure_system_user() {
            CalibrationBuilder calibration = calibration().systemUser(ActionRules.CONFIGURE, "someone-else");

            TaskPlan plan = plan(calibration, evidence(snapshot().build()));

            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::updatedBy)
                .containsExactly("someone-else", "someone-else");
        }

        @Test
        void first_row_without_a_known_system_user_leaves_the_task_unresolved() {
            TaskPlan plan = plan(calibration().withoutSystemUsers(), evidence(snapshot().build()));

            assertUnresolved(plan, "system-user-unknown");
        }
    }

    // ---------------------------------------------------------------- absent tasks: auto-assigned

    @Nested
    class AbsentAutoAssignedTask {

        @Test
        void auto_assigned_task_starts_with_auto_assign_row_for_the_assignee_the_primary_still_shows() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(evidence(snapshot));

            PlannedRow autoAssign = expectedRow().at(CREATED).action(ActionRules.AUTO_ASSIGN)
                .by(SYSTEM_AUTO_ASSIGN).state(STATE_ASSIGNED).assignee("alice").inferred()
                .rule("task-created-time").build();
            assertThat(plan.rows()).containsExactly(autoAssign, autoAssign, expectedSnapshotRow(snapshot));
        }

        @Test
        void auto_assign_row_falls_back_to_the_configure_system_user() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(calibration().withoutSystemUser(ActionRules.AUTO_ASSIGN), evidence(snapshot));

            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::action, PlannedRow::updatedBy)
                .containsExactly(tuple(ActionRules.AUTO_ASSIGN, SYSTEM_CONFIGURE),
                                 tuple(ActionRules.AUTO_ASSIGN, SYSTEM_CONFIGURE));
        }

        @Test
        void first_assignee_is_the_actor_of_the_first_unclaim() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(INITIATION).at("2026-11-05T09:00:10").build(),
                event(UNCLAIM).at("2026-11-06T10:00:00").by("alice").build()));

            PlannedRow autoAssign = expectedRow().at("2026-11-05T09:00:10").action(ActionRules.AUTO_ASSIGN)
                .by(SYSTEM_AUTO_ASSIGN).state(STATE_ASSIGNED).assignee("alice").observed()
                .rule("initiation-request").build();
            PlannedRow unclaim = expectedRow().at("2026-11-06T10:00:00").action(ActionRules.UNCLAIM).by("alice")
                .state(STATE_UNASSIGNED).observed().rule("unclaim-request").build();
            assertThat(plan.rows()).containsExactly(autoAssign, autoAssign, unclaim, expectedSnapshotRow(snapshot));
        }

        @ParameterizedTest(name = "unclaim request kept by App Insights: {0}")
        @CsvSource({"true", "false"})
        void first_assignee_is_the_user_of_an_unclaim_that_is_the_primarys_current_row(boolean requestKept) {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).lastUpdated("2026-11-06T10:00:00.03")
                .lastUpdatedAction(ActionRules.UNCLAIM).lastUpdatedBy("alice").build();
            EvidenceBuilder evidence = evidence(snapshot);
            if (requestKept) {
                evidence.events(event(UNCLAIM).at("2026-11-06T10:00:00").by("alice").build());
            }

            TaskPlan plan = plan(evidence);

            PlannedRow autoAssign = expectedRow().at(CREATED).action(ActionRules.AUTO_ASSIGN)
                .by(SYSTEM_AUTO_ASSIGN).state(STATE_ASSIGNED).assignee("alice").inferred()
                .rule("task-created-time").build();
            assertThat(plan.rows()).containsExactly(autoAssign, autoAssign, expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void first_assignee_is_the_assignee_of_an_exact_row_that_does_not_change_it_even_after_other_requests() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(WARNING).at("2026-11-06T10:00:00").build()));

            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::action, PlannedRow::assignee)
                .containsExactly(tuple(ActionRules.AUTO_ASSIGN, "alice"),
                                 tuple(ActionRules.AUTO_ASSIGN, "alice"),
                                 tuple(ActionRules.ADD_WARNING, "alice"));
        }

        @Test
        void first_assignee_is_unknown_when_a_claim_comes_first() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("bob").build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(CLAIM).at("2026-11-06T10:00:00").by("bob").build()));

            assertUnresolved(plan, "auto-assignee-unknown");
        }

        @Test
        void first_assignee_is_unknown_when_an_assign_comes_first() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("bob").build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(ASSIGN).at("2026-11-06T10:00:00").by("carol").assignedTo("bob").build()));

            assertUnresolved(plan, "auto-assignee-unknown");
        }

        @Test
        void first_assignee_is_unknown_when_an_unclaim_names_no_user() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(UNCLAIM).at("2026-11-06T10:00:00").build()));

            assertUnresolved(plan, "auto-assignee-unknown");
        }

        @Test
        void first_assignee_is_unknown_when_the_first_exact_row_changes_the_assignee() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("bob")
                .lastUpdatedAction(ActionRules.CLAIM).lastUpdatedBy("bob").build();

            TaskPlan plan = plan(evidence(snapshot));

            assertUnresolved(plan, "auto-assignee-unknown");
        }

        @Test
        void first_assignee_is_unknown_when_the_first_exact_row_shows_nobody() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).build();

            TaskPlan plan = plan(evidence(snapshot));

            assertUnresolved(plan, "auto-assignee-unknown");
        }
    }

    // ---------------------------------------------------------------- absent tasks: snapshot is the first row

    @Nested
    class AbsentTaskWhoseSnapshotIsItsFirstRow {

        private TaskSnapshot firstRowSnapshot() {
            return snapshot().lastUpdated("2026-11-05T09:00:03").lastUpdatedAction(ActionRules.CONFIGURE)
                .lastUpdatedBy(SYSTEM_CONFIGURE).build();
        }

        @Test
        void plan_is_one_copy_of_the_snapshot_row_plus_the_snapshot_row() {
            TaskSnapshot snapshot = firstRowSnapshot();

            TaskPlan plan = plan(evidence(snapshot));

            assertThat(plan.rows()).containsExactly(expectedCreationCopy(snapshot), expectedSnapshotRow(snapshot));
            assertThat(plan.rows()).extracting(PlannedRow::snapshotRow).containsExactly(false, true);
            assertThat(plan.rows()).extracting(PlannedRow::rule)
                .containsExactly("creation-row-pair", "primary-current-row");
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void initiation_request_does_not_add_a_separate_creation_step() {
            TaskSnapshot snapshot = firstRowSnapshot();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(INITIATION).at("2026-11-05T09:00:01").build()));

            assertThat(plan.rows()).containsExactly(expectedCreationCopy(snapshot), expectedSnapshotRow(snapshot));
        }

        @Test
        void auto_assign_snapshot_is_the_first_row_without_looking_for_a_first_assignee() {
            TaskSnapshot snapshot = snapshot().autoAssigned(true).state(STATE_ASSIGNED).assignee("alice")
                .lastUpdated("2026-11-05T09:00:03").lastUpdatedAction(ActionRules.AUTO_ASSIGN)
                .lastUpdatedBy(SYSTEM_AUTO_ASSIGN).build();

            TaskPlan plan = plan(evidence(snapshot));

            assertThat(plan.rows()).containsExactly(expectedCreationCopy(snapshot), expectedSnapshotRow(snapshot));
        }

        @Test
        void only_the_snapshot_row_is_planned_without_duplicate_creation_rows() {
            TaskSnapshot snapshot = firstRowSnapshot();

            TaskPlan plan = plan(settings().duplicateCreationRow(false), evidence(snapshot));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }

        @Test
        void given_a_reconfigured_task_whose_snapshot_is_a_configure_row_still_gets_a_separate_creation_step() {
            TaskSnapshot snapshot = snapshot().lastUpdated("2026-11-06T10:00:01")
                .lastUpdatedAction(ActionRules.CONFIGURE).lastUpdatedBy(SYSTEM_CONFIGURE)
                .reconfiguredAt("2026-11-06T10:00:00.5").build();

            TaskPlan plan = plan(evidence(snapshot));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::snapshotRow, PlannedRow::updated)
                .containsExactly(
                    tuple(ActionRules.CONFIGURE, false, ts(CREATED)),
                    tuple(ActionRules.CONFIGURE, false, ts(CREATED)),
                    tuple(ActionRules.CONFIGURE, true, ts("2026-11-06T10:00:01")));
        }
    }

    // ---------------------------------------------------------------- refusals

    @Nested
    class Refusals {

        @Test
        void history_without_a_task_row_is_unresolved() {
            TaskPlan plan = plan(evidence(snapshot().build()).rows(baseRow(null)));

            assertUnresolved(plan, "history-without-task-row");
            assertThat(plan.onReplica()).isFalse();
        }

        @Test
        void task_created_at_the_end_of_the_gap_is_unresolved() {
            TaskPlan plan = plan(evidence(snapshot().created(GAP_END).lastUpdated("2026-11-10T09:00:03").build()));

            assertUnresolved(plan, "missing-on-replica-but-created-after-gap");
        }

        @Test
        void task_created_just_before_the_end_of_the_gap_is_planned() {
            TaskPlan plan = plan(evidence(snapshot().created(GAP_END.minusNanos(1000)).build()));

            assertThat(plan.status()).isEqualTo(Status.PLANNED);
        }

        @Test
        void task_changed_after_the_settle_period_began_is_deferred() {
            TaskPlan plan = plan(evidence(snapshot().lastUpdated(AS_OF.minusHours(1).plusNanos(1000)).build()));

            assertThat(plan.status()).isEqualTo(Status.DEFERRED);
            assertThat(plan.detail()).isEqualTo("changed-too-recently");
            assertThat(plan.rows()).isEmpty();
            assertThat(plan.syncTaskRow()).isFalse();
            assertThat(plan.issues()).containsExactly(new PlanIssue(TASK_ID, "changed-too-recently", null, null));
        }

        @Test
        void task_changed_exactly_one_settle_period_ago_is_planned() {
            TaskPlan plan = plan(evidence(snapshot().lastUpdated(AS_OF.minusHours(1)).build()));

            assertThat(plan.status()).isEqualTo(Status.PLANNED);
        }

        @Test
        void created_after_the_gap_is_reported_before_changed_too_recently() {
            TaskPlan plan = plan(evidence(snapshot().created(GAP_END.plusDays(1))
                .lastUpdated(AS_OF.minusMinutes(1)).build()));

            assertUnresolved(plan, "missing-on-replica-but-created-after-gap");
        }

        @Test
        void given_a_task_on_the_replica_created_after_the_gap_is_not_refused() {
            TaskSnapshot snapshot = snapshot().created(GAP_END.plusDays(1)).lastUpdated(GAP_END.plusDays(1)).build();

            TaskPlan plan = plan(evidence(snapshot).onReplica());

            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }
    }

    // ---------------------------------------------------------------- window

    @Nested
    class FillWindow {

        @Test
        void absent_task_is_filled_up_to_the_moment_the_primary_was_read() {
            TaskSnapshot snapshot = snapshot().state(STATE_ASSIGNED).assignee("alice")
                .lastUpdated("2026-11-11T20:00:00").build();

            TaskPlan plan = plan(evidence(snapshot).events(
                event(INITIATION).at("2026-11-05T09:00:10").build(),
                event(CLAIM).at("2026-11-11T08:00:00").by("alice").build()));

            PlannedRow claim = expectedRow().at("2026-11-11T08:00:00").action(ActionRules.CLAIM).by("alice")
                .state(STATE_ASSIGNED).assignee("alice").observed().rule("claim-request").build();
            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::action)
                .containsExactly(ActionRules.CONFIGURE, ActionRules.CONFIGURE, ActionRules.CLAIM);
            assertThat(rowsBeforeSnapshot(plan)).last().isEqualTo(claim);
        }

        @Test
        void absent_task_events_at_or_after_the_read_time_are_ignored() {
            TaskPlan plan = plan(evidence(snapshot().build()).events(
                event(CLAIM).at(AS_OF).by("alice").build(),
                event(CLAIM).at(AS_OF.plusHours(1)).by("alice").build()));

            assertThat(plan.issues()).isEmpty();
            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::action)
                .containsExactly(ActionRules.CONFIGURE, ActionRules.CONFIGURE);
        }

        @Test
        void present_task_events_outside_the_gap_are_ignored_and_the_gap_start_is_included() {
            TaskPlan plan = plan(presentTask(null, "dave").events(
                event(CLAIM).at(GAP_START.minusSeconds(1)).by("bob").build(),
                event(CLAIM).at(GAP_START).by("carol").build(),
                event(CLAIM).at(GAP_END).by("erin").build(),
                event(CLAIM).at(GAP_END.plusHours(5)).by("frank").build()));

            assertThat(plan.issues()).isEmpty();
            assertThat(plan.rows()).extracting(PlannedRow::updatedBy).containsExactly("carol");
        }
    }

    // ---------------------------------------------------------------- claim

    @Nested
    class Claim {

        @Test
        void claim_assigns_the_task_to_the_actor() {
            TaskPlan plan = plan(presentTask(null, "alice").events(
                event(CLAIM).at(T1).by("alice").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.CLAIM, "alice", STATE_ASSIGNED, "alice", T1)
                    .observed().rule("claim-request").build());
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.syncTaskRow()).isFalse();
        }

        @Test
        void given_a_repeated_claim_by_the_same_user_still_writes_a_row() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(CLAIM).at(T1).by("alice").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.CLAIM, "alice", STATE_ASSIGNED, "alice", T1)
                    .observed().rule("claim-request").build());
        }

        @Test
        void claim_without_actor_uses_the_assignee_of_the_next_exact_row_and_is_inferred() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(CLAIM).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.CLAIM, "bob", STATE_ASSIGNED, "bob", T1)
                    .inferredFromApplicationInsights().rule("claim-user-from-next-row").build());
        }

        @Test
        void claim_without_actor_looks_past_requests_that_do_not_change_the_assignee() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(CLAIM).at(T1).build(),
                event(WARNING).at(T2).build()));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::updatedBy)
                .containsExactly(tuple(ActionRules.CLAIM, "bob"),
                                 tuple(ActionRules.ADD_WARNING, SYSTEM_WARNING));
        }

        @Test
        void claim_without_actor_is_dropped_when_the_next_exact_row_itself_changes_the_assignee() {
            HistoryRow tail = historyRow().id(BASE_ID + 1).updated(TAIL_TIME).action(ActionRules.CLAIM).by("bob")
                .state(STATE_ASSIGNED).assignee("bob").build();

            TaskPlan plan = plan(presentTaskThen(null, tail).events(
                event(CLAIM).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void claim_without_actor_is_dropped_when_an_unclaim_lies_before_the_next_exact_row() {
            TaskPlan plan = plan(presentTask("alice", "bob").events(
                event(CLAIM).at(T1).build(),
                event(UNCLAIM).at(T2).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.UNCLAIM);
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
        }

        @Test
        void claim_without_actor_is_dropped_when_an_assign_lies_before_the_next_exact_row() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(CLAIM).at(T1).build(),
                event(ASSIGN).at(T2).by("carol").assignedTo("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.ASSIGN);
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
        }

        @Test
        void claim_without_actor_is_dropped_when_a_claim_lies_before_the_next_exact_row() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(CLAIM).at(T1).build(),
                event(CLAIM).at(T2).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updatedBy).containsExactly("bob");
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
        }

        @Test
        void claim_without_actor_is_dropped_when_there_is_no_next_exact_row() {
            TaskPlan plan = plan(presentTaskWithoutLaterRows(baseRow(null)).events(
                event(CLAIM).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
        }

        @Test
        void claim_without_actor_is_dropped_when_the_next_exact_row_shows_nobody() {
            TaskPlan plan = plan(presentTask(null, null).events(
                event(CLAIM).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("claim-without-user", "CLAIM", T1));
        }
    }

    // ---------------------------------------------------------------- unclaim

    @Nested
    class Unclaim {

        @Test
        void unclaim_takes_the_task_off_its_assignee_and_is_written_by_the_actor() {
            TaskPlan plan = plan(presentTask("alice", null).events(
                event(UNCLAIM).at(T1).by("alice").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.UNCLAIM, "alice", STATE_UNASSIGNED, null, T1)
                    .observed().rule("unclaim-request").build());
        }

        @Test
        void unclaim_by_somebody_else_is_written_by_that_user() {
            TaskPlan plan = plan(presentTask("alice", null).events(
                event(UNCLAIM).at(T1).by("manager").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updatedBy, PlannedRow::assignee)
                .containsExactly(tuple("manager", null));
        }

        @Test
        void unclaim_without_actor_is_written_by_the_current_assignee_and_is_inferred() {
            TaskPlan plan = plan(presentTask("alice", null).events(
                event(UNCLAIM).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.UNCLAIM, "alice", STATE_UNASSIGNED, null, T1)
                    .inferredFromApplicationInsights().rule("unclaim-user-assumed-assignee").build());
        }

        @Test
        void unclaim_without_actor_or_assignee_is_dropped() {
            TaskPlan plan = plan(presentTask(null, null).events(
                event(UNCLAIM).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("unclaim-without-user", "UNCLAIM", T1));
        }
    }

    // ---------------------------------------------------------------- assign

    @Nested
    class Assign {

        @ParameterizedTest(name = "old={0} assigner={1} new={2} -> {3}")
        @CsvSource(value = {
            "NONE, alice, alice, Claim",
            "NONE, alice, bob, Assign",
            "alice, alice, NONE, Unclaim",
            "alice, bob, NONE, Unassign",
            "alice, bob, bob, UnassignClaim",
            "alice, alice, bob, UnclaimAssign",
            "alice, carol, bob, UnassignAssign"
        }, nullValues = "NONE")
        void assign_is_named_by_the_rule_and_changes_state_and_assignee(String oldAssignee, String assigner,
                                                                         String newAssignee, String action) {
            TaskPlan plan = plan(presentTask(oldAssignee, newAssignee).events(
                event(ASSIGN).at(T1).by(assigner).assignedTo(newAssignee).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(action, assigner, newAssignee == null ? STATE_UNASSIGNED : STATE_ASSIGNED, newAssignee,
                          T1).observed().rule("assign-request").build());
            assertThat(plan.issues()).isEmpty();
        }

        @ParameterizedTest(name = "old={0} assigner={1} new={2}")
        @CsvSource(value = {
            "alice, carol, alice",
            "alice, alice, alice",
            "NONE, alice, NONE"
        }, nullValues = "NONE")
        void assign_that_changes_nothing_is_dropped(String oldAssignee, String assigner, String newAssignee) {
            TaskPlan plan = plan(presentTask(oldAssignee, oldAssignee).events(
                event(ASSIGN).at(T1).by(assigner).assignedTo(newAssignee).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("assign-without-effect", "ASSIGN", T1));
        }

        @Test
        void the_old_assignee_is_the_one_the_task_was_given_to_by_the_requests_before() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(CLAIM).at(T1).by("alice").build(),
                event(ASSIGN).at(T2).by("carol").assignedTo("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action)
                .containsExactly(ActionRules.CLAIM, ActionRules.UNASSIGN_ASSIGN);
        }

        @Test
        void an_assignee_left_on_a_row_of_an_unassigned_task_does_not_count_as_old_assignee() {
            HistoryRow staleBase = historyRow().id(BASE_ID).updated(BASE_TIME).action(ActionRules.UNCLAIM)
                .by("alice").state(STATE_UNASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(presentTaskWithoutLaterRows(staleBase).events(
                event(ASSIGN).at(T1).by("alice").assignedTo("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.CLAIM);
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void assign_without_actor_is_dropped() {
            TaskPlan plan = plan(presentTask(null, "bob").events(
                event(ASSIGN).at(T1).assignedTo("bob").build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("assign-without-user", "ASSIGN", T1));
        }
    }

    // ---------------------------------------------------------------- complete

    @Nested
    class Complete {

        @Test
        void complete_takes_the_assignee_and_completion_process_from_the_next_exact_row() {
            HistoryRow terminate = terminateRow("alice", "completed", COMPLETION_PROCESS);

            TaskPlan plan = plan(presentTaskThen(null, terminate).events(
                event(COMPLETE).at(T1).by("alice").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.COMPLETE, "alice", STATE_COMPLETED, "alice", T1)
                    .terminationProcess(COMPLETION_PROCESS).observed().rule("complete-request").build());
        }

        @Test
        void complete_by_somebody_else_keeps_the_assignee_the_next_exact_row_shows() {
            HistoryRow terminate = terminateRow("alice", "completed", COMPLETION_PROCESS);

            TaskPlan plan = plan(presentTaskThen("alice", terminate).events(
                event(COMPLETE).at(T1).by("admin").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updatedBy, PlannedRow::assignee)
                .containsExactly(tuple("admin", "alice"));
        }

        @Test
        void complete_ignores_a_termination_process_that_is_not_a_completion() {
            HistoryRow terminate = terminateRow("alice", "completed", CANCELLATION_PROCESS);

            TaskPlan plan = plan(presentTaskThen("alice", terminate).events(
                event(COMPLETE).at(T1).by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::terminationProcess).containsExactly((String) null);
        }

        @Test
        void complete_keeps_the_tracked_assignee_when_no_exact_row_follows() {
            TaskPlan plan = plan(presentTaskWithoutLaterRows(baseRow("alice")).events(
                event(COMPLETE).at(T1).by("alice").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.COMPLETE, "alice", STATE_COMPLETED, "alice", T1)
                    .observed().rule("complete-request").build());
        }

        @Test
        void complete_keeps_the_tracked_assignee_when_the_next_exact_row_itself_changes_the_assignee() {
            HistoryRow unclaim = historyRow().id(BASE_ID + 1).updated(TAIL_TIME).action(ActionRules.UNCLAIM)
                .by("alice").state(STATE_UNASSIGNED).build();

            TaskPlan plan = plan(presentTaskThen("alice", unclaim).events(
                event(COMPLETE).at(T1).by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::assignee).containsExactly("alice");
        }

        @Test
        void complete_without_actor_is_written_by_the_assignee_and_is_inferred() {
            TaskPlan plan = plan(presentTaskWithoutLaterRows(baseRow("alice")).events(
                event(COMPLETE).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.COMPLETE, "alice", STATE_COMPLETED, "alice", T1)
                    .inferredFromApplicationInsights().rule("complete-user-assumed-assignee").build());
        }

        @Test
        void complete_without_actor_uses_the_assignee_the_next_exact_row_shows() {
            HistoryRow terminate = terminateRow("bob", "completed", COMPLETION_PROCESS);

            TaskPlan plan = plan(presentTaskThen(null, terminate).events(
                event(COMPLETE).at(T1).build()));

            assertThat(plan.rows()).extracting(PlannedRow::updatedBy, PlannedRow::assignee)
                .containsExactly(tuple("bob", "bob"));
        }

        @Test
        void complete_without_actor_or_assignee_is_dropped() {
            TaskPlan plan = plan(presentTaskWithoutLaterRows(baseRow(null)).events(
                event(COMPLETE).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("complete-without-user", "COMPLETE", T1));
        }
    }

    // ---------------------------------------------------------------- cancel

    @Nested
    class Cancel {

        @Test
        void cancel_closes_the_task_without_touching_the_assignee_and_takes_the_cancellation_process() {
            HistoryRow terminate = terminateRow("alice", "cancelled", CANCELLATION_PROCESS);

            TaskPlan plan = plan(presentTaskThen("alice", terminate).events(
                event(CANCEL).at(T1).by("admin").build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.CANCEL, "admin", STATE_CANCELLED, "alice", T1)
                    .terminationProcess(CANCELLATION_PROCESS).observed().rule("cancel-request").build());
        }

        @Test
        void cancel_ignores_a_termination_process_that_is_not_a_cancellation() {
            HistoryRow terminate = terminateRow("alice", "cancelled", COMPLETION_PROCESS);

            TaskPlan plan = plan(presentTaskThen("alice", terminate).events(
                event(CANCEL).at(T1).by("admin").build()));

            assertThat(plan.rows()).extracting(PlannedRow::terminationProcess).containsExactly((String) null);
        }

        @Test
        void cancel_without_actor_is_dropped() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(CANCEL).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("cancel-without-user", "CANCEL", T1));
        }
    }

    // ---------------------------------------------------------------- closed tasks

    @Nested
    class ClosedTasks {

        @Test
        void given_a_request_after_complete_is_reported_and_writes_no_row() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(COMPLETE).at(T1).by("alice").build(),
                event(CLAIM).at(T2).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.COMPLETE);
            assertThat(plan.issues()).containsExactly(issue("event-after-task-closed", "CLAIM", T2));
        }

        @Test
        void given_a_request_after_cancel_is_reported_and_writes_no_row() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(CANCEL).at(T1).by("admin").build(),
                event(WARNING).at(T2).build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.CANCEL);
            assertThat(plan.issues()).containsExactly(issue("event-after-task-closed", "WARNING", T2));
        }

        @Test
        void given_a_request_after_a_real_terminate_row_is_reported_and_writes_no_row() {
            HistoryRow terminated = historyRow().id(BASE_ID).updated(BASE_TIME).action(ActionRules.TERMINATE)
                .by(TERMINATE_USER).terminated("completed", COMPLETION_PROCESS).assignee("alice").build();

            TaskPlan plan = plan(presentTaskWithoutLaterRows(terminated).events(
                event(UNCLAIM).at(T1).by("alice").build(),
                event(RECONFIGURE).at(T2).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(
                issue("event-after-task-closed", "UNCLAIM", T1),
                issue("event-after-task-closed", "RECONFIGURE", T2));
        }

        @Test
        void given_a_request_before_the_first_known_row_is_reported_as_before_creation() {
            HistoryRow first = historyRow().id(7).updated("2026-11-05T12:00:00").build();
            TaskSnapshot snapshot = snapshotOf(first);

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(first).events(
                event(CLAIM).at("2026-11-05T10:00:00").by("alice").build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("event-before-creation", "CLAIM", "2026-11-05T10:00:00"));
        }
    }

    // ---------------------------------------------------------------- warnings and reconfiguration

    @Nested
    class WarningsAndReconfiguration {

        @Test
        void given_a_warning_is_written_by_the_warning_system_user_and_changes_neither_state_nor_assignee() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(WARNING).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.ADD_WARNING, SYSTEM_WARNING, STATE_ASSIGNED, "alice", T1)
                    .snapshotNotes(true).observed().rule("notes-request").build());
        }

        @Test
        void rows_from_a_warning_on_take_their_notes_from_the_primary() {
            TaskPlan plan = plan(presentTask("alice", "bob").events(
                event(UNCLAIM).at(T1).by("alice").build(),
                event(WARNING).at(T2).build(),
                event(CLAIM).at(T3).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::snapshotNotes)
                .containsExactly(tuple(ActionRules.UNCLAIM, false),
                                 tuple(ActionRules.ADD_WARNING, true),
                                 tuple(ActionRules.CLAIM, true));
        }

        @Test
        void given_a_warning_without_a_known_system_user_is_dropped() {
            TaskPlan plan = plan(calibration().withoutSystemUser(ActionRules.ADD_WARNING),
                                 presentTask("alice", "alice").events(event(WARNING).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).containsExactly(issue("system-user-unknown", "WARNING", T1));
        }

        @Test
        void warnings_can_be_switched_off() {
            TaskPlan plan = plan(settings().includeWarnings(false), presentTask("alice", "alice").events(
                event(WARNING).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).isEmpty();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void mark_for_reconfigure_records_the_request_time_on_the_row() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(MARK_RECONFIGURE).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                baseRowOf(ActionRules.MARK_FOR_RECONFIGURE, SYSTEM_MARK, STATE_ASSIGNED, "alice", T1)
                    .reconfigureRequestedAt(T1).observed().rule("mark-log-line").build());
        }

        @Test
        void mark_for_reconfigure_without_a_known_system_user_is_dropped() {
            TaskPlan plan = plan(calibration().withoutSystemUser(ActionRules.MARK_FOR_RECONFIGURE),
                                 presentTask("alice", "alice").events(event(MARK_RECONFIGURE).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).extracting(PlanIssue::issue).containsExactly("system-user-unknown");
        }

        @Test
        void reconfigure_writes_a_configure_row_with_the_reconfiguration_time_and_the_snapshot_template() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(RECONFIGURE).at(T1).build()));

            assertThat(plan.rows()).containsExactly(
                expectedRow().at(T1).action(ActionRules.CONFIGURE).by(SYSTEM_CONFIGURE).state(STATE_ASSIGNED)
                    .assignee("alice").reconfiguredAt(T1).observed().rule("reconfigure-log-line").build());
        }

        @Test
        void reconfigure_clears_the_pending_reconfigure_request() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(MARK_RECONFIGURE).at(T1).build(),
                event(RECONFIGURE).at(T2).build()));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::reconfigureRequestTime,
                                               PlannedRow::lastReconfigurationTime)
                .containsExactly(
                    tuple(ActionRules.MARK_FOR_RECONFIGURE, ts(T1), null),
                    tuple(ActionRules.CONFIGURE, null, ts(T2)));
        }

        @Test
        void rows_use_the_base_template_until_a_reconfiguration_and_the_snapshot_template_after_it() {
            TaskPlan plan = plan(presentTask("alice", "bob").events(
                event(UNCLAIM).at(T1).by("alice").build(),
                event(RECONFIGURE).at(T2).build(),
                event(CLAIM).at(T3).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::template, PlannedRow::baseUpdateId,
                                               PlannedRow::lastReconfigurationTime)
                .containsExactly(
                    tuple(ActionRules.UNCLAIM, PlannedRow.Template.BASE, BASE_ID,
                                                        null),
                    tuple(ActionRules.CONFIGURE, PlannedRow.Template.SNAPSHOT, null,
                                                        ts(T2)),
                    tuple(ActionRules.CLAIM, PlannedRow.Template.SNAPSHOT, null,
                                                        ts(T2)));
        }

        @Test
        void two_reconfigure_lines_within_the_tolerance_are_one_reconfiguration() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(RECONFIGURE).at(T1).build(),
                event(RECONFIGURE).at("2026-11-04T10:00:03").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated).containsExactly(ts(T1));
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void two_reconfigure_lines_exactly_one_tolerance_apart_are_one_reconfiguration() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(RECONFIGURE).at(T1).build(),
                event(RECONFIGURE).at("2026-11-04T10:00:05").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated).containsExactly(ts(T1));
        }

        @Test
        void reconfigure_lines_further_apart_than_the_tolerance_are_two_reconfigurations() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(RECONFIGURE).at(T1).build(),
                event(RECONFIGURE).at("2026-11-04T10:00:06").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated)
                .containsExactly(ts(T1), ts("2026-11-04T10:00:06"));
        }

        @Test
        void given_a_reconfigure_line_just_before_the_primarys_last_reconfiguration_is_replaced_by_the_exact_time() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-08T12:00:00")
                .reconfiguredAt("2026-11-05T10:00:00").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)).events(
                event(RECONFIGURE).at("2026-11-05T09:59:58").build()));

            PlannedRow exact = expectedRow().at("2026-11-05T10:00:00").action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).reconfiguredAt("2026-11-05T10:00:00").exact()
                .rule("primary-last-reconfiguration-time").build();
            assertThat(plan.rows()).containsExactly(exact, expectedSnapshotRow(snapshot));
        }

        @Test
        void the_primarys_last_reconfiguration_is_planned_even_without_a_log_line() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-08T12:00:00")
                .reconfiguredAt("2026-11-05T10:00:00").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).extracting(PlannedRow::rule)
                .containsExactly("primary-last-reconfiguration-time", "primary-current-row");
        }

        @Test
        void the_primarys_last_reconfiguration_before_the_gap_is_not_planned() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-08T12:00:00")
                .reconfiguredAt("2026-11-03T14:07:59").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }

        @Test
        void the_primarys_last_reconfiguration_after_the_gap_is_not_planned_for_a_present_task() {
            HistoryRow tail = historyRow().id(BASE_ID + 1).updated(TAIL_TIME).action(ActionRules.ADD_WARNING)
                .by(SYSTEM_WARNING).reconfiguredAt("2026-11-10T09:00:00").build();
            TaskSnapshot snapshot = snapshotOf(tail);

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null), tail));

            assertThat(plan.rows()).isEmpty();
        }

        @Test
        void given_a_reconfigure_line_just_before_the_gap_end_the_reconfiguration_after_the_gap_is_not_repeated() {
            HistoryRow reconfigured = historyRow().id(BASE_ID + 1).updated("2026-11-10T09:00:02")
                .action(ActionRules.CONFIGURE).by(SYSTEM_CONFIGURE).reconfiguredAt("2026-11-10T09:00:01").build();
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-10T09:00:02")
                .lastUpdatedAction(ActionRules.CONFIGURE).lastUpdatedBy(SYSTEM_CONFIGURE)
                .reconfiguredAt("2026-11-10T09:00:01").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null), reconfigured).events(
                event(RECONFIGURE).at("2026-11-10T08:59:58").build()));

            assertThat(plan.rows()).isEmpty();
        }

        @Test
        void given_a_snapshot_row_that_is_the_last_reconfiguration_is_not_planned_twice() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-05T10:00:01")
                .lastUpdatedAction(ActionRules.CONFIGURE).lastUpdatedBy(SYSTEM_CONFIGURE)
                .reconfiguredAt("2026-11-05T10:00:00.5").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)).events(
                event(RECONFIGURE).at("2026-11-05T10:00:00").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }

        @Test
        void given_a_snapshot_row_stamped_just_before_its_reconfiguration_time_is_not_planned_twice() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-05T10:00:00.995")
                .lastUpdatedAction(ActionRules.CONFIGURE).lastUpdatedBy(SYSTEM_CONFIGURE)
                .reconfiguredAt("2026-11-05T10:00:01").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)).events(
                event(RECONFIGURE).at("2026-11-05T10:00:00").build(),
                event(RECONFIGURE).at("2026-11-05T10:00:00.005").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        // A reconfiguration re-runs auto-assignment, so its row is Configure only when the assignee stays.
        @ParameterizedTest(name = "snapshot row {0}")
        @CsvSource({"Configure,,", "AutoAssign,,bob", "AutoUnassign,alice,", "AutoUnassignAssign,alice,bob"})
        void given_a_snapshot_row_written_by_the_last_reconfiguration_is_not_planned_twice(
            String action, String assigneeBefore, String assigneeAfter) {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-05T10:00:00.995")
                .lastUpdatedAction(action).lastUpdatedBy(SYSTEM_CONFIGURE)
                .state(assigneeAfter == null ? STATE_UNASSIGNED : STATE_ASSIGNED).assignee(assigneeAfter)
                .reconfiguredAt("2026-11-05T10:00:01").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(assigneeBefore)).events(
                event(RECONFIGURE).at("2026-11-05T10:00:00").build(),
                event(RECONFIGURE).at("2026-11-05T10:00:00.005").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        @ParameterizedTest(name = "replica row {0}")
        @CsvSource({"AutoAssign,,bob", "AutoUnassign,alice,", "AutoUnassignAssign,alice,bob"})
        void given_a_replica_row_written_by_a_reconfiguration_its_log_line_is_not_planned_again(
            String action, String assigneeBefore, String assigneeAfter) {
            HistoryRow reconfigured = historyRow().id(BASE_ID + 1).updated("2026-11-05T10:00:00.995").action(action)
                .by(SYSTEM_CONFIGURE).state(assigneeAfter == null ? STATE_UNASSIGNED : STATE_ASSIGNED)
                .assignee(assigneeAfter).reconfiguredAt("2026-11-05T10:00:01").build();
            HistoryRow tail = tailRow(assigneeAfter);

            TaskPlan plan = plan(evidence(snapshotOf(tail)).onReplica()
                                     .rows(baseRow(assigneeBefore), reconfigured, tail).events(
                                         event(RECONFIGURE).at("2026-11-05T10:00:00").build(),
                                         event(RECONFIGURE).at("2026-11-05T10:00:00.005").build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void given_a_replica_row_stamped_just_before_the_last_reconfiguration_time_is_not_planned_again() {
            HistoryRow reconfigured = historyRow().id(BASE_ID + 1).updated("2026-11-05T10:00:00.995")
                .action(ActionRules.CONFIGURE).by(SYSTEM_CONFIGURE).reconfiguredAt("2026-11-05T10:00:01").build();
            HistoryRow tail = historyRow().id(BASE_ID + 2).updated(TAIL_TIME).action(ActionRules.ADD_WARNING)
                .by(SYSTEM_WARNING).reconfiguredAt("2026-11-05T10:00:01").build();
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated(TAIL_TIME)
                .reconfiguredAt("2026-11-05T10:00:01").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null), reconfigured, tail));

            assertThat(plan.rows()).isEmpty();
        }

        @Test
        void reconfiguration_can_be_switched_off() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-08T12:00:00")
                .reconfiguredAt("2026-11-05T10:00:00").build();

            TaskPlan plan = plan(settings().includeReconfiguration(false),
                                 evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)).events(
                                     event(MARK_RECONFIGURE).at(T1).build(),
                                     event(RECONFIGURE).at("2026-11-05T10:00:02").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void given_a_reconfigure_line_without_a_known_system_user_is_dropped() {
            TaskPlan plan = plan(calibration().withoutSystemUser(ActionRules.CONFIGURE),
                                 presentTask("alice", "alice").events(event(RECONFIGURE).at(T1).build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).extracting(PlanIssue::issue).containsExactly("system-user-unknown");
        }
    }

    // ---------------------------------------------------------------- matching real rows

    @Nested
    class MatchingRealRows {

        private HistoryRow realClaim(long id, String time, String user) {
            return historyRow().id(id).updated(time).action(ActionRules.CLAIM).by(user).state(STATE_ASSIGNED)
                .assignee(user).build();
        }

        private EvidenceBuilder taskWithRealRows(HistoryRow... realRows) {
            HistoryRow tail = tailRow("bob");
            return evidence(snapshotOf(tail)).onReplica().rows(baseRow(null))
                .rows(realRows).rows(tail);
        }

        @Test
        void given_a_real_row_with_the_same_action_just_after_a_request_the_request_is_not_planned() {
            TaskPlan plan = plan(taskWithRealRows(realClaim(5, "2026-11-04T10:00:00.5", "bob")).events(
                event(CLAIM).at(T1).by("bob").build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).isEmpty();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @ParameterizedTest(name = "real row at {0}")
        @CsvSource({"2026-11-04T10:00:00", "2026-11-04T10:00:05"})
        void given_a_real_row_at_the_request_time_or_exactly_one_tolerance_after_it_still_matches(String rowTime) {
            TaskPlan plan = plan(taskWithRealRows(realClaim(5, rowTime, "bob")).events(
                event(CLAIM).at(T1).by("bob").build()));

            assertThat(plan.rows()).isEmpty();
        }

        @ParameterizedTest(name = "real row at {0}")
        @CsvSource({"2026-11-04T09:59:59.999", "2026-11-04T10:00:05.001"})
        void given_a_real_row_before_the_request_or_more_than_one_tolerance_after_it_is_not_the_request(
            String rowTime) {
            TaskPlan plan = plan(taskWithRealRows(realClaim(5, rowTime, "bob")).events(
                event(CLAIM).at(T1).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.CLAIM);
        }

        @Test
        void given_a_real_row_with_another_action_does_not_absorb_the_request() {
            HistoryRow unclaim = historyRow().id(5).updated("2026-11-04T10:00:00.5").action(ActionRules.UNCLAIM)
                .by("bob").state(STATE_UNASSIGNED).build();

            TaskPlan plan = plan(taskWithRealRows(unclaim).events(
                event(CLAIM).at(T1).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action).containsExactly(ActionRules.CLAIM);
        }

        @Test
        void given_two_requests_before_a_real_row_the_row_stands_for_the_later_one() {
            TaskPlan plan = plan(taskWithRealRows(realClaim(5, "2026-11-04T10:00:03.5", "bob")).events(
                event(CLAIM).at(T1).by("bob").build(),
                event(CLAIM).at("2026-11-04T10:00:03").by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated).containsExactly(ts(T1));
        }

        @Test
        void given_a_genuine_pair_of_real_rows_absorbs_a_pair_of_requests() {
            TaskPlan plan = plan(taskWithRealRows(
                realClaim(5, "2026-11-04T10:00:00.5", "bob"),
                realClaim(6, "2026-11-04T10:00:00.6", "bob")).events(
                event(CLAIM).at(T1).by("bob").build(),
                event(CLAIM).at("2026-11-04T10:00:00.2").by("bob").build()));

            assertThat(plan.rows()).isEmpty();
        }

        @Test
        void given_a_real_row_after_the_gap_stands_for_its_own_request_not_for_one_inside_the_gap() {
            HistoryRow claimedAfterTheGap = realClaim(5, "2026-11-10T09:00:01.2", "bob");

            TaskPlan plan = plan(evidence(snapshotOf(claimedAfterTheGap)).onReplica()
                                     .rows(baseRow(null), claimedAfterTheGap).events(
                                         event(CLAIM).at(GAP_END.minusSeconds(2)).by("alice").build(),
                                         event(CLAIM).at(GAP_END.plusSeconds(1)).by("bob").build()));

            assertThat(plan.rows()).extracting(PlannedRow::updated, PlannedRow::updatedBy)
                .containsExactly(tuple(GAP_END.minusSeconds(2), "alice"));
        }

        @Test
        void given_a_request_just_before_the_snapshot_row_is_that_row_and_is_not_planned_again() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").state(STATE_COMPLETED)
                .assignee("alice").lastUpdated("2026-11-05T10:00:00.4").lastUpdatedAction(ActionRules.COMPLETE)
                .lastUpdatedBy("alice").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow("alice")).events(
                event(COMPLETE).at("2026-11-05T10:00:00").by("alice").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void given_a_complete_request_with_its_real_complete_row_nothing_is_planned_or_reported() {
            HistoryRow complete = historyRow().id(5).updated("2026-11-04T10:00:00.4").action(ActionRules.COMPLETE)
                .by("alice").state(STATE_COMPLETED).assignee("alice").build();
            HistoryRow tail = terminateRow("alice", "completed", COMPLETION_PROCESS);

            TaskPlan plan = plan(evidence(snapshotOf(tail)).onReplica().rows(baseRow("alice"), complete, tail)
                                     .events(event(COMPLETE).at(T1).by("alice").build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void given_an_assign_request_with_the_real_row_it_wrote_nothing_is_planned_or_reported() {
            HistoryRow claim = historyRow().id(5).updated("2026-11-04T10:00:00.1").action(ActionRules.CLAIM)
                .by("bob").state(STATE_ASSIGNED).assignee("bob").build();
            HistoryRow tail = tailRow("bob");

            TaskPlan plan = plan(evidence(snapshotOf(tail)).onReplica().rows(baseRow(null), claim, tail)
                                     .events(event(ASSIGN).at(T1).by("bob").assignedTo("bob")
                                                 .build()));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void given_a_request_after_the_snapshot_row_that_is_not_the_snapshot_is_reported() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").state(STATE_ASSIGNED)
                .assignee("alice").lastUpdated("2026-11-05T10:00:00").lastUpdatedAction(ActionRules.CLAIM)
                .lastUpdatedBy("alice").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)).events(
                event(CLAIM).at("2026-11-05T12:00:00").by("bob").build()));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).containsExactly(issue("event-after-last-update", "CLAIM",
                                                            "2026-11-05T12:00:00"));
        }
    }

    // ---------------------------------------------------------------- snapshot row and task row sync

    @Nested
    class SnapshotRow {

        private TaskSnapshot snapshotAt(String lastUpdated) {
            return snapshot().created("2026-11-01T09:00:00").lastUpdated(lastUpdated).build();
        }

        private TaskSnapshot snapshotAt(LocalDateTime lastUpdated) {
            return snapshot().created("2026-11-01T09:00:00").lastUpdated(lastUpdated).build();
        }

        @Test
        void given_a_change_made_inside_the_gap_is_planned_and_syncs_the_task_row() {
            TaskSnapshot snapshot = snapshotAt("2026-11-06T12:00:00");

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.syncTaskRow()).isTrue();
            assertThat(plan.onReplica()).isTrue();
        }

        @Test
        void given_a_change_at_the_very_start_of_the_gap_is_inside_it() {
            TaskSnapshot snapshot = snapshotAt(GAP_START);

            TaskPlan plan = plan(evidence(snapshot).onReplica(GAP_START).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isFalse();
        }

        @Test
        void given_a_change_just_before_the_gap_that_the_replica_has_current_is_not_planned() {
            TaskSnapshot snapshot = snapshotAt(GAP_START.minusSeconds(1));

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null)));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void given_a_change_at_the_end_of_the_gap_that_the_replica_has_current_is_not_planned() {
            TaskSnapshot snapshot = snapshotAt(GAP_END);

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null)));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.syncTaskRow()).isFalse();
        }

        @Test
        void given_a_change_after_the_gap_that_never_reached_the_replica_is_planned_once_settled() {
            TaskSnapshot snapshot = snapshotAt("2026-11-11T08:00:00");

            TaskPlan plan = plan(evidence(snapshot).onReplica(TAIL_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void given_a_change_after_the_gap_exactly_one_settle_period_old_counts_as_settled() {
            TaskSnapshot snapshot = snapshotAt(AS_OF.minusHours(1));

            TaskPlan plan = plan(evidence(snapshot).onReplica(TAIL_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void given_a_recent_change_after_the_gap_may_still_be_on_its_way_so_nothing_is_planned() {
            TaskSnapshot snapshot = snapshotAt(AS_OF.minusMinutes(10));

            TaskPlan plan = plan(evidence(snapshot).onReplica(TAIL_TIME).rows(baseRow(null)));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.syncTaskRow()).isFalse();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void given_a_present_task_whose_replica_row_time_is_unknown_counts_as_behind() {
            TaskSnapshot snapshot = snapshotAt("2026-11-11T08:00:00");

            TaskPlan plan = plan(evidence(snapshot).onReplica((LocalDateTime) null).rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void given_a_change_in_the_gap_is_planned_without_a_sync_when_the_replica_task_row_is_current() {
            TaskSnapshot snapshot = snapshotAt("2026-11-06T12:00:00");

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow(null)));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isFalse();
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
        }

        @Test
        void given_a_real_row_with_the_same_time_and_action_means_the_snapshot_row_is_already_there() {
            TaskSnapshot snapshot = snapshotAt("2026-11-06T12:00:00");
            HistoryRow same = historyRow().id(5).updated("2026-11-06T12:00:00").action(ActionRules.ADD_WARNING)
                .by(SYSTEM_WARNING).build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null), same));

            assertThat(plan.rows()).isEmpty();
            assertThat(plan.syncTaskRow()).isFalse();
            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
        }

        @Test
        void given_a_real_row_with_the_same_time_but_another_action_is_not_the_snapshot_row() {
            TaskSnapshot snapshot = snapshotAt("2026-11-06T12:00:00");
            HistoryRow other = historyRow().id(5).updated("2026-11-06T12:00:00").action(ActionRules.CLAIM)
                .by("alice").state(STATE_ASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null), other));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }

        @Test
        void given_a_real_row_with_the_same_action_at_another_time_is_not_the_snapshot_row() {
            TaskSnapshot snapshot = snapshotAt("2026-11-06T12:00:00");
            HistoryRow other = historyRow().id(5).updated("2026-11-06T12:00:01").action(ActionRules.ADD_WARNING)
                .by(SYSTEM_WARNING).build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(null), other));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }
    }

    // ---------------------------------------------------------------- complete before terminate

    @Nested
    class CompleteBeforeTerminate {

        private static final String TERMINATED_AT = "2026-11-06T12:00:00";

        private TaskSnapshot terminatedSnapshot(String assignee, String reason) {
            return snapshot().created("2026-11-01T09:00:00").lastUpdated(TERMINATED_AT)
                .lastUpdatedAction(ActionRules.TERMINATE).lastUpdatedBy(TERMINATE_USER)
                .terminated(reason, COMPLETION_PROCESS).assignee(assignee).build();
        }

        private EvidenceBuilder presentAssignedTo(TaskSnapshot snapshot, String assignee) {
            return evidence(snapshot).onReplica(BASE_TIME).rows(baseRow(assignee));
        }

        @Test
        void given_a_missing_complete_row_is_written_a_minute_before_the_termination() {
            TaskSnapshot snapshot = terminatedSnapshot("alice", "completed");

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice"));

            PlannedRow complete = fromBase().at("2026-11-06T11:59:00").action(ActionRules.COMPLETE)
                .by("alice").state(STATE_COMPLETED).assignee("alice").terminationProcess(COMPLETION_PROCESS)
                .inferred().rule("complete-before-terminate").build();
            assertThat(plan.rows()).containsExactly(complete, expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void the_complete_row_is_the_midpoint_when_a_minute_earlier_would_not_be_after_the_previous_step() {
            TaskSnapshot snapshot = terminatedSnapshot("alice", "completed");

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice").events(
                event(CLAIM).at("2026-11-06T11:59:58").by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action, PlannedRow::updated)
                .containsExactly(
                    tuple(ActionRules.CLAIM, ts("2026-11-06T11:59:58")),
                    tuple(ActionRules.COMPLETE, ts("2026-11-06T11:59:59")),
                    tuple(ActionRules.TERMINATE, ts(TERMINATED_AT)));
        }

        @Test
        void the_complete_row_is_not_written_when_its_time_falls_before_the_missing_period() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-03T14:08:03")
                .lastUpdatedAction(ActionRules.TERMINATE).lastUpdatedBy(TERMINATE_USER)
                .terminated("completed", COMPLETION_PROCESS).assignee("alice").build();

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice"));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
        }

        @Test
        void given_a_terminated_row_without_assignee_leaves_the_completer_unknown() {
            TaskSnapshot snapshot = terminatedSnapshot(null, "completed");

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice"));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).extracting(PlanIssue::issue, PlanIssue::eventKind)
                .containsExactly(tuple("completer-unknown", "COMPLETE"));
        }

        @Test
        void no_complete_row_is_written_when_the_termination_reason_is_not_completed() {
            TaskSnapshot snapshot = terminatedSnapshot("alice", "cancelled");

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice"));

            assertThat(plan.rows()).containsExactly(expectedSnapshotRow(snapshot));
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void no_complete_row_is_written_when_the_task_was_already_completed() {
            TaskSnapshot snapshot = terminatedSnapshot("alice", "completed");

            TaskPlan plan = plan(presentAssignedTo(snapshot, "alice").events(
                event(COMPLETE).at("2026-11-06T11:59:00").by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::action)
                .containsExactly(ActionRules.COMPLETE, ActionRules.TERMINATE);
            assertThat(plan.rows()).extracting(PlannedRow::rule)
                .containsExactly("complete-request", "primary-current-row");
        }

        @Test
        void given_a_real_terminate_row_after_the_gap_start_also_gets_its_missing_complete_row() {
            HistoryRow terminate = historyRow().id(5).updated(TERMINATED_AT).action(ActionRules.TERMINATE)
                .by(TERMINATE_USER).terminated("completed", COMPLETION_PROCESS).assignee("alice").build();
            TaskSnapshot snapshot = terminatedSnapshot("alice", "completed");

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(baseRow("alice"), terminate));

            assertThat(plan.rows()).containsExactly(
                fromBase().at("2026-11-06T11:59:00").action(ActionRules.COMPLETE).by("alice")
                    .state(STATE_COMPLETED).assignee("alice").terminationProcess(COMPLETION_PROCESS).inferred()
                    .rule("complete-before-terminate").build());
            assertThat(plan.syncTaskRow()).isFalse();
        }

        @Test
        void an_absent_task_gets_its_complete_row_even_after_the_gap() {
            TaskSnapshot snapshot = snapshot().lastUpdated("2026-11-11T08:00:00")
                .lastUpdatedAction(ActionRules.TERMINATE).lastUpdatedBy(TERMINATE_USER)
                .terminated("completed", COMPLETION_PROCESS).assignee("alice").build();

            TaskPlan plan = plan(evidence(snapshot));

            assertThat(rowsBeforeSnapshot(plan)).extracting(PlannedRow::action, PlannedRow::updated)
                .containsExactly(
                    tuple(ActionRules.CONFIGURE, ts(CREATED)),
                    tuple(ActionRules.CONFIGURE, ts(CREATED)),
                    tuple(ActionRules.COMPLETE, ts("2026-11-11T07:59:00")));
        }
    }

    // ---------------------------------------------------------------- template

    @Nested
    class Template {

        @Test
        void rows_copy_the_last_real_row_before_the_gap() {
            HistoryRow older = historyRow().id(90).updated("2026-11-02T10:00:00").build();

            HistoryRow tail = tailRow("alice");

            TaskPlan plan = plan(evidence(snapshotOf(tail)).onReplica().rows(older, baseRow(null), tail).events(
                event(CLAIM).at(T1).by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::template, PlannedRow::baseUpdateId)
                .containsExactly(tuple(PlannedRow.Template.BASE, BASE_ID));
        }

        @Test
        void given_a_present_task_whose_only_real_row_is_inside_the_gap_later_rows_copy_from_that_row() {
            HistoryRow first = historyRow().id(7).updated("2026-11-04T08:00:00").build();
            TaskSnapshot snapshot = snapshotOf(first);

            TaskPlan plan = plan(evidence(snapshot).onReplica().rows(first).events(
                event(CLAIM).at(T1).by("alice").build()));

            assertThat(plan.rows()).extracting(PlannedRow::template, PlannedRow::baseUpdateId)
                .containsExactly(tuple(PlannedRow.Template.BASE, 7L));
        }

        @Test
        void an_absent_task_always_uses_the_snapshot_template() {
            TaskSnapshot snapshot = snapshot().state(STATE_ASSIGNED).assignee("alice").build();

            TaskPlan plan = plan(evidence(snapshot).events(event(CLAIM).at("2026-11-05T10:00:00").by("alice")
                                                               .build()));

            assertThat(plan.rows()).extracting(PlannedRow::template, PlannedRow::baseUpdateId)
                .containsOnly(tuple(PlannedRow.Template.SNAPSHOT, null));
        }
    }

    // ---------------------------------------------------------------- status

    @Nested
    class StatusOfPlan {

        @Test
        void nothing_missing_and_no_sync_is_nothing_to_do() {
            TaskPlan plan = plan(presentTask("alice", "alice"));

            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
            assertThat(plan.rows()).isEmpty();
            assertThat(plan.syncTaskRow()).isFalse();
            assertThat(plan.issues()).isEmpty();
            assertThat(plan.detail()).isNull();
            assertThat(plan.taskId()).isEqualTo(TASK_ID);
        }

        @Test
        void issues_alone_do_not_make_a_plan() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(CANCEL).at(T1).build()));

            assertThat(plan.status()).isEqualTo(Status.NOTHING_TO_DO);
            assertThat(plan.issues()).hasSize(1);
        }

        @Test
        void rows_to_insert_make_a_planned_plan() {
            TaskPlan plan = plan(presentTask("alice", "alice").events(
                event(UNCLAIM).at(T1).by("alice").build()));

            assertThat(plan.status()).isEqualTo(Status.PLANNED);
        }
    }

    // ---------------------------------------------------------------- end-to-end stories

    @Nested
    class Stories {

        private final TaskSnapshot terminatedAsCompleted = snapshot().created(CREATED)
            .lastUpdated("2026-11-05T11:00:05").lastUpdatedAction(ActionRules.TERMINATE)
            .lastUpdatedBy(TERMINATE_USER).terminated("completed", COMPLETION_PROCESS).assignee("user-u").build();

        private EvidenceBuilder storyA() {
            return evidence(terminatedAsCompleted).events(
                event(INITIATION).at("2026-11-05T09:00:10").build(),
                event(CLAIM).at("2026-11-05T10:00:00").by("user-u").build(),
                event(COMPLETE).at("2026-11-05T11:00:00").by("user-u").build());
        }

        @Test
        void story_a_absent_task_with_initiation_claim_complete_and_terminate() {
            TaskPlan plan = plan(storyA());

            PlannedRow configure = expectedRow().at("2026-11-05T09:00:10").action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).observed().rule("initiation-request").build();
            PlannedRow claim = expectedRow().at("2026-11-05T10:00:00").action(ActionRules.CLAIM).by("user-u")
                .state(STATE_ASSIGNED).assignee("user-u").observed().rule("claim-request").build();
            PlannedRow complete = expectedRow().at("2026-11-05T11:00:00").action(ActionRules.COMPLETE)
                .by("user-u").state(STATE_COMPLETED).assignee("user-u").terminationProcess(COMPLETION_PROCESS)
                .observed().rule("complete-request").build();
            assertThat(plan.rows()).containsExactly(configure, configure, claim, complete,
                                                    expectedSnapshotRow(terminatedAsCompleted));
            assertThat(plan.rows()).last().extracting(PlannedRow::state, PlannedRow::assignee,
                                                      PlannedRow::updatedBy, PlannedRow::terminationReason)
                .containsExactly(ActionRules.STATE_TERMINATED, "user-u", TERMINATE_USER, "completed");
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.syncTaskRow()).isTrue();
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void story_b_absent_task_whose_claim_request_was_sampled_out_still_shows_the_assignee_on_complete() {
            TaskPlan plan = plan(evidence(terminatedAsCompleted).events(
                event(INITIATION).at("2026-11-05T09:00:10").build(),
                event(COMPLETE).at("2026-11-05T11:00:00").by("user-u").build()));

            PlannedRow configure = expectedRow().at("2026-11-05T09:00:10").action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).observed().rule("initiation-request").build();
            PlannedRow complete = expectedRow().at("2026-11-05T11:00:00").action(ActionRules.COMPLETE)
                .by("user-u").state(STATE_COMPLETED).assignee("user-u").terminationProcess(COMPLETION_PROCESS)
                .observed().rule("complete-request").build();
            assertThat(plan.rows()).containsExactly(configure, configure, complete,
                                                    expectedSnapshotRow(terminatedAsCompleted));
            assertThat(plan.rows()).extracting(PlannedRow::action).doesNotContain(ActionRules.CLAIM);
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void story_c_absent_task_with_nothing_in_app_insights_is_rebuilt_from_rules() {
            TaskPlan plan = plan(evidence(terminatedAsCompleted));

            PlannedRow configure = expectedRow().at(CREATED).action(ActionRules.CONFIGURE)
                .by(SYSTEM_CONFIGURE).state(STATE_UNASSIGNED).inferred().rule("task-created-time").build();
            PlannedRow complete = expectedRow().at("2026-11-05T10:59:05").action(ActionRules.COMPLETE)
                .by("user-u").state(STATE_COMPLETED).assignee("user-u").terminationProcess(COMPLETION_PROCESS)
                .inferred().rule("complete-before-terminate").build();
            assertThat(plan.rows()).containsExactly(configure, configure, complete,
                                                    expectedSnapshotRow(terminatedAsCompleted));
            assertThat(plan.rows()).extracting(PlannedRow::confidence)
                .containsExactly(PlannedRow.Confidence.INFERRED, PlannedRow.Confidence.INFERRED,
                                 PlannedRow.Confidence.INFERRED, PlannedRow.Confidence.EXACT);
            assertThat(plan.syncTaskRow()).isTrue();
        }

        @Test
        void story_d_present_task_unclaimed_and_reclaimed_by_another_user_inside_the_gap() {
            TaskPlan plan = plan(presentTask("user-a", "user-b").events(
                event(UNCLAIM).at(T1).by("user-a").build(),
                event(CLAIM).at(T2).by("user-b").build(),
                event(CLAIM).at("2026-11-10T09:20:00").by("user-c").build(),
                event(COMPLETE).at("2026-11-10T09:25:00").by("user-b").build()));

            PlannedRow unclaim = fromBase().at(T1).action(ActionRules.UNCLAIM)
                .by("user-a").state(STATE_UNASSIGNED).observed().rule("unclaim-request").build();
            PlannedRow claim = fromBase().at(T2).action(ActionRules.CLAIM)
                .by("user-b").state(STATE_ASSIGNED).assignee("user-b").observed().rule("claim-request").build();
            assertThat(plan.rows()).containsExactly(unclaim, claim);
            assertThat(plan.issues()).isEmpty();
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.syncTaskRow()).isFalse();
        }

        @Test
        void story_e_present_task_whose_last_change_was_a_completed_termination_inside_the_gap() {
            TaskSnapshot snapshot = snapshot().created("2026-11-01T09:00:00").lastUpdated("2026-11-06T12:00:00")
                .lastUpdatedAction(ActionRules.TERMINATE).lastUpdatedBy(TERMINATE_USER)
                .terminated("completed", COMPLETION_PROCESS).assignee("user-u").build();

            TaskPlan plan = plan(evidence(snapshot).onReplica(BASE_TIME).rows(baseRow("user-u")).events(
                event(COMPLETE).at("2026-11-06T11:59:58").by("user-u").build()));

            PlannedRow complete = fromBase().at("2026-11-06T11:59:58").action(ActionRules.COMPLETE)
                .by("user-u").state(STATE_COMPLETED).assignee("user-u").terminationProcess(COMPLETION_PROCESS)
                .observed().rule("complete-request").build();
            assertThat(plan.rows()).containsExactly(complete, expectedSnapshotRow(snapshot));
            assertThat(plan.syncTaskRow()).isTrue();
            assertThat(plan.status()).isEqualTo(Status.PLANNED);
            assertThat(plan.issues()).isEmpty();
        }

        @Test
        void story_f_planned_rows_fed_back_as_existing_rows_leave_nothing_to_do() {
            TaskPlan first = plan(storyA());
            List<HistoryRow> replicaRows = IntStream.range(0, first.rows().size())
                .mapToObj(index -> asHistoryRow(first.rows().get(index), index + 1L)).toList();

            TaskPlan second = plan(evidence(terminatedAsCompleted).onReplica(terminatedAsCompleted.lastUpdated())
                                       .rows(replicaRows));

            assertThat(second.status()).isEqualTo(Status.NOTHING_TO_DO);
            assertThat(second.rows()).isEmpty();
            assertThat(second.syncTaskRow()).isFalse();
            assertThat(second.issues()).isEmpty();
        }

        @Test
        void story_f_planned_rows_and_the_same_requests_fed_back_leave_nothing_to_do_and_report_nothing() {
            TaskPlan first = plan(storyA());
            List<HistoryRow> replicaRows = IntStream.range(0, first.rows().size())
                .mapToObj(index -> asHistoryRow(first.rows().get(index), index + 1L)).toList();

            TaskPlan second = plan(storyA().onReplica(terminatedAsCompleted.lastUpdated())
                                       .rows(replicaRows));

            assertThat(second.status()).isEqualTo(Status.NOTHING_TO_DO);
            assertThat(second.rows()).isEmpty();
            assertThat(second.syncTaskRow()).isFalse();
            assertThat(second.issues()).isEmpty();
        }
    }
}
