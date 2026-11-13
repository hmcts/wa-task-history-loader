package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ActionRulesTest {

    /**
     * Columns: old assignee, assigner, new assignee, expected action. NONE stands for null (nobody) in the first
     * three columns and for "Task Management changes nothing" in the last.
     */
    @ParameterizedTest(name = "old={0} assigner={1} new={2} -> {3}")
    @CsvSource(value = {
        "NONE, alice, alice, Claim",
        "NONE, alice, bob, Assign",
        "alice, alice, NONE, Unclaim",
        "alice, bob, NONE, Unassign",
        "alice, bob, bob, UnassignClaim",
        "alice, alice, bob, UnclaimAssign",
        "alice, carol, bob, UnassignAssign",
        "alice, carol, carol, UnassignClaim",
        "alice, carol, alice, NONE",
        "alice, alice, alice, NONE",
        "NONE, alice, NONE, NONE",
        "NONE, NONE, NONE, NONE"
    }, nullValues = "NONE")
    void names_the_action_the_way_task_management_does(String oldAssignee, String assigner, String newAssignee,
                                                       String expectedAction) {
        assertThat(ActionRules.forAssign(assigner, newAssignee, oldAssignee))
            .isEqualTo(Optional.ofNullable(expectedAction));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "AutoAssign", "AutoUnassign", "AutoUnassignAssign", "Claim", "Unclaim", "Assign", "Unassign",
        "UnassignAssign", "UnassignClaim", "UnclaimAssign"
    })
    void actions_that_can_change_the_assignee(String action) {
        assertThat(ActionRules.changesAssignee(action)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Configure", "Complete", "Cancel", "Terminate", "AddWarning", "MarkForReconfigure"})
    void actions_that_leave_the_assignee_alone(String action) {
        assertThat(ActionRules.changesAssignee(action)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Configure", "AutoAssign"})
    void history_starts_with_configure_or_auto_assign(String action) {
        assertThat(ActionRules.startsHistory(action)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Claim", "Complete", "Terminate", "AddWarning", "configure"})
    void other_actions_do_not_start_history(String action) {
        assertThat(ActionRules.startsHistory(action)).isFalse();
    }

    @Test
    void given_a_missing_action_does_not_start_history() {
        assertThat(ActionRules.startsHistory(null)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "CANCELLED", "TERMINATED"})
    void completed_cancelled_and_terminated_tasks_are_closed(String state) {
        assertThat(ActionRules.isClosed(state)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNASSIGNED", "ASSIGNED", "PENDING_AUTO_ASSIGN", "UNCONFIGURED"})
    void open_tasks_are_not_closed(String state) {
        assertThat(ActionRules.isClosed(state)).isFalse();
    }

    @Test
    void given_a_terminated_task_with_reason_completed_is_a_completed_termination() {
        assertThat(ActionRules.isCompletedTermination("TERMINATED", "completed")).isTrue();
    }

    @ParameterizedTest
    @CsvSource(value = {
        "TERMINATED, cancelled",
        "TERMINATED, deleted",
        "TERMINATED, NONE",
        "COMPLETED, completed",
        "ASSIGNED, completed",
        "NONE, completed"
    }, nullValues = "NONE")
    void other_terminations_are_not_completed_terminations(String state, String reason) {
        assertThat(ActionRules.isCompletedTermination(state, reason)).isFalse();
    }
}
