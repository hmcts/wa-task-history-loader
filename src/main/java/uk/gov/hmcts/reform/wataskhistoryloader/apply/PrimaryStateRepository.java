package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * The two things APPLY needs to know about the primary right now. Read only.
 */
@Repository
public class PrimaryStateRepository {

    private final NamedParameterJdbcTemplate primaryJdbc;

    public PrimaryStateRepository(@Qualifier("primaryJdbc") NamedParameterJdbcTemplate primaryJdbc) {
        this.primaryJdbc = primaryJdbc;
    }

    /**
     * Where a replication slot stands.
     *
     * @param active         a subscriber is connected to it
     * @param passedPosition the subscriber has confirmed everything up to the given log position
     */
    public record SlotState(boolean active, boolean passedPosition) {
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

    /**
     * The state of the named slot against a write-ahead log position, or empty when there is no such slot.
     */
    public Optional<SlotState> slotState(String slotName, String logPosition) {
        return primaryJdbc.query("""
            select active, coalesce(confirmed_flush_lsn >= cast(:position as pg_lsn), false) as passed
            from pg_replication_slots
            where slot_name = :slot""",
            Map.of("slot", slotName, "position", logPosition),
            (row, index) -> new SlotState(row.getBoolean("active"), row.getBoolean("passed")))
            .stream().findFirst();
    }
}
