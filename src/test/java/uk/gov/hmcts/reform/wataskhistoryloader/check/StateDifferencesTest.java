package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class StateDifferencesTest {

    private static final LocalDateTime CHANGED = LocalDateTime.parse("2026-11-05T10:00:00");

    private final StateDifferences differences = new StateDifferences("replica");

    @Test
    void startsWithNoTask() {
        assertThat(differences.tasks()).isZero();
        assertThat(differences.taskIds()).isEmpty();
        assertThat(differences.lines()).isEmpty();
    }

    @Test
    void saysForEachPairOfStatesHowManyTasksHaveItTheMostFirst() {
        add("task-1", "COMPLETED", "ASSIGNED");
        add("task-2", "CANCELLED", "UNASSIGNED");
        add("task-3", "COMPLETED", "ASSIGNED");

        assertThat(differences.tasks()).isEqualTo(3);
        assertThat(differences.taskIds()).containsExactlyInAnyOrder("task-1", "task-2", "task-3");
        assertThat(differences.lines()).containsExactly(
            "Not in sync: 2 COMPLETED on the primary, ASSIGNED on the replica. For example: task-1, task-3",
            "Not in sync: 1 CANCELLED on the primary, UNASSIGNED on the replica. For example: task-2");
    }

    @Test
    void saysWhereTheReplicaHasNoReportRecord() {
        add("task-1", "COMPLETED", null);

        assertThat(differences.lines()).containsExactly(
            "Not in sync: 1 COMPLETED on the primary, no report record on the replica. For example: task-1");
    }

    @Test
    void namesOnlyTheFirstTasksOfAPairOfStates() {
        List<String> taskIds = IntStream.rangeClosed(1, StateDifferences.EXAMPLES + 2)
            .mapToObj("task-%02d"::formatted)
            .toList();
        taskIds.forEach(taskId -> add(taskId, "COMPLETED", "ASSIGNED"));

        assertThat(differences.lines()).containsExactly(
            "Not in sync: 12 COMPLETED on the primary, ASSIGNED on the replica. For example: "
                + String.join(", ", taskIds.subList(0, StateDifferences.EXAMPLES)));
    }

    private void add(String taskId, String primaryState, String replicaState) {
        differences.add(new PrimaryTask(taskId, primaryState, CHANGED),
                        new ReplicaTask(taskId, replicaState, replicaState == null ? null : CHANGED.minusHours(1)));
    }
}
