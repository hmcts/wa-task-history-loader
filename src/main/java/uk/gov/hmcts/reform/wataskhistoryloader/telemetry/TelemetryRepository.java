package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * The extracted events and the record of which time slices are already loaded.
 */
@Repository
public class TelemetryRepository {

    private static final int BATCH_SIZE = 5_000;

    private final NamedParameterJdbcTemplate workJdbc;

    public TelemetryRepository(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc) {
        this.workJdbc = workJdbc;
    }

    /**
     * Stores the events; one already stored under the same kind and item id is left as it is.
     */
    public void saveAll(List<TelemetryEvent> events) {
        String sql = """
            insert into telemetry_event
              (kind, item_id, task_id, event_time, duration_ms, actor, assignee, operation_id, item_count)
            values
              (:kind, :itemId, :taskId, :eventTime, :durationMs, :actor, :assignee, :operationId, :itemCount)
            on conflict (kind, item_id) do nothing""";
        for (int start = 0; start < events.size(); start += BATCH_SIZE) {
            SqlParameterSource[] batch = events.subList(start, Math.min(start + BATCH_SIZE, events.size()))
                .stream()
                .map(TelemetryRepository::parameters)
                .toArray(SqlParameterSource[]::new);
            workJdbc.batchUpdate(sql, batch);
        }
    }

    public boolean isChunkLoaded(TelemetryStream stream, LocalDateTime from, LocalDateTime to) {
        return Boolean.TRUE.equals(workJdbc.queryForObject("""
            select exists (
              select 1 from telemetry_chunk
              where stream = :stream and chunk_start = :from and chunk_end = :to)""",
            Map.of("stream", stream.name(), "from", from, "to", to),
            Boolean.class));
    }

    public void markChunkLoaded(TelemetryStream stream, LocalDateTime from, LocalDateTime to, int rows) {
        workJdbc.update("""
            insert into telemetry_chunk (stream, chunk_start, chunk_end, rows_loaded)
            values (:stream, :from, :to, :rows)
            on conflict (stream, chunk_start, chunk_end) do update set rows_loaded = excluded.rows_loaded""",
            Map.of("stream", stream.name(), "from", from, "to", to, "rows", rows));
    }

    private static SqlParameterSource parameters(TelemetryEvent event) {
        return new MapSqlParameterSource()
            .addValue("kind", event.kind().name())
            .addValue("itemId", event.itemId())
            .addValue("taskId", event.taskId())
            .addValue("eventTime", event.eventTime())
            .addValue("durationMs", event.durationMs())
            .addValue("actor", event.actor())
            .addValue("assignee", event.assignee())
            .addValue("operationId", event.operationId())
            .addValue("itemCount", event.itemCount());
    }
}
