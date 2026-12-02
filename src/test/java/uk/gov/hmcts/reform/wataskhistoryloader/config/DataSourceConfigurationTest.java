package uk.gov.hmcts.reform.wataskhistoryloader.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DataSourceConfigurationTest {

    private final DataSourceConfiguration configuration = new DataSourceConfiguration();
    private final LoaderProperties properties = new LoaderProperties();

    @Test
    void oneWorkerLeavesEachPoolAtItsOwnSize() {
        assertThat(pools()).extracting(HikariDataSource::getMaximumPoolSize).containsExactly(2, 2, 4, 4);
    }

    @Test
    void everyPoolHasAConnectionForEachWorker() {
        properties.getApply().setWorkers(8);

        assertThat(pools()).extracting(HikariDataSource::getMaximumPoolSize).containsExactly(8, 8, 8, 8);
    }

    /** The primary, the replica, the local replica and the work database, none of them connected. */
    private List<HikariDataSource> pools() {
        return List.of(configuration.primaryDataSource(properties), configuration.replicaDataSource(properties),
                       configuration.localReplicaDataSource(properties), configuration.workDataSource(properties));
    }
}
