package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a query result into events. Columns are read by name because the query decides their order.
 */
@Component
public class TelemetryRowMapper {

    /**
     * Events ready to store, and how many rows were left out.
     *
     * @param skipped rows that had no task id or no App Insights item id and so cannot be stored
     */
    public record MappedEvents(List<TelemetryEvent> events, int skipped) {
    }

    public MappedEvents map(Table table) {
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 0; i < table.columns().size(); i++) {
            columns.put(table.columns().get(i).name(), i);
        }
        List<TelemetryEvent> events = new ArrayList<>(table.rows().size());
        int skipped = 0;
        for (List<Object> row : table.rows()) {
            TelemetryEvent event = toEvent(columns, row);
            if (event == null) {
                skipped++;
            } else {
                events.add(event);
            }
        }
        return new MappedEvents(List.copyOf(events), skipped);
    }

    private TelemetryEvent toEvent(Map<String, Integer> columns, List<Object> row) {
        TelemetryKind kind = kindOf(text(columns, row, "kind"));
        String taskId = text(columns, row, "task_id");
        String itemId = text(columns, row, "itemId");
        if (taskId == null || itemId == null) {
            return null;
        }
        Object duration = value(columns, row, "duration");
        Object itemCount = value(columns, row, "itemCount");
        return new TelemetryEvent(
            kind,
            itemId,
            taskId,
            parseUtc(text(columns, row, "timestamp")),
            duration instanceof Number number ? number.doubleValue() : null,
            text(columns, row, "actor"),
            text(columns, row, "assignee"),
            text(columns, row, "operation_Id"),
            itemCount instanceof Number number ? number.intValue() : 1);
    }

    private static TelemetryKind kindOf(String kind) {
        if (kind == null) {
            throw new IllegalArgumentException("Unknown telemetry kind: null");
        }
        return switch (kind) {
            case "claim" -> TelemetryKind.CLAIM;
            case "unclaim" -> TelemetryKind.UNCLAIM;
            case "assign" -> TelemetryKind.ASSIGN;
            case "complete" -> TelemetryKind.COMPLETE;
            case "cancel" -> TelemetryKind.CANCEL;
            case "notes" -> TelemetryKind.WARNING;
            case "initiation" -> TelemetryKind.INITIATION;
            case "mark" -> TelemetryKind.MARK_RECONFIGURE;
            case "reconfigure" -> TelemetryKind.RECONFIGURE;
            default -> throw new IllegalArgumentException("Unknown telemetry kind: " + kind);
        };
    }

    private static LocalDateTime parseUtc(String timestamp) {
        if (timestamp == null) {
            throw new IllegalArgumentException("Telemetry row has no timestamp");
        }
        // Instant.parse accepts the 7 fractional digits App Insights emits; the replica keeps microseconds.
        return LocalDateTime.ofInstant(Instant.parse(timestamp), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private static String text(Map<String, Integer> columns, List<Object> row, String column) {
        Object value = value(columns, row, column);
        if (value == null || value.toString().isEmpty()) {
            return null;
        }
        return value.toString();
    }

    private static Object value(Map<String, Integer> columns, List<Object> row, String column) {
        Integer index = columns.get(column);
        return index == null || index >= row.size() ? null : row.get(index);
    }
}
