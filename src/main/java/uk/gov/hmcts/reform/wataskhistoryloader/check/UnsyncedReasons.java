package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * Why tasks are still not in sync after a trial APPLY, worked out from what SNAPSHOT, PLAN and APPLY recorded
 * about them in the work database. It reads the work database only.
 */
@Repository
class UnsyncedReasons {

    /**
     * A reason, the number of tasks it holds for and the ids of the first of them.
     */
    record Reason(String reason, long tasks, String examples) {
    }

    /** How many task ids are named with a reason, to look into it. */
    static final int EXAMPLES = 10;

    /**
     * Gives each task the first reason that holds for it, in the order the steps run. A task the trial dealt
     * with is also out of sync when the primary has changed it since the snapshot the trial worked from. Of a
     * task APPLY failed on more than once, the last failure counts.
     *
     * <p>The colon of the array slice stands apart, or it would be read as the start of a named parameter.
     */
    private static final String REASONS = """
        select reason, count(*) as tasks,
               array_to_string((array_agg(task_id order by task_id))[1 : %d], ', ') as examples
        from (select wanted.task_id,
                     case
                       when s.task_id is null then 'not in the snapshot'
                       when p.task_id is null then 'in the snapshot, but not planned'
                       when p.status = 'UNRESOLVED'
                         then 'left UNRESOLVED by PLAN: ' || coalesce(p.detail, 'no reason recorded')
                       when p.status = 'DEFERRED' then 'deferred by APPLY: changed on the primary after the snapshot'
                       when p.status = 'PLANNED' and f.message is not null then 'failed in APPLY: ' || f.message
                       when p.status = 'PLANNED' then 'planned, but not applied'
                       when c.last_updated > (s.data ->> 'last_updated_timestamp')::timestamp
                         then 'changed on the primary since the snapshot'
                       when p.status = 'NOTHING_TO_DO' then 'with nothing to add, according to PLAN'
                       else 'applied, and still not in sync'
                     end as reason
              from unnest(cast(:taskIds as text[])) as wanted(task_id)
              left join primary_task_state c on c.task_id = wanted.task_id
              left join primary_task s on s.task_id = wanted.task_id
              left join task_plan p on p.task_id = wanted.task_id
              left join lateral (select a.message
                                 from apply_failure a
                                 where a.task_id = wanted.task_id and a.step = 'APPLY'
                                 order by a.failed_at desc
                                 limit 1) f on true) explained
        group by reason
        order by tasks desc, reason""".formatted(EXAMPLES);

    private final NamedParameterJdbcTemplate workJdbc;

    UnsyncedReasons(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc) {
        this.workJdbc = workJdbc;
    }

    /**
     * The reasons the given tasks are not in sync, the one that holds for the most tasks first.
     */
    List<Reason> of(List<String> taskIds) {
        return workJdbc.query(REASONS, Map.of("taskIds", taskIds.toArray(String[]::new)),
                              new DataClassRowMapper<>(Reason.class));
    }
}
