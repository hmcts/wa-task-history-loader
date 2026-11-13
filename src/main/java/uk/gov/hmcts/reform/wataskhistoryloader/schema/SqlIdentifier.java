package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Column names read from the replica's catalog are written into the statements that insert and update its
 * rows. A name cannot be a bind parameter, so each one is checked before it gets there.
 */
public final class SqlIdentifier {

    private static final Pattern PLAIN = Pattern.compile("[a-z_][a-z0-9_]*");

    private SqlIdentifier() {
    }

    public static String quote(String identifier) {
        if (identifier == null || !PLAIN.matcher(identifier).matches()) {
            throw new IllegalArgumentException(
                "Column name is not a plain lower-case identifier and cannot be used in SQL: " + identifier);
        }
        return '"' + identifier + '"';
    }

    public static String quoteAll(List<String> identifiers) {
        return identifiers.stream().map(SqlIdentifier::quote).collect(Collectors.joining(", "));
    }
}
