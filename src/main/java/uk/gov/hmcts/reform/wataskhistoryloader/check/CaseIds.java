package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Reads the case ids to check from a file. A case id is a number of exactly 16 digits, and that is all that is
 * looked for, so the file can be CSV or TSV, with or without a header, quotes or other columns.
 */
final class CaseIds {

    private static final Pattern CASE_ID = Pattern.compile("(?<!\\d)\\d{16}(?!\\d)");

    private CaseIds() {
    }

    /**
     * Each case id once, in the order of the file.
     */
    static List<String> readFrom(Path file) {
        String content;
        try {
            content = Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the case ids from " + file, e);
        }
        List<String> caseIds = CASE_ID.matcher(content).results().map(MatchResult::group).distinct().toList();
        if (caseIds.isEmpty()) {
            throw new IllegalStateException("No case id, a number of 16 digits, was found in " + file);
        }
        return caseIds;
    }
}
