package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * Answer of the App Insights query API. A non-null error next to the tables means the result is partial.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record QueryResponse(List<Table> tables, Map<String, Object> error) {

    public QueryResponse {
        tables = tables == null ? List.of() : tables;
    }

    /**
     * The first table is the result of the query; an answer without tables is an empty result.
     */
    public Table primaryTable() {
        return tables.isEmpty() ? new Table("PrimaryResult", List.of(), List.of()) : tables.get(0);
    }
}
