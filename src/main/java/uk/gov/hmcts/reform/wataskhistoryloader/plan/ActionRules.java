package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.util.Optional;
import java.util.Set;

/**
 * The history action names Task Management writes, and its rule for naming an assign request.
 *
 * <p>The rule mirrors {@code TaskActionAttributesBuilder.buildTaskActionAttributeForAssign} in
 * wa-task-management-api, so a rebuilt row carries the action the lost row carried.
 */
public final class ActionRules {

    public static final String CONFIGURE = "Configure";
    public static final String AUTO_ASSIGN = "AutoAssign";
    public static final String AUTO_UNASSIGN = "AutoUnassign";
    public static final String AUTO_UNASSIGN_ASSIGN = "AutoUnassignAssign";
    public static final String CLAIM = "Claim";
    public static final String UNCLAIM = "Unclaim";
    public static final String ASSIGN = "Assign";
    public static final String UNASSIGN = "Unassign";
    public static final String UNASSIGN_ASSIGN = "UnassignAssign";
    public static final String UNASSIGN_CLAIM = "UnassignClaim";
    public static final String UNCLAIM_ASSIGN = "UnclaimAssign";
    public static final String COMPLETE = "Complete";
    public static final String CANCEL = "Cancel";
    public static final String TERMINATE = "Terminate";
    public static final String ADD_WARNING = "AddWarning";
    public static final String MARK_FOR_RECONFIGURE = "MarkForReconfigure";

    public static final String STATE_UNASSIGNED = "UNASSIGNED";
    public static final String STATE_ASSIGNED = "ASSIGNED";
    public static final String STATE_COMPLETED = "COMPLETED";
    public static final String STATE_CANCELLED = "CANCELLED";
    public static final String STATE_TERMINATED = "TERMINATED";

    private static final Set<String> ASSIGNMENT_ACTIONS = Set.of(
        AUTO_ASSIGN, AUTO_UNASSIGN, AUTO_UNASSIGN_ASSIGN, CLAIM, UNCLAIM, ASSIGN, UNASSIGN,
        UNASSIGN_ASSIGN, UNASSIGN_CLAIM, UNCLAIM_ASSIGN);

    /**
     * A reconfiguration ends by re-running auto-assignment, so its row is named after what that changed, as
     * in {@code TaskActionAttributesBuilder.buildTaskActionAttribute}; it is Configure only when the assignee
     * stays.
     */
    private static final Set<String> RECONFIGURATION_ACTIONS =
        Set.of(CONFIGURE, AUTO_ASSIGN, AUTO_UNASSIGN, AUTO_UNASSIGN_ASSIGN);

    private static final Set<String> ASSIGN_REQUEST_ACTIONS = Set.of(
        ASSIGN, CLAIM, UNASSIGN, UNCLAIM, UNASSIGN_ASSIGN, UNASSIGN_CLAIM, UNCLAIM_ASSIGN);

    private static final Set<String> CLOSED_STATES = Set.of(STATE_COMPLETED, STATE_CANCELLED, STATE_TERMINATED);

    private ActionRules() {
    }

    /**
     * Names the action an assign request wrote.
     *
     * @param assigner    the user who made the request
     * @param newAssignee the user the task was given to; null when the request took the task off its assignee
     * @param oldAssignee the assignee before the request; null when the task was unassigned
     * @return the action, or empty when Task Management would have changed nothing
     */
    public static Optional<String> forAssign(String assigner, String newAssignee, String oldAssignee) {
        if (oldAssignee == null && newAssignee == null) {
            return Optional.empty();
        }
        if (oldAssignee == null) {
            return Optional.of(newAssignee.equals(assigner) ? CLAIM : ASSIGN);
        }
        if (newAssignee == null) {
            return Optional.of(oldAssignee.equals(assigner) ? UNCLAIM : UNASSIGN);
        }
        if (oldAssignee.equals(newAssignee)) {
            return Optional.empty();
        }
        if (newAssignee.equals(assigner)) {
            return Optional.of(UNASSIGN_CLAIM);
        }
        return Optional.of(oldAssignee.equals(assigner) ? UNCLAIM_ASSIGN : UNASSIGN_ASSIGN);
    }

    /**
     * Whether a row with this action can have changed who the task is assigned to.
     */
    public static boolean changesAssignee(String action) {
        return action != null && ASSIGNMENT_ACTIONS.contains(action);
    }

    /**
     * Whether the action is one of the two a task's history starts with.
     */
    public static boolean startsHistory(String action) {
        return CONFIGURE.equals(action) || AUTO_ASSIGN.equals(action);
    }

    /**
     * Whether a task in this state no longer accepts user actions.
     */
    public static boolean isClosed(String state) {
        return state != null && CLOSED_STATES.contains(state);
    }

    /**
     * The history actions a request of this kind can have written. An assign request and a reconfiguration
     * are named after what they changed, so they have several.
     */
    public static Set<String> actionsWrittenBy(TelemetryKind kind) {
        return switch (kind) {
            case INITIATION -> Set.of(CONFIGURE, AUTO_ASSIGN);
            case CLAIM -> Set.of(CLAIM);
            case UNCLAIM -> Set.of(UNCLAIM);
            case ASSIGN -> ASSIGN_REQUEST_ACTIONS;
            case COMPLETE -> Set.of(COMPLETE);
            case CANCEL -> Set.of(CANCEL);
            case WARNING -> Set.of(ADD_WARNING);
            case MARK_RECONFIGURE -> Set.of(MARK_FOR_RECONFIGURE);
            case RECONFIGURE -> RECONFIGURATION_ACTIONS;
        };
    }

    public static boolean isCompletedTermination(String state, String terminationReason) {
        return STATE_TERMINATED.equals(state) && "completed".equals(terminationReason);
    }
}
