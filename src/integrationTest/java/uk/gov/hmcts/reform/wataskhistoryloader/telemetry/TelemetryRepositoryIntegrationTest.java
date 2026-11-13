package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryRepositoryIntegrationTest {

    private static final LocalDateTime FROM = LocalDateTime.of(2026, 11, 5, 0, 0);
    private static final LocalDateTime TO = FROM.plusHours(1);

    private TelemetryRepository repository;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset("telemetry_it");
        LoaderProperties properties = new LoaderProperties();
        properties.setWorkSchema("telemetry_it");
        new WorkSchema(properties, ReplicaDatabase.work("telemetry_it")).create();
        repository = new TelemetryRepository(new NamedParameterJdbcTemplate(ReplicaDatabase.work("telemetry_it")));
        jdbc = ReplicaDatabase.workJdbc();
    }

    @Test
    void saving_the_same_events_twice_stores_them_once() {
        List<TelemetryEvent> events = List.of(
            new TelemetryEvent(TelemetryKind.CLAIM, "item-1", "task-1", FROM.plusMinutes(1), 12.5,
                               "actor", null, "op-1", 3),
            new TelemetryEvent(TelemetryKind.RECONFIGURE, "item-2", "task-1", FROM.plusMinutes(2), null,
                               null, null, null, 1));

        repository.saveAll(events);
        repository.saveAll(events);

        List<TelemetryEvent> stored = jdbc.query("""
            select kind, item_id, task_id, event_time, duration_ms, actor, assignee, operation_id, item_count
            from telemetry_it.telemetry_event order by item_id""",
            (rs, row) -> new TelemetryEvent(
                TelemetryKind.valueOf(rs.getString("kind")), rs.getString("item_id"), rs.getString("task_id"),
                rs.getTimestamp("event_time").toLocalDateTime(), (Double) rs.getObject("duration_ms"),
                rs.getString("actor"), rs.getString("assignee"), rs.getString("operation_id"),
                rs.getInt("item_count")));
        assertThat(stored).isEqualTo(events);
    }

    @Test
    void the_same_item_id_under_another_kind_is_a_different_event() {
        repository.saveAll(List.of(
            new TelemetryEvent(TelemetryKind.CLAIM, "item-1", "task-1", FROM, null, null, null, null, 1),
            new TelemetryEvent(TelemetryKind.ASSIGN, "item-1", "task-1", FROM, null, null, null, null, 1)));

        assertThat(jdbc.queryForObject("select count(*) from telemetry_it.telemetry_event", Integer.class))
            .isEqualTo(2);
    }

    @Test
    void chunk_is_unloaded_until_it_is_marked() {
        assertThat(repository.isChunkLoaded(TelemetryStream.REQUESTS, FROM, TO)).isFalse();

        repository.markChunkLoaded(TelemetryStream.REQUESTS, FROM, TO, 7);

        assertThat(repository.isChunkLoaded(TelemetryStream.REQUESTS, FROM, TO)).isTrue();
        assertThat(jdbc.queryForObject(
            "select rows_loaded from telemetry_it.telemetry_chunk", Integer.class)).isEqualTo(7);
    }

    @Test
    void marked_chunk_does_not_count_for_the_other_stream_or_another_window() {
        repository.markChunkLoaded(TelemetryStream.REQUESTS, FROM, TO, 7);

        assertThat(repository.isChunkLoaded(TelemetryStream.TRACES, FROM, TO)).isFalse();
        assertThat(repository.isChunkLoaded(TelemetryStream.REQUESTS, FROM, TO.plusMinutes(1))).isFalse();
    }

    @Test
    void marking_a_chunk_again_keeps_one_row_with_the_latest_count() {
        repository.markChunkLoaded(TelemetryStream.TRACES, FROM, TO, 7);
        repository.markChunkLoaded(TelemetryStream.TRACES, FROM, TO, 9);

        assertThat(jdbc.queryForList("select rows_loaded from telemetry_it.telemetry_chunk", Integer.class))
            .containsExactly(9);
    }
}
