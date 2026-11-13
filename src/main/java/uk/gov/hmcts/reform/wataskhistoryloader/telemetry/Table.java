package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * One result table: rows are positional, so read them through the column names.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Table(String name, List<Column> columns, List<List<Object>> rows) {

    public Table {
        columns = columns == null ? List.of() : columns;
        rows = rows == null ? List.of() : rows;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Column(String name, String type) {
    }
}
