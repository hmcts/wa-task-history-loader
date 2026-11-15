package uk.gov.hmcts.reform.wataskhistoryloader.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaDatabaseTest {

    private static final String HISTORY_TRIGGERS = """
        select count(*) from pg_trigger
        where tgrelid = 'cft_task_db.tasks'::regclass and not tgisinternal and tgenabled = 'A'""";

    @Test
    void replicaHasTheRealHistoryTriggers() {
        assertThat(ReplicaDatabase.replicaJdbc().queryForObject(HISTORY_TRIGGERS, Integer.class)).isEqualTo(5);
    }

    @Test
    void localReplicaInTheWorkDatabaseHasTheRealHistoryTriggers() {
        assertThat(ReplicaDatabase.localReplicaJdbc().queryForObject(HISTORY_TRIGGERS, Integer.class)).isEqualTo(5);
    }

    @Test
    void primaryHasTheTasksTable() {
        Integer columns = ReplicaDatabase.primaryJdbc().queryForObject("""
            select count(*) from information_schema.columns
            where table_schema = 'cft_task_db' and table_name = 'tasks'""", Integer.class);

        assertThat(columns).isEqualTo(43);
    }
}
