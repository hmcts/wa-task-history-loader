package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.check.AppInsightsEvidence.ReplicationLog;
import uk.gov.hmcts.reform.wataskhistoryloader.check.AppInsightsEvidence.TaskRequest;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CheckStepTest {

    private static final String CASE = "1700000000000001";
    private static final String CASE_IN_SYNC = "1700000000000002";
    private static final String CASE_WITHOUT_TASKS = "1700000000000003";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime CREATED = GAP_START.minusHours(1);
    private static final LocalDateTime IN_GAP = GAP_START.plusHours(1);
    /** Replication has moved on past the gap. */
    private static final LocalDateTime REPLICA_REACHED = GAP_START.plusHours(4);
    private static final LocalDateTime NOW = LocalDateTime.parse("2026-11-06T00:00:00");

    private static final PrimaryTask SAME = new PrimaryTask("task-same", CASE, "ASSIGNED", null, CREATED, "Claim",
                                                            CREATED);
    private static final PrimaryTask LOST = new PrimaryTask("task-lost", CASE, "TERMINATED", "completed", CREATED,
                                                            "Terminate", IN_GAP);
    private static final PrimaryTask OTHER = new PrimaryTask("task-other", CASE_IN_SYNC, "ASSIGNED", null, CREATED,
                                                             "Claim", CREATED);
    private static final String LOST_LINE = "case " + CASE + " task task-lost: primary TERMINATED (completed), created"
        + " at 2026-11-05T08:00, last changed by Terminate at 2026-11-05T10:00; replica tasks ASSIGNED at"
        + " 2026-11-05T08:00, task_history ASSIGNED at 2026-11-05T08:00, reportable_task ASSIGNED at 2026-11-05T08:00";

    @TempDir
    private Path directory;
    @Mock
    private TaskStateRepository repository;
    @Mock
    private AppInsightsEvidence appInsights;

    private final LogLines log = new LogLines();
    private final LoaderProperties properties = new LoaderProperties();
    private CheckStep step;

    @BeforeEach
    void setUp() throws IOException {
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_START.plusHours(3));
        properties.getCheck().setCaseIdsFile(Files.writeString(
            directory.resolve("cases.csv"), String.join("\n", "Case ID", CASE, CASE_IN_SYNC, CASE_WITHOUT_TASKS)));
        step = new CheckStep(properties, repository, appInsights,
                             Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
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
    void printsHowFarReplicationHasComeTheTasksOfEachCaseEachCauseWithItsTasksAndWhatArrived() {
        primaryAndReplicaDifferOnOneTask();

        step.run();

        assertThat(log.lines()).containsExactly(
            "Checked 3 cases: tasks on the primary 3, in sync 2, not in sync 1",
            "The replication gap is set as 2026-11-05T09:00 to 2026-11-05T12:00",
            "The newest change the replica has of any task was made at 2026-11-05T13:00. It is now 2026-11-06T00:00",
            "== Tasks by case ==",
            "case " + CASE + ": tasks 2, in sync 1, not in sync 1",
            "case " + CASE_IN_SYNC + ": tasks 1, in sync 1, not in sync 0",
            "case " + CASE_WITHOUT_TASKS + ": the primary has no task for it",
            "== IN_SYNC: 2 of 3 tasks. " + Cause.IN_SYNC.explanation() + " ==",
            "== LOST_IN_GAP: 1 of 3 tasks. " + Cause.LOST_IN_GAP.explanation() + " ==",
            "The changes missing on the replica were made from 2026-11-05T10:00 to 2026-11-05T10:00",
            LOST_LINE,
            "== Each task's last change in the order the primary made them: what reached the replica and what did"
                + " not. The replica numbers its history rows as it writes them, so a row with a higher number than"
                + " a later run's was written late ==",
            "arrived: changes 3, made from 2026-11-05T08:00 to 2026-11-05T08:00, history rows 7 to 7",
            "MISSING: changes 1, made from 2026-11-05T10:00 to 2026-11-05T10:00",
            "App Insights was not asked: no App Insights resource is named. Set APP_INSIGHTS_APP_ID and"
                + " APP_INSIGHTS_BEARER_TOKEN, as for EXTRACT, to see what Task Management did.");
    }

    @Test
    void asksAppInsightsWhatTheReplicaMissedOfTheTasksNotInSyncAndWhatWasLoggedAboutReplicationSince() {
        primaryAndReplicaDifferOnOneTask();
        // From the last change the replica has of the task to a minute after the primary's last change.
        LocalDateTime from = CREATED;
        LocalDateTime to = IN_GAP.plusMinutes(1);
        when(appInsights.isConfigured()).thenReturn(true);
        when(appInsights.taskRequests(Set.of("task-lost"), from, to)).thenReturn(List.of(
            new TaskRequest("task-lost", CREATED.minusSeconds(1), "POST /task/{task-id}/claim", "204"),
            new TaskRequest("task-lost", IN_GAP.minusSeconds(2), "POST /task/{task-id}/complete", "204"),
            new TaskRequest("task-lost", IN_GAP.minusSeconds(1), "DELETE /task/{task-id}", "204"),
            new TaskRequest("task-unknown", IN_GAP, "POST /task/{task-id}/cancel", "204")));
        // From the last change the replica has until now: what ended a fault is logged after it.
        when(appInsights.replicationLog(from, NOW)).thenReturn(List.of(
            new ReplicationLog(GAP_START.plusSeconds(20), IN_GAP, 240,
                               "TASK_REPLICATION_ERROR: Task replication not found")));

        step.run();

        assertThat(log.lines()).endsWith(
            "== App Insights: what Task Management did to these tasks after the last change the replica has of them"
                + " (it keeps a sample, so a request can be missing) ==",
            "task task-lost: 2026-11-05T09:59:58 POST /task/{task-id}/complete, answered HTTP 204",
            "task task-lost: 2026-11-05T09:59:59 DELETE /task/{task-id}, answered HTTP 204",
            "== App Insights: what Task Management logged about replication from 2026-11-05T08:00 to"
                + " 2026-11-06T00:00: how often its check was asked for, and its faults by day."
                + " TASK_REPLICATION_ERROR: one of the five tasks changed last was not on the replica 20 seconds"
                + " later ==",
            "2026-11-05T09:00:20 to 2026-11-05T10:00: 240 x TASK_REPLICATION_ERROR: Task replication not found");
    }

    @Test
    void saysSoWhenAppInsightsHasNothing() {
        primaryAndReplicaDifferOnOneTask();
        when(appInsights.isConfigured()).thenReturn(true);

        step.run();

        assertThat(log.lines()).filteredOn("(none)"::equals).hasSize(2);
    }

    @Test
    void leavesAppInsightsAloneWhenEveryTaskIsInSync() {
        when(repository.primaryTasks(List.of(CASE, CASE_IN_SYNC, CASE_WITHOUT_TASKS))).thenReturn(List.of(SAME));
        when(repository.newestReplicaChange()).thenReturn(REPLICA_REACHED);
        when(repository.replicaTasks(List.of("task-same"))).thenReturn(Map.of("task-same", sameOnReplica("task-same")));

        step.run();

        assertThat(log.lines()).first()
            .isEqualTo("Checked 3 cases: tasks on the primary 1, in sync 1, not in sync 0");
        verifyNoInteractions(appInsights);
    }

    @Test
    void needsTheFileOfCaseIds() {
        properties.getCheck().setCaseIdsFile(null);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.check.case-ids-file is required");

        verifyNoInteractions(repository, appInsights);
    }

    @Test
    void needsTheGap() {
        properties.setGapEnd(null);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-end");

        verifyNoInteractions(repository, appInsights);
    }

    private void primaryAndReplicaDifferOnOneTask() {
        when(repository.primaryTasks(List.of(CASE, CASE_IN_SYNC, CASE_WITHOUT_TASKS)))
            .thenReturn(List.of(SAME, LOST, OTHER));
        when(repository.newestReplicaChange()).thenReturn(REPLICA_REACHED);
        when(repository.replicaTasks(List.of("task-same", "task-lost", "task-other"))).thenReturn(Map.of(
            "task-same", sameOnReplica("task-same"),
            "task-lost", sameOnReplica("task-lost"),
            "task-other", sameOnReplica("task-other")));
    }

    /** The replica has every task as it was when it was claimed. */
    private static ReplicaTask sameOnReplica(String taskId) {
        return new ReplicaTask(taskId, "ASSIGNED", CREATED, "ASSIGNED", CREATED, 7L, "ASSIGNED", CREATED);
    }
}
