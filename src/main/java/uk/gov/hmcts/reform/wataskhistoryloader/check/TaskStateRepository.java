package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * The state of tasks on the primary, on the replica and on the local replica. The primary and the replica are
 * only read, and nothing is created on either: the primary's states are kept in the work database while they
 * are compared.
 */
@Repository
class TaskStateRepository {

    /** Tasks compared at a time: a replica is asked for this many in one statement. */
    static final int PAGE_SIZE = 1000;

    private static final String PRIMARY_STATES = "primary_task_state";

    /**
     * Run on the primary by COPY, which takes no bind parameters. The primary has no index on the time of a
     * task's last change, so this is one pass over its tasks table. Its state is an enum there, and text on a
     * replica.
     */
    private static final String CHANGED_SINCE = """
        select task_id, state::text, last_updated_timestamp
        from cft_task_db.tasks
        where last_updated_timestamp >= %s""";

    private static final String NEXT_PRIMARY_TASKS = """
        select task_id, state, last_updated
        from primary_task_state
        where task_id > :after
        order by task_id
        limit :limit""";

    /**
     * One row for every task asked for, with no state where the replica has no report record of the task. A
     * report record is found by its task id, and says when the change it was last built from was made.
     */
    private static final String REPLICA_TASKS = """
        select wanted.task_id, report.state, report.updated as last_updated
        from unnest(cast(:taskIds as text[])) as wanted(task_id)
        left join cft_task_db.reportable_task report on report.task_id = wanted.task_id""";

    private final DataSource primary;
    private final WorkTableCopier copier;
    private final NamedParameterJdbcTemplate workJdbc;
    private final NamedParameterJdbcTemplate replicaJdbc;
    private final NamedParameterJdbcTemplate localReplicaJdbc;

    TaskStateRepository(@Qualifier(DataSourceConfiguration.PRIMARY) DataSource primary,
                        WorkTableCopier copier,
                        @Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc,
                        @Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc,
                        @Qualifier("localReplicaJdbc") NamedParameterJdbcTemplate localReplicaJdbc) {
        this.primary = primary;
        this.copier = copier;
        this.workJdbc = workJdbc;
        this.replicaJdbc = replicaJdbc;
        this.localReplicaJdbc = localReplicaJdbc;
    }

    /**
     * Reads the id, the state and the time of the last change of every task the primary has changed since the
     * given time into the work database, in place of those of the run before. Returns how many there are.
     */
    long copyPrimaryTasksChangedSince(LocalDateTime since) {
        return copier.replace(PRIMARY_STATES, primary, CHANGED_SINCE.formatted(WorkTableCopier.literal(since)));
    }

    /**
     * The next page of the tasks read from the primary, in the order of their ids: those after the given id.
     * Empty when there are no more.
     */
    List<PrimaryTask> nextPrimaryTasks(String afterTaskId) {
        return workJdbc.query(NEXT_PRIMARY_TASKS, Map.of("after", afterTaskId, "limit", PAGE_SIZE),
                              new DataClassRowMapper<>(PrimaryTask.class));
    }

    /**
     * The replica's report records of the given tasks, by task id. Every task asked for is in the answer.
     */
    Map<String, ReplicaTask> replicaTasks(List<String> taskIds) {
        return tasks(replicaJdbc, taskIds);
    }

    /**
     * The local replica's report records of the given tasks, by task id. It holds the tasks a trial APPLY has
     * applied; every task asked for is in the answer, the others with no state.
     */
    Map<String, ReplicaTask> localReplicaTasks(List<String> taskIds) {
        return tasks(localReplicaJdbc, taskIds);
    }

    private static Map<String, ReplicaTask> tasks(NamedParameterJdbcTemplate jdbc, List<String> taskIds) {
        return jdbc.query(REPLICA_TASKS, Map.of("taskIds", taskIds.toArray(String[]::new)),
                          new DataClassRowMapper<>(ReplicaTask.class))
            .stream()
            .collect(Collectors.toMap(ReplicaTask::taskId, Function.identity()));
    }
}
