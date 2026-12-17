package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.check.UnsyncedReasons.Reason;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CheckStepTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime CLAIMED = GAP_START.minusHours(1);
    private static final LocalDateTime COMPLETED = GAP_START.plusHours(1);

    private static final PrimaryTask SAME = new PrimaryTask("task-1-same", "COMPLETED", COMPLETED);
    private static final PrimaryTask BEHIND = new PrimaryTask("task-2-behind", "COMPLETED", COMPLETED);
    private static final PrimaryTask MISSING = new PrimaryTask("task-3-missing", "COMPLETED", COMPLETED);

    private static final String FOUND = "The primary has changed 3 tasks since the gap started at 2026-11-05T09:00."
        + " Comparing their state with the replica's";
    private static final String UNSYNCED = "Tasks whose state is not in sync on the replica: 2 of 3";
    private static final String BEHIND_ON_REPLICA =
        "Not in sync: 1 COMPLETED on the primary, ASSIGNED on the replica. For example: task-2-behind";
    private static final String MISSING_ON_REPLICA =
        "Not in sync: 1 COMPLETED on the primary, no report record on the replica. For example: task-3-missing";

    @Mock
    private TaskStateRepository repository;
    @Mock
    private UnsyncedReasons reasons;

    private final LogLines log = new LogLines();
    private final LoaderProperties properties = new LoaderProperties();
    private CheckStep step;

    @BeforeEach
    void setUp() {
        properties.setGapStart(GAP_START);
        step = new CheckStep(properties, repository, reasons);
    }

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void runsTheCheckCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.CHECK);
    }

    @Test
    void countsTheTasksTheReplicaDoesNotShowInThePrimarysState() {
        primaryAndReplicaDifferOnTwoTasks();

        step.run();

        assertThat(log.lines()).containsExactly(FOUND, UNSYNCED, BEHIND_ON_REPLICA, MISSING_ON_REPLICA);
        verify(repository, never()).localReplicaTasks(any());
        verifyNoInteractions(reasons);
    }

    @Test
    void afterATrialSaysHowManyOfThoseTasksTheLocalReplicaShowsInThePrimarysStateAndWhyNotTheOthers() {
        properties.getCheck().setLocalReplica(true);
        primaryAndReplicaDifferOnTwoTasks();
        // Only the tasks that are not in sync on the replica are looked up, page by page.
        when(repository.localReplicaTasks(List.of("task-2-behind")))
            .thenReturn(Map.of("task-2-behind", completed("task-2-behind")));
        when(repository.localReplicaTasks(List.of("task-3-missing")))
            .thenReturn(Map.of("task-3-missing", noReportRecord("task-3-missing")));
        when(reasons.of(List.of("task-3-missing")))
            .thenReturn(List.of(new Reason("left UNRESOLVED by PLAN: auto-assignee-unknown", 1, "task-3-missing")));

        step.run();

        // The task the local replica shows in the primary's state is fine, so it is not listed.
        assertThat(log.lines()).containsExactly(
            FOUND, UNSYNCED,
            "After the trial APPLY, in sync on the local replica: 1 of those 2. Still not in sync: 1",
            "Not in sync: 1 COMPLETED on the primary, no report record on the local replica."
                + " For example: task-3-missing",
            "Still not in sync: 1 left UNRESOLVED by PLAN: auto-assignee-unknown. For example: task-3-missing");
    }

    @Test
    void needsTheGapStart() {
        properties.setGapStart(null);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-start is required");

        verifyNoInteractions(repository, reasons);
    }

    /**
     * Two pages: the replica's report records show the first task as the primary has it and the second as it
     * was, and there is none of the third.
     */
    private void primaryAndReplicaDifferOnTwoTasks() {
        when(repository.copyPrimaryTasksChangedSince(GAP_START)).thenReturn(3L);
        when(repository.nextPrimaryTasks("")).thenReturn(List.of(SAME, BEHIND));
        when(repository.nextPrimaryTasks("task-2-behind")).thenReturn(List.of(MISSING));
        when(repository.nextPrimaryTasks("task-3-missing")).thenReturn(List.of());
        when(repository.replicaTasks(List.of("task-1-same", "task-2-behind"))).thenReturn(Map.of(
            "task-1-same", completed("task-1-same"),
            "task-2-behind", new ReplicaTask("task-2-behind", "ASSIGNED", CLAIMED)));
        when(repository.replicaTasks(List.of("task-3-missing")))
            .thenReturn(Map.of("task-3-missing", noReportRecord("task-3-missing")));
    }

    private static ReplicaTask completed(String taskId) {
        return new ReplicaTask(taskId, "COMPLETED", COMPLETED);
    }

    private static ReplicaTask noReportRecord(String taskId) {
        return new ReplicaTask(taskId, null, null);
    }
}
