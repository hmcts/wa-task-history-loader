package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlIdentifierTest {

    @Test
    void quotesAPlainColumnName() {
        assertThat(SqlIdentifier.quote("last_updated_timestamp")).isEqualTo("\"last_updated_timestamp\"");
    }

    @Test
    void quotesAndJoinsColumnsInOrder() {
        assertThat(SqlIdentifier.quoteAll(List.of("task_id", "created"))).isEqualTo("\"task_id\", \"created\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Task", "task id", "task\"id", "1task", "task;drop", "tâsk", "a-b"})
    void rejectsNamesThatAreNotPlainLowerCaseIdentifiers(String name) {
        assertThatThrownBy(() -> SqlIdentifier.quote(name))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Column name is not a plain lower-case identifier and cannot be used in SQL: " + name);
    }

    @Test
    void rejectsAMissingName() {
        assertThatThrownBy(() -> SqlIdentifier.quote(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("null");
    }
}
