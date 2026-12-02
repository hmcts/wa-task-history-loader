package uk.gov.hmcts.reform.wataskhistoryloader.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * Three databases. The primary is only ever read. The replica is read, and changed by APPLY and ROLLBACK
 * alone, in its own cft_task_db tables: this tool creates nothing there. Everything the tool works out on the
 * way is kept in the work database, a throwaway PostgreSQL on the operator's machine (see docker-compose.yml).
 *
 * <p>The local replica is the replica schema, cft_task_db, in the work database. In a trial it takes the changes
 * of APPLY and ROLLBACK in the replica's place, and the replica is only read. It has a pool of its own, so it
 * commits apart from the work schema, as the replica does.
 *
 * <p>Pool sizes are set here, not in application.yaml: a size given there would replace the one set here.
 */
@Configuration
public class DataSourceConfiguration {

    public static final String PRIMARY = "primary";
    public static final String REPLICA = "replica";
    public static final String LOCAL_REPLICA = "localReplica";
    public static final String WORK = "work";

    @Bean(PRIMARY)
    @ConfigurationProperties("history-loader.primary")
    public HikariDataSource primaryDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(PRIMARY, 2, properties);
        refuseWrites(dataSource);
        return dataSource;
    }

    @Bean(REPLICA)
    @ConfigurationProperties("history-loader.replica")
    public HikariDataSource replicaDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(REPLICA, 2, properties);
        if (!properties.getApply().isRealReplica()) {
            refuseWrites(dataSource);
        }
        waitBrieflyForLocks(dataSource, properties);
        return dataSource;
    }

    @Bean(LOCAL_REPLICA)
    @ConfigurationProperties("history-loader.work")
    public HikariDataSource localReplicaDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(LOCAL_REPLICA, 4, properties);
        waitBrieflyForLocks(dataSource, properties);
        return dataSource;
    }

    @Bean(WORK)
    @ConfigurationProperties("history-loader.work")
    public HikariDataSource workDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(WORK, 4, properties);
        // SQL names the work tables without a schema; the connection says which work area they are in.
        dataSource.setSchema(properties.workSchemaInUse());
        return dataSource;
    }

    @Bean
    public NamedParameterJdbcTemplate primaryJdbc(@Qualifier(PRIMARY) DataSource dataSource) {
        return new NamedParameterJdbcTemplate(dataSource);
    }

    @Bean
    public NamedParameterJdbcTemplate replicaJdbc(@Qualifier(REPLICA) DataSource dataSource) {
        return new NamedParameterJdbcTemplate(dataSource);
    }

    @Bean
    public NamedParameterJdbcTemplate localReplicaJdbc(@Qualifier(LOCAL_REPLICA) DataSource dataSource) {
        return new NamedParameterJdbcTemplate(dataSource);
    }

    @Bean
    public NamedParameterJdbcTemplate workJdbc(@Qualifier(WORK) DataSource dataSource) {
        return new NamedParameterJdbcTemplate(dataSource);
    }

    @Bean
    public TransactionTemplate replicaTransaction(@Qualifier(REPLICA) DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Bean
    public TransactionTemplate localReplicaTransaction(@Qualifier(LOCAL_REPLICA) DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Bean
    public TransactionTemplate workTransaction(@Qualifier(WORK) DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * The database APPLY and ROLLBACK change: the replica, or in a trial the local replica in its place.
     */
    @Bean
    public NamedParameterJdbcTemplate targetJdbc(
        LoaderProperties properties,
        @Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc,
        @Qualifier("localReplicaJdbc") NamedParameterJdbcTemplate localReplicaJdbc) {
        return properties.getApply().isRealReplica() ? replicaJdbc : localReplicaJdbc;
    }

    @Bean
    public TransactionTemplate targetTransaction(
        LoaderProperties properties,
        @Qualifier("replicaTransaction") TransactionTemplate replicaTransaction,
        @Qualifier("localReplicaTransaction") TransactionTemplate localReplicaTransaction) {
        return properties.getApply().isRealReplica() ? replicaTransaction : localReplicaTransaction;
    }

    /**
     * A worker of APPLY or ROLLBACK can hold a connection of every pool at once until its task commits, so no
     * pool has fewer connections than there are workers.
     */
    private static HikariDataSource pool(String name, int connections, LoaderProperties properties) {
        HikariDataSource dataSource = DataSourceBuilder.create().type(HikariDataSource.class).build();
        dataSource.setPoolName(name);
        dataSource.setMaximumPoolSize(Math.max(connections, properties.getApply().getWorkers()));
        // Connect on first use, so a step does not need the databases it never touches to be reachable.
        dataSource.setInitializationFailTimeout(-1);
        return dataSource;
    }

    /**
     * Makes the database itself reject every write on these connections. Without the driver setting, read-only
     * is only enforced inside an explicit transaction.
     */
    private static void refuseWrites(HikariDataSource dataSource) {
        dataSource.setReadOnly(true);
        dataSource.addDataSourceProperty("readOnlyMode", "always");
    }

    /**
     * Never queue behind replication for long: a task that cannot be locked fails and is retried later.
     */
    private static void waitBrieflyForLocks(HikariDataSource dataSource, LoaderProperties properties) {
        dataSource.setConnectionInitSql("set lock_timeout = " + properties.getApply().getLockTimeout().toMillis());
    }
}
