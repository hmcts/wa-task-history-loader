package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

/**
 * One question put to App Insights: what it is about, how to read the answer, and the Kusto query that answers it.
 */
record Probe(String title, String reading, String kql) {
}
