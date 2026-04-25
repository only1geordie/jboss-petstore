package com.acme.petshop.util;

import java.util.List;

/**
 * Search index over the audit events collection.
 *
 * The implementation is Amazon OpenSearch Service — DocumentDB has no
 * {@code $text} operator, so the Mongo → DocumentDB Migration Guide
 * mandates dual-write of search-relevant fields to OpenSearch and
 * foreign-key fetch back into DocumentDB.
 *
 * Returns the list of audit document {@code _id}s matching the query,
 * ordered by relevance score descending. Hydration of full documents is
 * the caller's responsibility — keeps the search shard small.
 */
public interface AuditSearchClient {

    /** Index a single audit event under its DocumentDB {@code _id}. */
    void index(String docId, String event, String payload, long timestampMillis);

    /** Search the audit index. Returns DocumentDB {@code _id}s, most relevant first. */
    List<String> search(String query, int maxResults);
}
