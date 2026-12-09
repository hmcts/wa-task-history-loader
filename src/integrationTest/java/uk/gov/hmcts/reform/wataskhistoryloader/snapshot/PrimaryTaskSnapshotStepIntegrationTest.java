package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class PrimaryTaskSnapshotStepIntegrationTest {

    private static final String SCHEMA = "snapshot_it";
    private static final String CLOCK = "select (now() at time zone 'utc')::timestamp";
    private static final LocalDateTime GAP_START = LocalDateTime.of(2026, 11, 3, 14, 8, 0);
    private static final LocalDateTime GAP_END = LocalDateTime.of(2026, 11, 4, 9, 0, 0);
    private static final LocalDateTime AS_OF = LocalDateTime.of(2026, 11, 5, 12, 0, 0);
    private static final LocalDateTime LONG_AGO = LocalDateTime.of(2026, 10, 1, 8, 0, 0);
    private static final String AWKWARD_TEXT =
        "tab\there\nnew line\r\nback\\slash \\N literal 'single' \"double\" café 日本語 😀";

    private final JdbcTemplate replica = ReplicaDatabase.replicaJdbc();
    private final JdbcTemplate primary = ReplicaDatabase.primaryJdbc();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();
    private LoaderProperties properties;
    private SettingRepository settings;
    private PrimaryTaskSnapshotStep step;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        properties = new LoaderProperties();
        properties.setWorkSchema(SCHEMA);
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        step = stepUsing(ReplicaDatabase.primary());
    }

    @AfterEach
    void restorePrimaryTable() {
        primary.execute("truncate cft_task_db.tasks");
        primary.execute("alter table cft_task_db.tasks drop column if exists only_on_primary");
        if (columnsOf("cft_task_db", "tasks", primary).contains("created_renamed")) {
            primary.execute("alter table cft_task_db.tasks rename column created_renamed to created");
        }
    }

    @Test
    void restoreCopiesTheTasksThatChangedInOrAfterTheGapAndExistedBeforeItEnded() {
        insertPrimary("last-changed-before-gap", LONG_AGO, GAP_START.minusNanos(1_000));
        insertPrimary("last-changed-at-gap-start", LONG_AGO, GAP_START);
        insertPrimary("changed-in-gap", LONG_AGO, GAP_START.plusHours(3));
        insertPrimary("created-just-before-gap-end", GAP_END.minusNanos(1_000), GAP_END.plusHours(1));
        insertPrimary("created-at-gap-end", GAP_END, GAP_END.plusHours(1));
        insertPrimary("created-after-gap", GAP_END.plusDays(1), GAP_END.plusDays(2));

        step.run();

        assertThat(snapshotTaskIds()).containsExactlyInAnyOrder(
            "last-changed-at-gap-start", "changed-in-gap", "created-just-before-gap-end");
    }

    @Test
    void restoreCopiesEveryValueUnchanged() {
        LocalDateTime rowUpdated = GAP_START.plusMinutes(5).withNano(987_654_000);
        primary.update("""
            insert into cft_task_db.tasks (task_id, task_name, due_date_time, created, priority_date, state,
              description, notes, additional_properties, auto_assigned, has_warnings, major_priority,
              assignee, next_hearing_date, last_updated_timestamp, last_updated_user)
            values ('rich', null, ?, ?, ?, 'ASSIGNED', ?, '[{"code":"a","note_type":"WARN"}]'::jsonb,
              '{"k": {"nested": [1, 2, null]}, "text": "café"}'::jsonb, true, false, 7000, null, null, ?, 'user-1')""",
            Timestamp.valueOf(LocalDateTime.of(2026, 11, 10, 9, 0, 0, 5_000)),
            Timestamp.valueOf(LocalDateTime.of(2026, 10, 2, 10, 0, 0, 123_456_000)),
            Timestamp.valueOf(LocalDateTime.of(2026, 11, 10, 9, 0)),
            AWKWARD_TEXT,
            Timestamp.valueOf(rowUpdated));

        step.run();

        String original = primary.queryForObject(
            "select to_jsonb(t)::text from cft_task_db.tasks t where task_id = 'rich'", String.class);
        assertThat(work.queryForObject(
            "select data = cast(? as jsonb) from snapshot_it.primary_task where task_id = 'rich'",
            Boolean.class, original)).isTrue();
        assertThat(work.queryForMap("""
            select t.*
            from snapshot_it.primary_task s
            cross join lateral jsonb_to_record(s.data) as t(
              description text, task_name text, auto_assigned boolean, has_warnings boolean, major_priority integer,
              created timestamp, last_updated_timestamp timestamp)
            where s.task_id = 'rich'"""))
            .containsEntry("description", AWKWARD_TEXT)
            .containsEntry("task_name", null)
            .containsEntry("auto_assigned", true)
            .containsEntry("has_warnings", false)
            .containsEntry("major_priority", 7000)
            .containsEntry("created", Timestamp.valueOf(LocalDateTime.of(2026, 10, 2, 10, 0, 0, 123_456_000)))
            .containsEntry("last_updated_timestamp", Timestamp.valueOf(rowUpdated));
        assertThat(work.queryForObject(
            "select data -> 'notes' -> 0 ->> 'code' from snapshot_it.primary_task where task_id = 'rich'",
            String.class)).isEqualTo("a");
        assertThat(work.queryForObject(
            "select data -> 'additional_properties' -> 'k' -> 'nested' ->> 1 from snapshot_it.primary_task",
            String.class)).isEqualTo("2");
    }

    @Test
    void restoreKeepsEachNoteOfATaskOnceAndTheRestOfItsRowAsItIs() {
        insertPrimary("warned", LONG_AGO, GAP_START);
        primary.update("""
            update cft_task_db.tasks
            set title = 'kept', has_warnings = true,
                notes = '[{"code": "TA01", "noteType": "WARNING"}, {"code": "TA02", "noteType": "WARNING"},
                          {"noteType": "WARNING", "code": "TA01"}, {"code": "TA01", "noteType": "WARNING"}]'
            where task_id = 'warned'""");

        step.run();

        String withoutRepeats = primary.queryForObject("""
            select (to_jsonb(t) || '{"notes": [{"code": "TA01", "noteType": "WARNING"},
                                               {"code": "TA02", "noteType": "WARNING"}]}')::text
            from cft_task_db.tasks t where task_id = 'warned'""", String.class);
        assertThat(work.queryForObject(
            "select data = cast(? as jsonb) from snapshot_it.primary_task where task_id = 'warned'",
            Boolean.class, withoutRepeats)).isTrue();
    }

    @Test
    void restoreKeepsThePrimaryRowAsItIsWhateverColumnsTheReplicaHas() {
        primary.execute("alter table cft_task_db.tasks add column only_on_primary text");
        insertPrimary("t1", LONG_AGO, GAP_START);
        primary.update("update cft_task_db.tasks set only_on_primary = 'kept'");

        step.run();

        assertThat(snapshotColumns())
            .doesNotContain("report_refresh_request_time")
            .containsExactlyInAnyOrderElementsOf(columnsOf("cft_task_db", "tasks", primary));
        assertThat(work.queryForObject("select data ->> 'only_on_primary' from snapshot_it.primary_task",
                                       String.class)).isEqualTo("kept");
    }

    @Test
    void restoreStoresTheTimeOfThePrimaryAsAsOf() {
        insertPrimary("t1", LONG_AGO, GAP_START);
        LocalDateTime before = primary.queryForObject(CLOCK, LocalDateTime.class);

        step.run();

        LocalDateTime after = primary.queryForObject(CLOCK, LocalDateTime.class);
        assertThat(settings.findAsOf()).hasValueSatisfying(asOf -> assertThat(asOf).isBetween(before, after));
    }

    @Test
    void restoreReplacesThePreviousSnapshot() {
        insertPrimary("first", LONG_AGO, GAP_START);
        insertPrimary("second", LONG_AGO, GAP_START.plusHours(1));
        step.run();
        primary.update("delete from cft_task_db.tasks where task_id = 'first'");
        primary.update("update cft_task_db.tasks set title = 'changed' where task_id = 'second'");
        insertPrimary("third", LONG_AGO, GAP_START.plusHours(2));

        step.run();

        assertThat(work.queryForList(
            "select task_id, data ->> 'title' as title from snapshot_it.primary_task order by task_id"))
            .extracting(row -> row.get("task_id"), row -> row.get("title"))
            .containsExactly(tuple("second", "changed"), tuple("third", null));
    }

    @Test
    void restoreWithNoMatchingTasksEmptiesThePreviousSnapshot() {
        insertPrimary("first", LONG_AGO, GAP_START);
        step.run();
        primary.update("update cft_task_db.tasks set last_updated_timestamp = ?",
                       Timestamp.valueOf(GAP_START.minusDays(1)));

        step.run();

        assertThat(snapshotTaskIds()).isEmpty();
    }

    @Test
    void restoreLeavesThePreviousSnapshotAndItsAsOfTimeUntouchedWhenTheCopyFails() {
        insertPrimary("kept", LONG_AGO, GAP_START);
        step.run();
        final LocalDateTime keptAsOf = settings.findAsOf().orElseThrow();
        insertPrimary("second", LONG_AGO, GAP_START.plusHours(1));
        primary.execute("alter table cft_task_db.tasks rename column created to created_renamed");

        assertThatThrownBy(step::run).hasMessageContaining("created");

        assertThat(snapshotTaskIds()).containsExactly("kept");
        assertThat(settings.findAsOf()).contains(keptAsOf);
    }

    @Test
    void backtestTakesTheLastHistoryRowBeforeAsOfOfEachTaskThatChangedInThePeriod() {
        useBacktest();
        insertHistory("t1", GAP_START.minusHours(1), "OLD", "Create", "u0");
        insertHistory("t1", GAP_START.plusHours(1), "ASSIGNED", "Claim", "u1");
        insertHistory("t1", AS_OF.minusHours(1), "COMPLETED", "Complete", "u2");
        insertHistory("t1", AS_OF, "AT_AS_OF", "Cancel", "u3");
        insertHistory("t1", AS_OF.plusHours(1), "AFTER", "Cancel", "u4");

        step.rebuildFromReplicaHistory();

        assertThat(work.queryForList("""
            select task_id, data ->> 'state' as state,
                   (data ->> 'last_updated_timestamp')::timestamp as last_updated_timestamp,
                   data ->> 'last_updated_user' as last_updated_user,
                   data ->> 'last_updated_action' as last_updated_action
            from snapshot_it.primary_task""")).containsExactly(Map.of(
                "task_id", "t1", "state", "COMPLETED",
                "last_updated_timestamp", Timestamp.valueOf(AS_OF.minusHours(1)),
                "last_updated_user", "u2", "last_updated_action", "Complete"));
    }

    @Test
    void backtestIgnoresTasksWithNoHistoryRowInsideThePeriod() {
        useBacktest();
        insertHistory("before-only", GAP_START.minusHours(1), "OLD", "Create", "u");
        insertHistory("after-only", AS_OF.plusHours(1), "NEW", "Create", "u");
        insertHistory("in-period", GAP_START, "OPEN", "Create", "u");

        step.rebuildFromReplicaHistory();

        assertThat(snapshotTaskIds()).containsExactly("in-period");
    }

    @Test
    void backtestLeavesOutTasksCreatedAtOrAfterTheGapEndAsARestoreDoes() {
        useBacktest();
        insertHistory("created-just-before-gap-end", GAP_END.minusNanos(1_000), GAP_END.plusHours(1), "OPEN",
                      "Create", "u");
        insertHistory("created-at-gap-end", GAP_END, GAP_END.plusHours(1), "OPEN", "Create", "u");
        insertHistory("created-after-gap", GAP_END.plusHours(2), GAP_END.plusHours(3), "OPEN", "Create", "u");

        step.rebuildFromReplicaHistory();

        assertThat(snapshotTaskIds()).containsExactly("created-just-before-gap-end");
    }

    @Test
    void backtestBreaksATieOnTheUpdateTimeWithTheLatestHistoryRow() {
        useBacktest();
        insertHistory("t1", GAP_START.plusHours(1), "FIRST", "Claim", "u");
        insertHistory("t1", GAP_START.plusHours(1), "SECOND", "Claim", "u");

        step.rebuildFromReplicaHistory();

        assertThat(work.queryForObject("select data ->> 'state' from snapshot_it.primary_task", String.class))
            .isEqualTo("SECOND");
    }

    @Test
    void backtestNamesTheColumnsAsATasksRowDoesAndRecordsAsOf() {
        useBacktest();
        insertHistory("t1", GAP_START, "OPEN", "Create", "u");

        step.rebuildFromReplicaHistory();

        assertThat(snapshotColumns())
            .contains("task_id", "state", "last_updated_timestamp", "last_updated_user", "last_updated_action")
            .doesNotContain("update_id", "updated", "updated_by", "update_action", "report_refresh_request_time");
        assertThat(settings.findAsOf()).contains(AS_OF);
    }

    @Test
    void backtestReplacesThePreviousSnapshot() {
        useBacktest();
        insertHistory("t1", GAP_START, "OPEN", "Create", "u");
        step.rebuildFromReplicaHistory();
        replica.update("delete from cft_task_db.task_history where task_id = 't1'");
        insertHistory("t2", GAP_START, "OPEN", "Create", "u");

        step.rebuildFromReplicaHistory();

        assertThat(snapshotTaskIds()).containsExactly("t2");
    }

    @Test
    void backtestNeverTouchesThePrimary() {
        insertHistory("t1", GAP_START, "OPEN", "Create", "u");
        DataSource unusedPrimary = mock(DataSource.class);
        useBacktest();

        stepUsing(unusedPrimary).rebuildFromReplicaHistory();

        assertThat(snapshotTaskIds()).containsExactly("t1");
        verifyNoInteractions(unusedPrimary);
    }

    @Test
    void backtestNeedsAsOf() {
        useBacktest();
        properties.setAsOf(null);

        assertThatThrownBy(step::rebuildFromReplicaHistory)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("history-loader.as-of is required");
    }

    private void useBacktest() {
        properties.setAsOf(AS_OF);
    }

    private PrimaryTaskSnapshotStep stepUsing(DataSource primaryDataSource) {
        DataSource workDataSource = ReplicaDatabase.work(SCHEMA);
        new WorkSchema(properties, workDataSource).create();
        TransactionTemplate workTransaction =
            new TransactionTemplate(new DataSourceTransactionManager(workDataSource));
        settings = new SettingRepository(new NamedParameterJdbcTemplate(workDataSource));
        return new PrimaryTaskSnapshotStep(
            properties, new NamedParameterJdbcTemplate(primaryDataSource), primaryDataSource,
            ReplicaDatabase.replica(), workTransaction,
            new WorkTableCopier(workDataSource, workTransaction, properties), settings,
            new NotesSanitiser(new NamedParameterJdbcTemplate(workDataSource)));
    }

    private List<String> snapshotTaskIds() {
        return work.queryForList("select task_id from " + SCHEMA + ".primary_task", String.class);
    }

    /** The columns of the rows the snapshot holds. */
    private List<String> snapshotColumns() {
        return work.queryForList(
            "select distinct jsonb_object_keys(data) from " + SCHEMA + ".primary_task", String.class);
    }

    private static List<String> columnsOf(String schema, String table, JdbcTemplate jdbc) {
        return jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = ? and table_name = ? order by ordinal_position""", String.class, schema, table);
    }

    private void insertPrimary(String taskId, LocalDateTime created, LocalDateTime lastUpdated) {
        primary.update("""
            insert into cft_task_db.tasks (task_id, due_date_time, created, priority_date, last_updated_timestamp)
            values (?, ?, ?, ?, ?)""",
            taskId, Timestamp.valueOf(created.plusDays(30)), Timestamp.valueOf(created),
            Timestamp.valueOf(created.plusDays(30)), Timestamp.valueOf(lastUpdated));
    }

    private void insertHistory(String taskId, LocalDateTime updated, String state, String action, String user) {
        insertHistory(taskId, LONG_AGO, updated, state, action, user);
    }

    private void insertHistory(String taskId, LocalDateTime created, LocalDateTime updated, String state,
                               String action, String user) {
        replica.update("""
            insert into cft_task_db.task_history
              (task_id, due_date_time, created, priority_date, state, update_action, updated_by, updated)
            values (?, ?, ?, ?, ?, ?, ?, ?)""",
            taskId, Timestamp.valueOf(LONG_AGO.plusDays(30)), Timestamp.valueOf(created),
            Timestamp.valueOf(LONG_AGO.plusDays(30)), state, action, user, Timestamp.valueOf(updated));
    }
}
