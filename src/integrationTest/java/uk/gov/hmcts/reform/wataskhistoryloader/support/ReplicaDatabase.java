package uk.gov.hmcts.reform.wataskhistoryloader.support;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Target;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A throwaway PostgreSQL 14 with the real replica schema of wa-task-management-api: the migrations under
 * src/integrationTest/resources/replica-schema are a copy of that repository's
 * src/main/resources/dbreplica/migration (commit 8ca68f4e), run in version order.
 *
 * <p>The same server also carries a second database, {@link #PRIMARY_DB}, standing in for the primary. It
 * has only the tasks table, with the same columns as the replica's. A third, {@link #LOCAL_REPLICA_DB}, is
 * the local replica of a trial: the replica schema again, and no rows.
 *
 * <p>The work database is a server of its own, as it is for an operator: the image docker-compose.yml
 * starts, with one empty database, {@link #WORK_DB}. Nothing in it can be reached from the replica, so a
 * statement that expects a work table there fails.
 *
 * <p>The two containers are shared by every integration test; call {@link #reset} at the start of a test.
 */
public final class ReplicaDatabase {

    public static final String PRIMARY_DB = "cft_task_db";
    public static final String WORK_DB = "task_history_work";

    public static final String LOCAL_REPLICA_DB = "cft_task_db_local";

    private static final String REPLICA_DB = "cft_task_db_replica";
    private static final String TASK_TABLES = """
        truncate cft_task_db.tasks, cft_task_db.task_history, cft_task_db.reportable_task,
                 cft_task_db.task_assignments restart identity""";

    private static final Pattern VERSION = Pattern.compile("V(\\d+)\\.(\\d+)\\.(\\d+)__.*\\.sql");

    @SuppressWarnings("resource") // lives for the whole test JVM; Testcontainers' reaper removes it
    private static final PostgreSQLContainer<?> CONTAINER = new PostgreSQLContainer<>("postgres:14")
        .withDatabaseName(REPLICA_DB)
        .withUsername("postgres")
        .withPassword("postgres")
        // Lets tests create a logical replication slot, as the real primary has.
        .withCommand("postgres", "-c", "wal_level=logical");

    @SuppressWarnings("resource")
    private static final PostgreSQLContainer<?> WORK_CONTAINER = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName(WORK_DB)
        .withUsername("loader")
        .withPassword("loader");

    private static final Map<String, HikariDataSource> WORK_AREAS = new ConcurrentHashMap<>();

    private static HikariDataSource replica;
    private static HikariDataSource localReplica;
    private static HikariDataSource primary;
    private static HikariDataSource work;

    private ReplicaDatabase() {
    }

    public static synchronized HikariDataSource replica() {
        start();
        return replica;
    }

    public static synchronized HikariDataSource primary() {
        start();
        return primary;
    }

    /**
     * The work database as the application connects to it: with the given schema as its work area.
     */
    public static HikariDataSource work(String schema) {
        start();
        return WORK_AREAS.computeIfAbsent(schema, name -> {
            HikariDataSource dataSource = dataSource(WORK_CONTAINER, WORK_DB, 2);
            dataSource.setSchema(name);
            return dataSource;
        });
    }

    public static JdbcTemplate replicaJdbc() {
        return new JdbcTemplate(replica());
    }

    public static JdbcTemplate primaryJdbc() {
        return new JdbcTemplate(primary());
    }

    public static synchronized JdbcTemplate localReplicaJdbc() {
        start();
        return new JdbcTemplate(localReplica);
    }

    /**
     * The work database with no work area chosen: name its tables with their schema.
     */
    public static synchronized JdbcTemplate workJdbc() {
        start();
        return new JdbcTemplate(work);
    }

    /**
     * Points an application context at the databases, with the given schema as its work area. APPLY and
     * ROLLBACK write to the replica.
     */
    public static void connect(DynamicPropertyRegistry registry, String workSchema) {
        connect(registry, workSchema, Target.REPLICA);
    }

    /**
     * Points an application context at the databases, with the given schema as its work area and the given
     * database as the one APPLY and ROLLBACK write to.
     */
    public static void connect(DynamicPropertyRegistry registry, String workSchema, Target target) {
        start();
        connect(registry, "primary", CONTAINER, PRIMARY_DB);
        connect(registry, "replica", CONTAINER, REPLICA_DB);
        connect(registry, "local-replica", CONTAINER, LOCAL_REPLICA_DB);
        connect(registry, "work", WORK_CONTAINER, WORK_DB);
        registry.add("history-loader.work-schema", () -> workSchema);
        registry.add("history-loader.apply.target", target::name);
    }

    private static void connect(DynamicPropertyRegistry registry, String name, PostgreSQLContainer<?> server,
                                String database) {
        registry.add("history-loader." + name + ".jdbc-url", () -> jdbcUrl(server, database));
        registry.add("history-loader." + name + ".username", server::getUsername);
        registry.add("history-loader." + name + ".password", server::getPassword);
    }

    /**
     * Empties every task table on the replica, the local replica and the primary, and drops the given work
     * schemas.
     */
    public static void reset(String... workSchemas) {
        JdbcTemplate workJdbc = workJdbc();
        for (String schema : workSchemas) {
            workJdbc.execute("drop schema if exists " + schema + " cascade");
        }
        // TRUNCATE does not fire the row triggers on tasks.
        replicaJdbc().execute(TASK_TABLES);
        localReplicaJdbc().execute(TASK_TABLES);
        primaryJdbc().execute("truncate cft_task_db.tasks");
    }

    private static synchronized void start() {
        if (replica != null) {
            return;
        }
        Startables.deepStart(CONTAINER, WORK_CONTAINER).join();
        work = dataSource(WORK_CONTAINER, WORK_DB, 2);
        replica = replicaSchemaDataSource(REPLICA_DB, 4);
        JdbcTemplate replicaJdbc = new JdbcTemplate(replica);
        replicaJdbc.execute("create role reader");
        buildReplicaSchema(replicaJdbc);

        replicaJdbc.execute("create database " + LOCAL_REPLICA_DB);
        localReplica = replicaSchemaDataSource(LOCAL_REPLICA_DB, 2);
        buildReplicaSchema(new JdbcTemplate(localReplica));

        replicaJdbc.execute("create database " + PRIMARY_DB);
        primary = dataSource(CONTAINER, PRIMARY_DB, 4);
        JdbcTemplate primaryJdbc = new JdbcTemplate(primary);
        primaryJdbc.execute("create schema cft_task_db");
        primaryJdbc.execute(primaryTasksDdl(replicaJdbc));
    }

    private static HikariDataSource replicaSchemaDataSource(String database, int connections) {
        HikariDataSource dataSource = dataSource(CONTAINER, database, connections);
        // The migrations name several tables without their schema, as Flyway's default schema allows.
        dataSource.setConnectionInitSql("set search_path = cft_task_db, public");
        return dataSource;
    }

    private static void buildReplicaSchema(JdbcTemplate jdbc) {
        jdbc.execute("create schema cft_task_db");
        for (Resource migration : migrations()) {
            jdbc.execute(read(migration)
                             .replace("${dbReplicaUserName}", "postgres")
                             .replace("${dbReaderUsername}", "reader"));
        }
    }

    private static String jdbcUrl(PostgreSQLContainer<?> server, String database) {
        return server.getJdbcUrl().replace("/" + server.getDatabaseName(), "/" + database);
    }

    private static HikariDataSource dataSource(PostgreSQLContainer<?> server, String database, int connections) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(jdbcUrl(server, database));
        dataSource.setUsername(server.getUsername());
        dataSource.setPassword(server.getPassword());
        dataSource.setMaximumPoolSize(connections);
        dataSource.setMinimumIdle(0);
        return dataSource;
    }

    /**
     * The primary's tasks table: the replica's columns without the replica-only refresh marker.
     */
    private static String primaryTasksDdl(JdbcTemplate replicaJdbc) {
        List<String> columns = replicaJdbc.queryForList("""
            select format('%I %s%s', column_name,
                          case when data_type = 'ARRAY' then udt_name::regtype::text else data_type end,
                          case when is_nullable = 'NO' then ' not null' else '' end)
            from information_schema.columns
            where table_schema = 'cft_task_db' and table_name = 'tasks'
              and column_name <> 'report_refresh_request_time'
            order by ordinal_position""", String.class);
        return "create table cft_task_db.tasks (" + String.join(", ", columns) + ", primary key (task_id))";
    }

    private static List<Resource> migrations() {
        try {
            Resource[] found = new PathMatchingResourcePatternResolver()
                .getResources("classpath:replica-schema/V*.sql");
            return Arrays.stream(found)
                .sorted(Comparator.comparing(ReplicaDatabase::version))
                .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long version(Resource migration) {
        Matcher matcher = VERSION.matcher(String.valueOf(migration.getFilename()));
        if (!matcher.matches()) {
            throw new IllegalStateException("Unexpected migration file name: " + migration.getFilename());
        }
        return Long.parseLong(matcher.group(1)) * 1_000_000
            + Long.parseLong(matcher.group(2)) * 1_000
            + Long.parseLong(matcher.group(3));
    }

    private static String read(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
