package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CaseIdsTest {

    @TempDir
    private Path directory;

    @Test
    void readsACsvFileWithAHeaderAndAnEmptySecondColumn() throws IOException {
        Path file = file("cases.csv", "Case ID,\n1700000000000001,\n1700000000000002,\n");

        assertThat(CaseIds.readFrom(file)).containsExactly("1700000000000001", "1700000000000002");
    }

    @Test
    void readsATsvFileWithQuotesOtherColumnsAndWindowsLineEnds() throws IOException {
        Path file = file("cases.tsv",
                         "Case ID\tReported state\r\n\"1700000000000001\"\tCompleted\r\n1700000000000002\tOpen\r\n");

        assertThat(CaseIds.readFrom(file)).containsExactly("1700000000000001", "1700000000000002");
    }

    @Test
    void keepsEachCaseIdOnceInTheOrderOfTheFile() throws IOException {
        Path file = file("cases.csv", "1700000000000002\n1700000000000001\n1700000000000002\n");

        assertThat(CaseIds.readFrom(file)).containsExactly("1700000000000002", "1700000000000001");
    }

    @Test
    void leavesOutNumbersThatAreNotSixteenDigitsLong() throws IOException {
        Path file = file("cases.csv", "170000000000001,12\n17000000000000011\n1700000000000001,2026\n");

        assertThat(CaseIds.readFrom(file)).containsExactly("1700000000000001");
    }

    @Test
    void failsWhenTheFileHoldsNoCaseId() throws IOException {
        Path file = file("cases.csv", "Case ID\n1.70E+15\n");

        assertThatThrownBy(() -> CaseIds.readFrom(file))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("No case id")
            .hasMessageContaining(file.toString());
    }

    @Test
    void failsWhenTheFileCannotBeRead() {
        Path missing = directory.resolve("missing.csv");

        assertThatThrownBy(() -> CaseIds.readFrom(missing))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining(missing.toString());
    }

    private Path file(String name, String content) throws IOException {
        return Files.writeString(directory.resolve(name), content);
    }
}
