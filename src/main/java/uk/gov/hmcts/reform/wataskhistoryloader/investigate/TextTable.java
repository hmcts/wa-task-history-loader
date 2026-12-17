package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * An App Insights result as lines of text with aligned columns, for a report a person reads.
 */
final class TextTable {

    static final int MAX_CELL = 170;
    static final String NOTHING = "Nothing found.";

    private static final String GAP = "  ";
    private static final Pattern LINE_BREAKS = Pattern.compile("\\s+");
    /** Task Management logs the database URLs it builds a subscription from; a password must never be copied on. */
    private static final Pattern PASSWORD = Pattern.compile("(?i)(password=)[^&\\s]*");
    private static final Pattern TIME =
        Pattern.compile("(\\d{4}-\\d{2}-\\d{2})T(\\d{2}:\\d{2}:\\d{2})(\\.\\d{1,3})?\\d*Z");

    private TextTable() {
    }

    static List<String> lines(Table table) {
        if (table.rows().isEmpty()) {
            return List.of(NOTHING);
        }
        List<List<String>> cells = new ArrayList<>();
        cells.add(table.columns().stream().map(Table.Column::name).toList());
        table.rows().forEach(row -> cells.add(row.stream().map(TextTable::text).toList()));

        int[] widths = new int[table.columns().size()];
        for (List<String> row : cells) {
            for (int i = 0; i < Math.min(widths.length, row.size()); i++) {
                widths[i] = Math.max(widths[i], row.get(i).length());
            }
        }
        List<String> lines = new ArrayList<>();
        for (List<String> row : cells) {
            lines.add(line(row, widths));
        }
        lines.add(1, rule(widths));
        return lines;
    }

    private static String line(List<String> row, int[] widths) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < Math.min(widths.length, row.size()); i++) {
            line.append(row.get(i)).append(" ".repeat(widths[i] - row.get(i).length())).append(GAP);
        }
        return line.toString().stripTrailing();
    }

    private static String rule(int[] widths) {
        StringBuilder rule = new StringBuilder();
        for (int width : widths) {
            rule.append("-".repeat(width)).append(GAP);
        }
        return rule.toString().stripTrailing();
    }

    /**
     * A value as one short piece of text: times without the T and Z, whole numbers without a fraction.
     */
    static String text(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Double number && number == Math.rint(number) && Math.abs(number) < 1e15) {
            return String.valueOf(number.longValue());
        }
        String text = LINE_BREAKS.matcher(String.valueOf(value)).replaceAll(" ").strip();
        text = TIME.matcher(text).replaceAll("$1 $2$3");
        text = PASSWORD.matcher(text).replaceAll("$1***");
        return text.length() > MAX_CELL ? text.substring(0, MAX_CELL - 1) + "…" : text;
    }
}
