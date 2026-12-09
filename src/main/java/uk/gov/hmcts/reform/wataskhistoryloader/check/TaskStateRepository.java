package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The state of tasks on the primary and on the replica. Read only: every question is answered from an index
 * the database has, and nothing is created on either.
 */
@Repository
class TaskStateRepository {

    /** The primary finds tasks by case id. Its state is an enum there, and text on the replica. */
    private static final String PRIMARY_TASKS = """
        select task_id, case_id, state::text as state, termination_reason, created,
               last_updated_action, last_updated_timestamp
        from cft_task_db.tasks
        where case_id = any(cast(:caseIds as text[]))
        order by case_id, created, task_id""";

    /**
     * One row for every task asked for, whatever the replica holds of it. The replica finds tasks only by
     * task id. The history row is the last one in the order the report functions read history in. One
     * statement, so the three tables are seen as they stand at one moment.
     */
    private static final String REPLICA_TASKS = """
        select wanted.task_id,
               task.state as task_state, task.last_updated_timestamp as task_updated,
               history.state as history_state, history.updated as history_updated, history.update_id as history_row,
               report.state as report_state, report.updated as report_updated
        from unnest(cast(:taskIds as text[])) as wanted(task_id)
        left join cft_task_db.tasks task on task.task_id = wanted.task_id
        left join cft_task_db.reportable_task report on report.task_id = wanted.task_id
        left join lateral (
          select state, updated, update_id
          from cft_task_db.task_history
          where task_id = wanted.task_id
          order by updated desc, update_id desc
          limit 1) history on true""";

    /** Read from the end of the index the replica has on updated. */
    private static final String NEWEST_REPLICA_CHANGE = "select max(updated) from cft_task_db.task_history";

    private final NamedParameterJdbcTemplate primaryJdbc;
    private final NamedParameterJdbcTemplate replicaJdbc;

    TaskStateRepository(@Qualifier("primaryJdbc") NamedParameterJdbcTemplate primaryJdbc,
                        @Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc) {
        this.primaryJdbc = primaryJdbc;
        this.replicaJdbc = replicaJdbc;
    }

    /**
     * Every task the primary has for the given cases, case by case, oldest first.
     */
    List<PrimaryTask> primaryTasks(List<String> caseIds) {
        return primaryJdbc.query(PRIMARY_TASKS, Map.of("caseIds", caseIds.toArray(String[]::new)),
                                 new DataClassRowMapper<>(PrimaryTask.class));
    }

    /**
     * When the primary made the newest change the replica has of any task: how far replication has come.
     */
    LocalDateTime newestReplicaChange() {
        return Objects.requireNonNull(
            replicaJdbc.queryForObject(NEWEST_REPLICA_CHANGE, Map.of(), LocalDateTime.class),
            "the replica has no task history");
    }

    /**
     * What the replica holds for the given tasks, by task id. Every task asked for is in the answer.
     */
    Map<String, ReplicaTask> replicaTasks(List<String> taskIds) {
        return replicaJdbc.query(REPLICA_TASKS, Map.of("taskIds", taskIds.toArray(String[]::new)),
                                 new DataClassRowMapper<>(ReplicaTask.class))
            .stream()
            .collect(Collectors.toMap(ReplicaTask::taskId, Function.identity()));
    }
}
