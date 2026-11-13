package uk.gov.hmcts.reform.wataskhistoryloader.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaDatabaseTest {

    @Test
    void replicaHasTheRealHistoryTriggers() {
        Integer triggers = ReplicaDatabase.replicaJdbc().queryForObject("""
            select count(*) from pg_trigger
            where tgrelid = 'cft_task_db.tasks'::regclass and not tgisinternal and tgenabled = 'A'""",
            Integer.class);

        assertThat(triggers).isEqualTo(5);
    }

    @Test
    void primaryHasTheTasksTable() {
        Integer columns = ReplicaDatabase.primaryJdbc().queryForObject("""
            select count(*) from information_schema.columns
            where table_schema = 'cft_task_db' and table_name = 'tasks'""", Integer.class);

        assertThat(columns).isEqualTo(43);
    }

    @Test
    void workDatabaseHoldsNoneOfTheTaskTables() {
        Integer taskSchemas = ReplicaDatabase.workJdbc().queryForObject(
            "select count(*) from information_schema.schemata where schema_name = 'cft_task_db'", Integer.class);

        assertThat(taskSchemas).isZero();
    }
}
