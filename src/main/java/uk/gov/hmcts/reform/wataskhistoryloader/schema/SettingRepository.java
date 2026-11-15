package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * Small facts one step leaves for the next, such as the moment the primary was read.
 */
@Repository
public class SettingRepository {

    public static final String AS_OF = "as_of";
    /** The primary's write-ahead log position just after it was read. */
    public static final String SNAPSHOT_LSN = "snapshot_lsn";
    /** The database APPLY last wrote to from this work area. */
    public static final String APPLY_TARGET = "apply_target";

    private final NamedParameterJdbcTemplate workJdbc;

    public SettingRepository(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc) {
        this.workJdbc = workJdbc;
    }

    public void put(String name, String value) {
        workJdbc.update("""
            insert into setting (name, value) values (:name, :value)
            on conflict (name) do update set value = excluded.value""",
            Map.of("name", name, "value", value));
    }

    public Optional<String> find(String name) {
        return workJdbc.queryForList(
            "select value from setting where name = :name", Map.of("name", name), String.class)
            .stream().findFirst();
    }

    public void putAsOf(LocalDateTime asOf) {
        put(AS_OF, asOf.toString());
    }

    public Optional<LocalDateTime> findAsOf() {
        return find(AS_OF).map(LocalDateTime::parse);
    }
}
