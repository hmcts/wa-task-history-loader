package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * Learns, from intact history, what the plan cannot read anywhere else: the user id Task Management writes on
 * the rows it makes itself. Only that system user writes Configure rows, so they are enough to find it.
 */
@Repository
public class CalibrationRepository {

    private static final String SYSTEM_USER = """
        select updated_by
        from cft_task_db.task_history
        where updated >= :from and updated < :to
          and update_action = 'Configure'
          and updated_by is not null
        group by updated_by
        order by count(*) desc, updated_by
        limit 1""";

    private final NamedParameterJdbcTemplate replicaJdbc;

    public CalibrationRepository(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc) {
        this.replicaJdbc = replicaJdbc;
    }

    /**
     * The user who wrote the most Configure rows in [from, to), or empty when that period has none.
     */
    public Optional<String> findSystemUser(LocalDateTime from, LocalDateTime to) {
        return replicaJdbc.queryForList(SYSTEM_USER, Map.of("from", from, "to", to), String.class)
            .stream().findFirst();
    }
}
