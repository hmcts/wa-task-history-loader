package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.sql.SQLException;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkSchemaTest {

    private final DataSource work = mock(DataSource.class);
    private final LoaderProperties properties = new LoaderProperties();

    @BeforeEach
    void setUp() {
        properties.setWorkSchema("history_work");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
        "", "Upper_case", "dotted.name", "\"quoted\"", "1starts_with_digit", "has space", "semi;colon",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsANameThatIsNotAPlainLowerCaseIdentifier(String name) {
        properties.setWorkSchema(name);

        assertThatThrownBy(() -> new WorkSchema(properties, work))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("The work schema must be a plain lower-case identifier, but was: " + name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cft_task_db", "analytics", "public"})
    void rejectsTheSchemasThatAreNotAWorkArea(String name) {
        properties.setWorkSchema(name);

        assertThatThrownBy(() -> new WorkSchema(properties, work))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("The work schema must not be " + name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SNAPSHOT", "EXTRACT", "PLAN", "REPORT", "APPLY", "ROLLBACK"})
    void theRestoreStepsWorkInTheWorkSchema(LoaderProperties.Command command) {
        properties.setCommand(command);
        properties.setBacktestWorkSchema("history_backtest");

        assertThat(new WorkSchema(properties, work).name()).isEqualTo("history_work");
    }

    @Test
    void backtestWorksInItsOwnSchemaSoItNeverTouchesARestore() {
        properties.setCommand(LoaderProperties.Command.BACKTEST);
        properties.setBacktestWorkSchema("history_backtest");

        assertThat(new WorkSchema(properties, work).name()).isEqualTo("history_backtest");
    }

    @Test
    void acceptsANameOfTheLongestAllowedLength() {
        String longest = "a".repeat(63);
        properties.setWorkSchema(longest);

        assertThat(new WorkSchema(properties, work).name()).isEqualTo(longest);
    }

    @Test
    void tellsTheOperatorWhereToLookWhenTheWorkDatabaseCannotBeReached() throws SQLException {
        when(work.getConnection()).thenThrow(new SQLException("Connection refused"));

        assertThatThrownBy(() -> new WorkSchema(properties, work).create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("check that Docker is running");
    }
}
