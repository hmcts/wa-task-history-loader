package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import uk.gov.hmcts.reform.wataskhistoryloader.Application;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;
import uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.Change;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.SYSTEM_USER;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.appliedInTrial;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.lost;
import static uk.gov.hmcts.reform.wataskhistoryloader.support.TaskChanges.replicated;

/**
 * CHECK against a primary, a replica and a local replica that differ in every way it tells apart.
 */
@SpringBootTest(classes = Application.class)
class CheckIntegrationTest {

    private static final String SCHEMA = "check_it";
    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime CREATED = at("08:00:00");
    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final List<String> TASK_TABLES =
        List.of("tasks", "task_history", "reportable_task", "task_assignments");

    @Autowired
    private LoaderProperties properties;
    @Autowired
    private WorkSchema workSchema;
    @Autowired
    private CheckStep checkStep;

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();
    private LogLines log;

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        ReplicaDatabase.connect(registry, SCHEMA);
    }

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        workSchema.create();
        properties.setGapStart(GAP_START);
        properties.getCheck().setLocalReplica(false);
        // Not before the application has started: starting it sets logging up afresh.
        log = new LogLines();
    }

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void countsTheTasksChangedSinceTheGapStartedThatTheReplicaDoesNotShowInThePrimarysState() {
        // Not changed since the gap started, so not looked at, although the replica never received it.
        lost(configured("unchanged-since-the-gap-started"));

        replicated(configured("in-sync"));
        replicated(change("in-sync", "COMPLETED", "Complete", at("12:30:00")));

        // Completed during the gap: the replica still shows it assigned.
        replicated(configured("completed-in-gap"));
        replicated(claimed("completed-in-gap"));
        lost(change("completed-in-gap", "COMPLETED", "Complete", at("10:00:00")));

        // Created during the gap: the replica never had it, so there is no report record of it.
        lost(Change.of("created-in-gap", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER,
                       at("10:00:09")));

        // The replica's tasks row is up to date, but its report record was not rebuilt.
        replicated(configured("report-record-stale"));
        replicated(change("report-record-stale", "COMPLETED", "Complete", at("09:40:00")));
        replica.update("""
            update cft_task_db.reportable_task set state = 'UNASSIGNED' where task_id = 'report-record-stale'""");

        // The replica's tasks row is up to date, but the task has no report record.
        replicated(configured("no-report-record"));
        replicated(change("no-report-record", "COMPLETED", "Complete", at("09:40:00")));
        replica.update("delete from cft_task_db.reportable_task where task_id = 'no-report-record'");
        final List<String> replicaBefore = everyRow(replica);

        checkStep.run();

        assertThat(log.lines()).containsExactly(
            "The primary has changed 5 tasks since the gap started at 2026-11-05T09:00. Comparing their state with"
                + " the replica's",
            "Tasks whose state is not in sync on the replica: 4 of 5",
            "Not in sync: 1 COMPLETED on the primary, ASSIGNED on the replica. For example: completed-in-gap",
            "Not in sync: 1 COMPLETED on the primary, UNASSIGNED on the replica. For example: report-record-stale",
            "Not in sync: 1 COMPLETED on the primary, no report record on the replica."
                + " For example: no-report-record",
            "Not in sync: 1 UNASSIGNED on the primary, no report record on the replica."
                + " For example: created-in-gap");
        assertThat(everyRow(replica)).isEqualTo(replicaBefore);
    }

    @Test
    void afterATrialSaysHowManyOfTheTasksNotInSyncTheLocalReplicaShowsInThePrimarysStateAndWhyNotTheOthers() {
        properties.getCheck().setLocalReplica(true);

        replicated(configured("in-sync"));
        replicated(change("in-sync", "COMPLETED", "Complete", at("12:30:00")));

        // The trial brought this one up to date on the local replica.
        replicated(configured("applied-in-trial"));
        lost(change("applied-in-trial", "COMPLETED", "Complete", at("10:00:00")));
        appliedInTrial(configured("applied-in-trial"));
        appliedInTrial(change("applied-in-trial", "COMPLETED", "Complete", at("10:00:00")));

        // The trial copied this one to the local replica and left it as the replica has it: PLAN could not
        // resolve it.
        replicated(configured("left-behind-in-trial"));
        lost(change("left-behind-in-trial", "CANCELLED", "Cancel", at("10:30:00")));
        appliedInTrial(configured("left-behind-in-trial"));
        work.update("insert into " + SCHEMA + ".primary_task (task_id, data) values ('left-behind-in-trial', '{}')");
        work.update("insert into " + SCHEMA + ".task_plan (task_id, on_replica, status, planned_rows, detail)"
                        + " values ('left-behind-in-trial', true, 'UNRESOLVED', 0, 'auto-assignee-unknown')");

        // The trial has not touched this one: the local replica does not have it, and neither does the snapshot.
        lost(Change.of("not-in-trial", at("10:00:00"), "UNASSIGNED", null, "Configure", SYSTEM_USER,
                       at("10:00:09")));

        checkStep.run();

        assertThat(log.lines()).containsExactly(
            "The primary has changed 4 tasks since the gap started at 2026-11-05T09:00. Comparing their state with"
                + " the replica's",
            "Tasks whose state is not in sync on the replica: 3 of 4",
            // applied-in-trial is not listed: the local replica shows it in the primary's state.
            "After the trial APPLY, in sync on the local replica: 1 of those 3. Still not in sync: 2",
            "Not in sync: 1 CANCELLED on the primary, UNASSIGNED on the local replica."
                + " For example: left-behind-in-trial",
            "Not in sync: 1 UNASSIGNED on the primary, no report record on the local replica."
                + " For example: not-in-trial",
            "Still not in sync: 1 left UNRESOLVED by PLAN: auto-assignee-unknown. For example: left-behind-in-trial",
            "Still not in sync: 1 not in the snapshot. For example: not-in-trial");
    }

    private static Change configured(String taskId) {
        return Change.of(taskId, CREATED, "UNASSIGNED", null, "Configure", SYSTEM_USER, at("08:00:10"));
    }

    private static Change claimed(String taskId) {
        return change(taskId, "ASSIGNED", "Claim", at("08:30:00"));
    }

    private static Change change(String taskId, String state, String action, LocalDateTime at) {
        return Change.of(taskId, CREATED, state, ALICE, action, ALICE, at);
    }

    private static LocalDateTime at(String time) {
        return LocalDateTime.parse("2026-11-05T" + time);
    }

    private static List<String> everyRow(JdbcTemplate jdbc) {
        return TASK_TABLES.stream()
            .flatMap(table -> jdbc.queryForList(
                "select '%1$s ' || to_jsonb(r)::text from cft_task_db.%1$s r order by 1".formatted(table),
                String.class).stream())
            .toList();
    }
}
