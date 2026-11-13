package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Copies between two real databases: the rows come from the replica's server and land in the work database.
 */
class WorkTableCopierIntegrationTest {

    private static final String SCHEMA = "copier_it";
    private static final String ONE_ROW = "select '%s', '{}'::jsonb";
    private static final String SLOW_ROW = "select '%s', jsonb_build_object('slept', pg_sleep(0.5)::text)";

    private final HikariDataSource source = ReplicaDatabase.replica();
    private final JdbcTemplate work = ReplicaDatabase.workJdbc();
    private final LoaderProperties properties = new LoaderProperties();
    private TransactionTemplate workTransaction;
    private WorkTableCopier copier;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset(SCHEMA);
        properties.setWorkSchema(SCHEMA);
        HikariDataSource workArea = ReplicaDatabase.work(SCHEMA);
        new WorkSchema(properties, workArea).create();
        workTransaction = new TransactionTemplate(new DataSourceTransactionManager(workArea));
        copier = new WorkTableCopier(workArea, workTransaction, properties);
    }

    @Test
    void replacesWhatTheTableHeldWithTheRowsOfTheQuery() {
        copier.replace("primary_task", source, ONE_ROW.formatted("old"));

        long copied = copier.replace("primary_task", source,
                                     "select n::text, jsonb_build_object('n', n) from generate_series(1, 3) n");

        assertThat(copied).isEqualTo(3);
        assertThat(work.queryForList("select task_id, data ->> 'n' as n from copier_it.primary_task order by 1"))
            .extracting(row -> row.get("task_id"), row -> row.get("n"))
            .containsExactly(tuple("1"), tuple("2"), tuple("3"));
    }

    @Test
    void queryWithNoRowsEmptiesTheTable() {
        copier.replace("primary_task", source, ONE_ROW.formatted("old"));

        assertThat(copier.replace("primary_task", source, ONE_ROW.formatted("none") + " where false")).isZero();

        assertThat(taskIds()).isEmpty();
    }

    @Test
    void copyThatFailsPartWayLeavesTheTableAsItWas() {
        copier.replace("primary_task", source, ONE_ROW.formatted("kept"));

        assertThatThrownBy(() -> copier.replace(
            "primary_task", source,
            "select n::text, jsonb_build_object('n', 1 / (n - 50000)) from generate_series(1, 100000) n"))
            .hasMessageContaining("division by zero");

        assertThat(taskIds()).containsExactly("kept");
    }

    @Test
    void insideAWorkTransactionTheReplacementIsUndoneWithIt() {
        copier.replace("primary_task", source, ONE_ROW.formatted("kept"));

        workTransaction.executeWithoutResult(status -> {
            copier.replace("primary_task", source, ONE_ROW.formatted("new"));
            status.setRollbackOnly();
        });

        assertThat(taskIds()).containsExactly("kept");
    }

    @Test
    void copyOutlastsTheSourceServersStatementTimeout() {
        try (HikariDataSource strict = sourceWithStatementTimeout("100ms")) {
            properties.setCopyTimeout(Duration.ofSeconds(30));

            long copied = copier.replace("primary_task", strict, SLOW_ROW.formatted("slow"));

            assertThat(copied).isEqualTo(1);
            assertThat(taskIds()).containsExactly("slow");
            // The longer timeout was for the copy alone: the pooled connection is back on the server's.
            assertThat(new JdbcTemplate(strict).queryForObject("show statement_timeout", String.class))
                .isEqualTo("100ms");
        }
    }

    @Test
    void copyThatRunsPastItsTimeoutIsCancelled() {
        copier.replace("primary_task", source, ONE_ROW.formatted("kept"));
        properties.setCopyTimeout(Duration.ofMillis(100));

        assertThatThrownBy(() -> copier.replace("primary_task", source, SLOW_ROW.formatted("slow")))
            .hasMessageContaining("statement timeout");

        assertThat(taskIds()).containsExactly("kept");
    }

    /**
     * The replica's server with a statement timeout every connection starts with, as the production
     * primary's server parameter gives it.
     */
    private HikariDataSource sourceWithStatementTimeout(String timeout) {
        HikariDataSource strict = new HikariDataSource();
        strict.setJdbcUrl(source.getJdbcUrl());
        strict.setUsername(source.getUsername());
        strict.setPassword(source.getPassword());
        strict.setMaximumPoolSize(1);
        strict.setConnectionInitSql("set statement_timeout = '" + timeout + "'");
        return strict;
    }

    private List<String> taskIds() {
        return work.queryForList("select task_id from copier_it.primary_task", String.class);
    }

    private static org.assertj.core.groups.Tuple tuple(String n) {
        return org.assertj.core.groups.Tuple.tuple(n, n);
    }
}
