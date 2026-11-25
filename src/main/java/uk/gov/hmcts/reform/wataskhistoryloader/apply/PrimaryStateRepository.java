package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * What APPLY needs to know about the primary right now. Read only.
 */
@Repository
public class PrimaryStateRepository {

    private final NamedParameterJdbcTemplate primaryJdbc;

    public PrimaryStateRepository(@Qualifier("primaryJdbc") NamedParameterJdbcTemplate primaryJdbc) {
        this.primaryJdbc = primaryJdbc;
    }

    /**
     * Whether the primary still has the task exactly as it was last changed at the given time. A task that
     * has changed since, or is gone, has not.
     */
    public boolean isUnchanged(String taskId, LocalDateTime lastChanged) {
        return Boolean.TRUE.equals(primaryJdbc.queryForObject("""
            select exists (select 1 from cft_task_db.tasks
                           where task_id = :taskId and last_updated_timestamp = :lastChanged)""",
            Map.of("taskId", taskId, "lastChanged", lastChanged), Boolean.class));
    }
}
