package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.check.UnsyncedReasons.Reason;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reasons against a work area in which SNAPSHOT, PLAN and APPLY have left every kind of record.
 */
@SpringBootTest(classes = Application.class)
class UnsyncedReasonsIntegrationTest {

    private static final String SCHEMA = "unsynced_reasons_it";
    private static final LocalDateTime SNAPSHOT = LocalDateTime.parse("2026-11-20T09:00:00");

    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private UnsyncedReasons reasons;

    private final JdbcTemplate work = ReplicaDatabase.workJdbc();

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
    }

    @Test
    void givesEachTaskTheFirstReasonThatHoldsForIt() {
        checked("a-not-in-snapshot-1", SNAPSHOT);
        checked("a-not-in-snapshot-2", SNAPSHOT);
        inSnapshot("b-not-planned");
        planned("c-unresolved", "UNRESOLVED", "auto-assignee-unknown");
        planned("d-deferred", "DEFERRED", "changed-since-snapshot");
        planned("e-failed", "PLANNED", null);
        failed("e-failed", "APPLY", "an earlier failure", SNAPSHOT.plusHours(1));
        failed("e-failed", "APPLY", "the history does not start with a creation row", SNAPSHOT.plusHours(2));
        failed("e-failed", "ROLLBACK", "a rollback failure", SNAPSHOT.plusHours(3));
        planned("f-not-applied", "PLANNED", null);
        // A rollback failed on it, which says nothing about why it was not applied.
        failed("f-not-applied", "ROLLBACK", "a rollback failure", SNAPSHOT.plusHours(3));
        planned("g-changed-since", "APPLIED", null);
        work.update("update " + SCHEMA + ".primary_task_state set last_updated = ? where task_id = ?",
                    Timestamp.valueOf(SNAPSHOT.plusDays(1)), "g-changed-since");
        planned("h-nothing-to-do", "NOTHING_TO_DO", null);
        planned("i-applied", "APPLIED", null);

        assertThat(reasons.of(List.of(
            "a-not-in-snapshot-1", "a-not-in-snapshot-2", "b-not-planned", "c-unresolved", "d-deferred", "e-failed",
            "f-not-applied", "g-changed-since", "h-nothing-to-do", "i-applied")))
            .containsExactly(
                new Reason("not in the snapshot", 2, "a-not-in-snapshot-1, a-not-in-snapshot-2"),
                new Reason("applied, and still not in sync", 1, "i-applied"),
                new Reason("changed on the primary since the snapshot", 1, "g-changed-since"),
                new Reason("deferred by APPLY: changed on the primary after the snapshot", 1, "d-deferred"),
                new Reason("failed in APPLY: the history does not start with a creation row", 1, "e-failed"),
                new Reason("in the snapshot, but not planned", 1, "b-not-planned"),
                new Reason("left UNRESOLVED by PLAN: auto-assignee-unknown", 1, "c-unresolved"),
                new Reason("planned, but not applied", 1, "f-not-applied"),
                new Reason("with nothing to add, according to PLAN", 1, "h-nothing-to-do"));
    }

    @Test
    void namesOnlyTheFirstTasksOfAReason() {
        List<String> taskIds = IntStream.rangeClosed(1, UnsyncedReasons.EXAMPLES + 2)
            .mapToObj("task-%02d"::formatted)
            .toList();

        assertThat(reasons.of(taskIds)).containsExactly(new Reason(
            "not in the snapshot", UnsyncedReasons.EXAMPLES + 2,
            String.join(", ", taskIds.subList(0, UnsyncedReasons.EXAMPLES))));
    }

    @Test
    void hasNoReasonsWhereNoTaskIsLeft() {
        assertThat(reasons.of(List.of())).isEmpty();
    }

    /**
     * A task as CHECK keeps it: with the time of its last change on the primary.
     */
    private void checked(String taskId, LocalDateTime lastUpdated) {
        work.update("insert into " + SCHEMA + ".primary_task_state (task_id, state, last_updated)"
                        + " values (?, 'COMPLETED', ?)", taskId, Timestamp.valueOf(lastUpdated));
    }

    /**
     * A task SNAPSHOT read, which the primary has not changed since.
     */
    private void inSnapshot(String taskId) {
        checked(taskId, SNAPSHOT);
        work.update("insert into " + SCHEMA + ".primary_task (task_id, data)"
                        + " values (?, jsonb_build_object('last_updated_timestamp', cast(? as timestamp)))",
                    taskId, Timestamp.valueOf(SNAPSHOT));
    }

    private void planned(String taskId, String status, String detail) {
        inSnapshot(taskId);
        work.update("insert into " + SCHEMA + ".task_plan (task_id, on_replica, status, planned_rows, detail)"
                        + " values (?, true, ?, 1, ?)", taskId, status, detail);
    }

    private void failed(String taskId, String step, String message, LocalDateTime at) {
        work.update("insert into " + SCHEMA + ".apply_failure (task_id, failed_at, step, message)"
                        + " values (?, ?, ?, ?)", taskId, Timestamp.valueOf(at), step, message);
    }
}
