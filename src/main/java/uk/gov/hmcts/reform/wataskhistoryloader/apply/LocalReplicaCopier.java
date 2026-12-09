package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Fills the local replica of a trial (the cft_task_db schema of the work database). Before a task is applied
 * there, it is given what the replica holds for that task: the task's row, its history and its report records,
 * under the ids they have on the replica. APPLY then finds on the local replica what it would find on the real
 * one, except that a note a row repeats is copied once ({@link ReplicaNotesSanitiser}).
 *
 * <p>The replica is only read, in one statement, so its four tables are seen as they stand at one moment.
 * Rows travel as JSON, written by the replica and read back by the local replica, as everywhere in this tool.
 *
 * <p>Copies keep the replica's numbers; the rows the local replica numbers itself take numbers of their own,
 * from {@link #OWN_NUMBERS_START}, so a copy never meets one of them.
 */
@Repository
class LocalReplicaCopier {

    /**
     * A table of the replica that holds rows per task.
     *
     * @param numberedBy the column a sequence numbers its rows by, if it has one
     */
    private record TaskTable(String name, String numberedBy) {

        String qualifiedName() {
            return "cft_task_db." + name;
        }
    }

    /**
     * In the order they are copied. The task rows go first: writing one makes the local replica's triggers
     * add a history row and report records of their own, and the copies of those tables then replace them.
     */
    private static final List<TaskTable> TABLES = List.of(
        new TaskTable("tasks", null),
        new TaskTable("task_history", "update_id"),
        new TaskTable("reportable_task", "update_id"),
        new TaskTable("task_assignments", "assignment_id"));

    private static final String READ = TABLES.stream()
        .map(table -> "(select coalesce(jsonb_agg(%s), '[]')::text from %s r where r.task_id in (:ids)) as %s"
            .formatted(ReplicaNotesSanitiser.withoutRepeats("to_jsonb(r)"), table.qualifiedName(), table.name()))
        .collect(Collectors.joining(",\n       ", "select ", ""));

    private static final String DELETE = "delete from %s where task_id in (:ids)";

    private static final String INSERT = """
        insert into %1$s select * from jsonb_populate_recordset(null::%1$s, cast(:rows as jsonb))""";

    /**
     * Where the local replica's own numbers start. The rows a trial writes, and those the triggers write for
     * it, are numbered from here up. Numbered just past the copies, they took numbers the replica had given to
     * rows of tasks not copied yet, and copying one of those later met the trial's row of the same number.
     * Numbered from here, they sort after every copy, as new rows do on the replica, and the numbers say which
     * rows the trial wrote. The replica's numbers are integers far below this: some 62 million in 2026.
     */
    static final long OWN_NUMBERS_START = 1_000_000_000L;

    /**
     * Moves a sequence up to the local replica's own numbers, and never back: a number the trial has used may
     * still be in the audit. When the sequence is there already, this costs it one number, which is harmless.
     */
    private static final String NUMBER_OWN_ROWS_APART = """
        select setval(s.name, :start)
        from (select pg_get_serial_sequence('%s', '%s') as name) s
        where nextval(s.name) < :start""";

    private final NamedParameterJdbcTemplate replicaJdbc;
    private final NamedParameterJdbcTemplate localJdbc;
    private final TransactionTemplate localTransaction;

    LocalReplicaCopier(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc,
                       @Qualifier("localReplicaJdbc") NamedParameterJdbcTemplate localJdbc,
                       @Qualifier("localReplicaTransaction") TransactionTemplate localTransaction) {
        this.replicaJdbc = replicaJdbc;
        this.localJdbc = localJdbc;
        this.localTransaction = localTransaction;
    }

    /**
     * Replaces whatever the local replica holds for the given tasks with what the replica holds for them now.
     * A task the replica does not have is left absent here too.
     */
    void copy(List<String> taskIds) {
        Map<String, List<String>> tasks = Map.of("ids", taskIds);
        Map<String, Object> rows = replicaJdbc.queryForMap(READ, tasks);

        localTransaction.executeWithoutResult(local -> {
            // Before anything is written, since writing the task rows makes the triggers number rows too.
            for (TaskTable table : TABLES) {
                if (table.numberedBy() != null) {
                    localJdbc.execute(NUMBER_OWN_ROWS_APART.formatted(table.qualifiedName(), table.numberedBy()),
                                      Map.of("start", OWN_NUMBERS_START), PreparedStatement::execute);
                }
            }
            for (TaskTable table : TABLES) {
                localJdbc.update(DELETE.formatted(table.qualifiedName()), tasks);
                localJdbc.update(INSERT.formatted(table.qualifiedName()), Map.of("rows", rows.get(table.name())));
            }
        });
    }
}
