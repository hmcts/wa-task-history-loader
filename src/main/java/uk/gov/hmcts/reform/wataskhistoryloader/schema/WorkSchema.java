package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * The schema of the work database that holds every working table of this tool. One schema is one work area,
 * so a back-test and a restore can sit side by side in the same database. Connections to the work database
 * have it as their search path, which is why no other SQL names it.
 */
@Component
@Slf4j
public class WorkSchema {

    private static final Pattern SAFE_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    /** The schemas of the local replica, which shares the work database, and the default one. */
    private static final Set<String> NOT_A_WORK_AREA = Set.of("cft_task_db", "analytics", "public");

    private final String name;
    private final DataSource work;

    public WorkSchema(LoaderProperties properties, @Qualifier(DataSourceConfiguration.WORK) DataSource work) {
        this.name = requireSafeName(properties.workSchemaInUse());
        this.work = work;
    }

    public String name() {
        return name;
    }

    /**
     * Creates the schema and its tables if they are not there yet. Safe to run every time.
     */
    public void create() {
        try {
            new JdbcTemplate(work).execute("create schema if not exists " + name);
        } catch (CannotGetJdbcConnectionException e) {
            throw new IllegalStateException(
                "The work database cannot be reached. A step starts it from docker-compose.yml: check that"
                    + " Docker is running, or point history-loader.work at the database to use.", e);
        }
        new ResourceDatabasePopulator(new ClassPathResource("sql/work_schema.sql")).execute(work);
        log.info("Work schema {} is ready", name);
    }

    private static String requireSafeName(String candidate) {
        if (candidate == null || !SAFE_NAME.matcher(candidate).matches()) {
            throw new IllegalArgumentException(
                "The work schema must be a plain lower-case identifier, but was: " + candidate);
        }
        if (NOT_A_WORK_AREA.contains(candidate)) {
            throw new IllegalArgumentException("The work schema must not be " + candidate);
        }
        return candidate;
    }
}
