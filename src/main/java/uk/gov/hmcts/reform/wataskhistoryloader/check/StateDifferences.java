package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The tasks a replica does not show in the primary's state, kept by the two final states: the one the primary
 * has and the one the replica shows instead.
 */
final class StateDifferences {

    /** How many task ids are named with a pair of states, to look into it. */
    static final int EXAMPLES = 10;

    private final String replica;
    private final Map<String, List<String>> taskIdsByStates = new TreeMap<>();

    /**
     * The differences found on one replica.
     *
     * @param replica what that replica is called in the log
     */
    StateDifferences(String replica) {
        this.replica = replica;
    }

    void add(PrimaryTask primary, ReplicaTask onReplica) {
        String shown = onReplica.state() == null ? "no report record" : onReplica.state();
        String states = "%s on the primary, %s on the %s".formatted(primary.state(), shown, replica);
        taskIdsByStates.computeIfAbsent(states, none -> new ArrayList<>()).add(primary.taskId());
    }

    int tasks() {
        return taskIdsByStates.values().stream().mapToInt(List::size).sum();
    }

    List<String> taskIds() {
        return taskIdsByStates.values().stream().flatMap(Collection::stream).toList();
    }

    /**
     * One line for each pair of states, with the number of tasks and the ids of the first of them. The pair
     * most tasks have comes first.
     */
    List<String> lines() {
        return taskIdsByStates.entrySet().stream()
            .sorted(Comparator.comparingInt((Map.Entry<String, List<String>> states) -> -states.getValue().size()))
            .map(states -> line(states.getKey(), states.getValue()))
            .toList();
    }

    private static String line(String states, List<String> taskIds) {
        return "Not in sync: %d %s. For example: %s".formatted(
            taskIds.size(), states, String.join(", ", taskIds.subList(0, Math.min(EXAMPLES, taskIds.size()))));
    }
}
