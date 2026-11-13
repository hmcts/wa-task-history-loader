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
 * alone, in its own cft_task_db tables: this tool creates nothing there. Everything it works out on the way
 * is kept in the work database, a throwaway PostgreSQL on the operator's machine (see docker-compose.yml).
 */
@Configuration
public class DataSourceConfiguration {

    public static final String PRIMARY = "primary";
    public static final String REPLICA = "replica";
    public static final String WORK = "work";

    @Bean(PRIMARY)
    @ConfigurationProperties("history-loader.primary")
    public HikariDataSource primaryDataSource() {
        HikariDataSource dataSource = pool(PRIMARY);
        refuseWrites(dataSource);
        return dataSource;
    }

    @Bean(REPLICA)
    @ConfigurationProperties("history-loader.replica")
    public HikariDataSource replicaDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(REPLICA);
        if (!properties.getApply().isEnabled()) {
            refuseWrites(dataSource);
        }
        // Never queue behind replication for long: a task that cannot be locked fails and is retried later.
        dataSource.setConnectionInitSql("set lock_timeout = " + properties.getApply().getLockTimeout().toMillis());
        return dataSource;
    }

    @Bean(WORK)
    @ConfigurationProperties("history-loader.work")
    public HikariDataSource workDataSource(LoaderProperties properties) {
        HikariDataSource dataSource = pool(WORK);
        // SQL names the work tables without a schema; the connection says which work area they are in.
        dataSource.setSchema(properties.getWorkSchema());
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
    public NamedParameterJdbcTemplate workJdbc(@Qualifier(WORK) DataSource dataSource) {
        return new NamedParameterJdbcTemplate(dataSource);
    }

    @Bean
    public TransactionTemplate replicaTransaction(@Qualifier(REPLICA) DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Bean
    public TransactionTemplate workTransaction(@Qualifier(WORK) DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private static HikariDataSource pool(String name) {
        HikariDataSource dataSource = DataSourceBuilder.create().type(HikariDataSource.class).build();
        dataSource.setPoolName(name);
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
}
