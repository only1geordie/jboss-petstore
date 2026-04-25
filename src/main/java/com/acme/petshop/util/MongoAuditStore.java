package com.acme.petshop.util;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.enterprise.context.ApplicationScoped;
import javax.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Audit + session store backed by MongoDB / DocumentDB.
 *
 * Connection URI is resolved at init time from AWS Secrets Manager via
 * {@link SecretsManagerMongoUriProvider} — no DSNs in source, no embedded
 * credentials (Security & IAM Policy; Mongo → DocumentDB Migration Guide).
 *
 * Search is delegated to {@link AuditSearchClient} (Amazon OpenSearch
 * Service) — DocumentDB has no {@code $text}.
 *
 * Diagnostics ({@link #stats()}) come from {@link CloudWatchAuditStatsClient}
 * (CloudWatch custom metric emitted by an EventBridge-Scheduler -> Lambda
 * sampler). DocumentDB has no {@code $collStats}.
 */
@ApplicationScoped
public class MongoAuditStore {

    private static final Logger LOG = LoggerFactory.getLogger(MongoAuditStore.class);
    private static final int DEFAULT_SEARCH_LIMIT = 100;

    private final SecretsManagerMongoUriProvider uriProvider;
    private final AuditSearchClient searchClient;
    private final CloudWatchAuditStatsClient statsClient;

    private MongoClient client;
    private MongoCollection<Document> audit;

    @Inject
    public MongoAuditStore(final SecretsManagerMongoUriProvider uriProvider,
                           final AuditSearchClient searchClient,
                           final CloudWatchAuditStatsClient statsClient) {
        this.uriProvider = Objects.requireNonNull(uriProvider, "uriProvider");
        this.searchClient = Objects.requireNonNull(searchClient, "searchClient");
        this.statsClient = Objects.requireNonNull(statsClient, "statsClient");
    }

    @PostConstruct
    void init() {
        final String resolved = uriProvider.resolveUri();
        // DocumentDB requires TLS and retryWrites=false; reject any URI that
        // does not carry both so a misconfigured secret fails fast at boot
        // rather than at first write.
        if (!resolved.contains("tls=true")) {
            throw new IllegalStateException("docdb URI must include tls=true");
        }
        if (!resolved.contains("retryWrites=false")) {
            throw new IllegalStateException("docdb URI must include retryWrites=false");
        }
        final ConnectionString connectionString = new ConnectionString(resolved);
        final MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(connectionString)
                .build();
        client = MongoClients.create(settings);
        final MongoDatabase db = client.getDatabase("audit");
        audit = db.getCollection("order_events");
        LOG.info("{\"event\":\"mongo_audit_store_initialised\",\"database\":\"audit\",\"collection\":\"order_events\",\"driver\":\"mongodb-driver-sync\"}");
    }

    /**
     * Dual-write: persists the audit event to DocumentDB (authoritative) and
     * indexes the searchable fields in OpenSearch under the same {@code _id}.
     */
    public void record(final String event, final String payload) {
        final long ts = System.currentTimeMillis();
        final Document doc = new Document("event", event)
                .append("payload", payload)
                .append("ts", ts);
        audit.insertOne(doc);
        final ObjectId id = doc.getObjectId("_id");
        final String docId = id == null ? null : id.toHexString();
        if (docId != null) {
            searchClient.index(docId, event, payload, ts);
        }
    }

    /**
     * Full-text search via OpenSearch (replacement for the legacy {@code $text}
     * query). OpenSearch returns DocumentDB {@code _id}s ranked by relevance;
     * the full documents are then hydrated from DocumentDB by {@code _id}
     * batch lookup. Order is preserved.
     */
    public List<Document> searchPayloads(final String query) {
        final List<String> hitIds = searchClient.search(query, DEFAULT_SEARCH_LIMIT);
        if (hitIds.isEmpty()) {
            return List.of();
        }
        final List<ObjectId> objectIds = new ArrayList<>(hitIds.size());
        for (final String hex : hitIds) {
            objectIds.add(new ObjectId(hex));
        }
        final Map<ObjectId, Document> byId = new HashMap<>(hitIds.size());
        audit.find(Filters.in("_id", objectIds)).into(new ArrayList<>())
                .forEach(d -> byId.put(d.getObjectId("_id"), d));
        // Preserve OpenSearch relevance ordering.
        final List<Document> ordered = new ArrayList<>(hitIds.size());
        for (final ObjectId oid : objectIds) {
            final Document hit = byId.get(oid);
            if (hit != null) {
                ordered.add(hit);
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * Collection diagnostics. Returns the most recent CloudWatch sample
     * emitted by the audit-collstats-sampler Lambda, or
     * {@link java.util.Optional#empty()} if no data point has been published
     * in the last 15 minutes.
     */
    public java.util.Optional<AuditCollectionStats> stats() {
        return statsClient.latest();
    }

    @PreDestroy
    void close() {
        if (client != null) client.close();
    }
}
