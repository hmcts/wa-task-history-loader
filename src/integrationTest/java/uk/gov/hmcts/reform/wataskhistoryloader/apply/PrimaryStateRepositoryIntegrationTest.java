package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.sql.Timestamp;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class PrimaryStateRepositoryIntegrationTest {

    private static final LocalDateTime CHANGED = LocalDateTime.parse("2026-11-05T10:00:00.250");

    private final JdbcTemplate primary = ReplicaDatabase.primaryJdbc();
    private PrimaryStateRepository repository;

    @BeforeEach
    void setUp() {
        ReplicaDatabase.reset();
        repository = new PrimaryStateRepository(new NamedParameterJdbcTemplate(ReplicaDatabase.primary()));
    }

    @Test
    void taskIsUnchangedOnlyWhileThePrimaryRowStillCarriesTheGivenTime() {
        insertPrimary("present", CHANGED);
        insertPrimary("never-changed", null);

        assertThat(repository.isUnchanged("present", CHANGED)).isTrue();
        assertThat(repository.isUnchanged("present", CHANGED.minusNanos(1_000))).isFalse();
        assertThat(repository.isUnchanged("present", CHANGED.plusSeconds(1))).isFalse();
        assertThat(repository.isUnchanged("never-changed", CHANGED)).isFalse();
        assertThat(repository.isUnchanged("deleted", CHANGED)).isFalse();
    }

    private void insertPrimary(String taskId, LocalDateTime changed) {
        primary.update("""
            insert into cft_task_db.tasks (task_id, due_date_time, created, priority_date, last_updated_timestamp)
            values (?, ?, ?, ?, ?)""", taskId, Timestamp.valueOf(CHANGED), Timestamp.valueOf(CHANGED),
                       Timestamp.valueOf(CHANGED), changed == null ? null : Timestamp.valueOf(changed));
    }
}
