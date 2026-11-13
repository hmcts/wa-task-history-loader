package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;
import org.postgresql.copy.CopyManager;
import org.postgresql.copy.CopyOut;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Brings rows from the primary or the replica into a work table. They are streamed with COPY, one row at a
 * time, so memory use does not depend on how many there are, and the other database is only ever read.
 */
@Component
public class WorkTableCopier {

    private static final DateTimeFormatter LITERAL_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT);

    private final DataSource work;
    private final JdbcTemplate workJdbc;
    private final TransactionTemplate workTransaction;
    private final LoaderProperties properties;

    public WorkTableCopier(@Qualifier(DataSourceConfiguration.WORK) DataSource work,
                           @Qualifier("workTransaction") TransactionTemplate workTransaction,
                           LoaderProperties properties) {
        this.work = work;
        this.workJdbc = new JdbcTemplate(work);
        this.workTransaction = workTransaction;
        this.properties = properties;
    }

    /**
     * COPY takes no bind parameters, so a query passed to {@link #replace} states its times as literals,
     * rendered here from typed values with a fixed format.
     */
    public static String literal(LocalDateTime time) {
        return "'" + LITERAL_FORMAT.format(time) + "'::timestamp";
    }

    /**
     * Replaces the content of a work table with the rows a query returns on another database, and returns
     * how many there were. The query must select the table's columns in the table's order.
     *
     * <p>The table changes all at once or, when the copy fails, not at all. Called inside a work transaction,
     * the replacement is part of that transaction.
     */
    public long replace(String table, DataSource source, String query) {
        Long copied = workTransaction.execute(status -> {
            workJdbc.execute("truncate " + table);
            return copy(source, "COPY (" + query + ") TO STDOUT", "COPY " + table + " FROM STDIN");
        });
        return Objects.requireNonNull(copied);
    }

    private long copy(DataSource source, String copyOut, String copyIn) {
        Connection workConnection = DataSourceUtils.getConnection(work);
        try (Connection sourceConnection = source.getConnection()) {
            sourceConnection.setReadOnly(true);
            // A transaction of its own, so the timeout set for the copy ends with it and does not stay on the
            // pooled connection. The pool rolls it back if the copy fails.
            sourceConnection.setAutoCommit(false);
            try (Statement timeout = sourceConnection.createStatement()) {
                timeout.execute("set local statement_timeout = " + properties.getCopyTimeout().toMillis());
            }
            CopyManager from = sourceConnection.unwrap(PGConnection.class).getCopyAPI();
            CopyManager to = workConnection.unwrap(PGConnection.class).getCopyAPI();
            long copied = stream(from.copyOut(copyOut), to, copyIn);
            sourceConnection.commit();
            return copied;
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Copying rows into the work database", copyOut, e);
        } finally {
            DataSourceUtils.releaseConnection(workConnection, work);
        }
    }

    private static long stream(CopyOut rows, CopyManager to, String copyIn) throws SQLException {
        CopyIn sink = null;
        try {
            sink = to.copyIn(copyIn);
            byte[] row = rows.readFromCopy();
            while (row != null) {
                sink.writeToCopy(row, 0, row.length);
                row = rows.readFromCopy();
            }
            return sink.endCopy();
        } finally {
            if (sink != null && sink.isActive()) {
                sink.cancelCopy();
            }
            if (rows.isActive()) {
                rows.cancelCopy();
            }
        }
    }
}
