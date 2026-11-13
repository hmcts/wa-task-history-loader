package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelemetryRowMapperTest {

    private static final String TASK_ID = "11111111-2222-3333-4444-555555555555";
    private static final String ACTOR = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final List<String> REQUEST_COLUMNS = List.of(
        "timestamp", "kind", "task_id", "duration", "actor", "assignee", "operation_Id", "itemId", "itemCount");

    private final TelemetryRowMapper mapper = new TelemetryRowMapper();

    @ParameterizedTest
    @CsvSource({
        "claim,CLAIM", "unclaim,UNCLAIM", "assign,ASSIGN", "complete,COMPLETE", "cancel,CANCEL",
        "notes,WARNING", "initiation,INITIATION", "mark,MARK_RECONFIGURE", "reconfigure,RECONFIGURE"
    })
    void maps_each_kind(String verb, TelemetryKind expected) {
        Table table = table(REQUEST_COLUMNS,
                row("2026-11-05T10:00:00Z", verb, TASK_ID, 12.5, ACTOR, "", "op", "item", 1));

        assertThat(mapper.map(table).events()).extracting(TelemetryEvent::kind).containsExactly(expected);
    }

    @Test
    void maps_every_field_of_a_request_row() {
        Table table = table(REQUEST_COLUMNS,
                            row("2026-11-05T10:00:00.1234567Z", "assign", TASK_ID, 12.5, ACTOR, "bbbb", "op-1",
                                "item-1", 4));

        assertThat(mapper.map(table).events()).usingRecursiveFieldByFieldElementComparator().containsExactly(
            new TelemetryEvent(TelemetryKind.ASSIGN, "item-1", TASK_ID,
                               LocalDateTime.of(2026, 11, 5, 10, 0, 0, 123_456_000),
                               12.5, ACTOR, "bbbb", "op-1", 4));
    }

    @Test
    void reads_columns_by_name_not_position() {
        List<String> shuffled = List.of("itemId", "task_id", "kind", "timestamp");
        Table table = table(shuffled, row("item-9", TASK_ID, "mark", "2026-11-05T10:00:00Z"));

        assertThat(mapper.map(table).events()).containsExactly(
            new TelemetryEvent(TelemetryKind.MARK_RECONFIGURE, "item-9", TASK_ID,
                               LocalDateTime.of(2026, 11, 5, 10, 0), null, null, null, null, 1));
    }

    @Test
    void truncates_seven_digit_fractions_to_microseconds() {
        Table table = table(REQUEST_COLUMNS,
                row("2026-11-05T10:00:00.9999999Z", "claim", TASK_ID, 1.0, ACTOR, "", "op", "i", 1));

        assertThat(mapper.map(table).events().get(0).eventTime())
            .isEqualTo(LocalDateTime.of(2026, 11, 5, 10, 0, 0, 999_999_000));
    }

    @Test
    void empty_actor_and_assignee_become_null() {
        Table table = table(REQUEST_COLUMNS, row("2026-11-05T10:00:00Z", "claim", TASK_ID, 1.0, "", "", "op", "i", 1));

        TelemetryEvent event = mapper.map(table).events().get(0);

        assertThat(event.actor()).isNull();
        assertThat(event.assignee()).isNull();
    }

    @Test
    void missing_item_count_column_counts_as_one() {
        Table table = table(List.of("timestamp", "kind", "task_id", "itemId"),
                            row("2026-11-05T10:00:00Z", "cancel", TASK_ID, "i"));

        assertThat(mapper.map(table).events().get(0).itemCount()).isEqualTo(1);
    }

    @Test
    void null_item_count_counts_as_one() {
        Table table = table(REQUEST_COLUMNS,
                row("2026-11-05T10:00:00Z", "claim", TASK_ID, 1.0, ACTOR, "", "op", "i", null));

        assertThat(mapper.map(table).events().get(0).itemCount()).isEqualTo(1);
    }

    @Test
    void sampled_item_count_is_kept() {
        Table table = table(REQUEST_COLUMNS,
                row("2026-11-05T10:00:00Z", "claim", TASK_ID, 1.0, ACTOR, "", "op", "i", 5));

        assertThat(mapper.map(table).events().get(0).itemCount()).isEqualTo(5);
    }

    @Test
    void missing_duration_is_null() {
        Table table = table(List.of("timestamp", "kind", "task_id", "itemId"),
                            row("2026-11-05T10:00:00Z", "reconfigure", TASK_ID, "i"));

        assertThat(mapper.map(table).events().get(0).durationMs()).isNull();
    }

    @Test
    void skips_and_counts_rows_without_task_id_or_item_id() {
        Table table = table(REQUEST_COLUMNS,
                            row("2026-11-05T10:00:00Z", "claim", "", 1.0, ACTOR, "", "op", "i1", 1),
                            row("2026-11-05T10:00:00Z", "claim", TASK_ID, 1.0, ACTOR, "", "op", null, 1),
                            row("2026-11-05T10:00:00Z", "claim", TASK_ID, 1.0, ACTOR, "", "op", "i3", 1));

        TelemetryRowMapper.MappedEvents mapped = mapper.map(table);

        assertThat(mapped.skipped()).isEqualTo(2);
        assertThat(mapped.events()).extracting(TelemetryEvent::itemId).containsExactly("i3");
    }

    @Test
    void unknown_kind_is_rejected_by_name() {
        Table table = table(REQUEST_COLUMNS,
                row("2026-11-05T10:00:00Z", "delete", TASK_ID, 1.0, ACTOR, "", "op", "i", 1));

        assertThatThrownBy(() -> mapper.map(table))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unknown telemetry kind: delete");
    }

    @Test
    void empty_table_gives_no_events() {
        assertThat(mapper.map(table(REQUEST_COLUMNS)))
            .isEqualTo(new TelemetryRowMapper.MappedEvents(List.of(), 0));
    }

    private static Table table(List<String> columns, Object[]... rows) {
        List<Table.Column> described = new ArrayList<>();
        columns.forEach(name -> described.add(new Table.Column(name, "string")));
        List<List<Object>> rowValues = Arrays.stream(rows).map(Arrays::asList).toList();
        return new Table("PrimaryResult", described, rowValues);
    }

    private static Object[] row(Object... values) {
        return values;
    }
}
