package uk.gov.hmcts.reform.wataskhistoryloader;

import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

/**
 * One step of the restore. Exactly one step runs per start of the application.
 */
public interface LoaderStep {

    LoaderProperties.Command command();

    void run();
}
