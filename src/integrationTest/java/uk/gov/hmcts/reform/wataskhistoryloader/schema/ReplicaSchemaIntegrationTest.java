package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.support.ReplicaDatabase;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaSchemaIntegrationTest {

    private final JdbcTemplate localReplica = ReplicaDatabase.localReplicaJdbc();

    @Test
    void buildingItAgainAtTheNextStepChangesNothing() {
        List<String> before = applied();

        new ReplicaSchema(localReplica.getDataSource()).create();

        assertThat(applied()).isEqualTo(before).hasSizeGreaterThan(40);
    }

    private List<String> applied() {
        return localReplica.queryForList("""
            select installed_rank || ' ' || coalesce(version, '') || ' ' || installed_on
            from cft_task_db.flyway_schema_history order by installed_rank""", String.class);
    }
}
