package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;

import java.util.Map;
import javax.sql.DataSource;

/**
 * The replica schema of wa-task-management-api, cft_task_db: its tables, the triggers on tasks and the report
 * functions. It is built from the copy of the replica migrations under replica-schema, by Flyway, as on the real
 * replica. Built in the work database, it is the local replica.
 */
@Component
public class ReplicaSchema {

    private static final String SCHEMA = "cft_task_db";

    private final DataSource database;

    public ReplicaSchema(@Qualifier(DataSourceConfiguration.LOCAL_REPLICA) DataSource database) {
        this.database = database;
    }

    /**
     * Runs the migrations that have not run yet. Safe to run every time.
     */
    public void create() {
        // The migrations grant to the replication user and to a reader; here both are the login itself.
        String login = new JdbcTemplate(database).queryForObject("select current_user", String.class);
        Flyway.configure()
            .dataSource(database)
            .locations("classpath:replica-schema")
            .defaultSchema(SCHEMA)
            .schemas(SCHEMA)
            .placeholders(Map.of("dbReplicaUserName", login, "dbReaderUsername", login))
            .load()
            .migrate();
    }
}
