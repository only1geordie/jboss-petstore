package com.acme.petshop.util;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.enterprise.context.ApplicationScoped;
import javax.inject.Inject;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Audit + session store backed by MongoDB / DocumentDB.
 *
 * Connection URI is resolved at init time from AWS Secrets Manager via
 * {@link SecretsManagerMongoUriProvider} — no DSNs in source, no embedded
 * credentials (Security & IAM Policy; Mongo → DocumentDB Migration Guide).
 *
 * Remaining DocumentDB-incompatible call sites (tracked by separate commits):
 *   • {@code $text} full-text search at {@link #searchPayloads(String)}
 *   • {@code $collStats} pipeline stage at {@link #stats()}
 */
@ApplicationScoped
public class MongoAuditStore {

    private static final Logger LOG = LoggerFactory.getLogger(MongoAuditStore.class);

    private final SecretsManagerMongoUriProvider uriProvider;

    private MongoClient client;
    private MongoCollection<Document> audit;

    @Inject
    public MongoAuditStore(final SecretsManagerMongoUriProvider uriProvider) {
        this.uriProvider = Objects.requireNonNull(uriProvider, "uriProvider");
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

    public void record(String event, String payload) {
        audit.insertOne(new Document("event", event)
                .append("payload", payload)
                .append("ts", System.currentTimeMillis()));
    }

    /** Full-text search across audit payloads — uses {@code $text} which DocumentDB doesn't support. */
    public List<Document> searchPayloads(String query) {
        return audit.find(new Document("$text", new Document("$search", query))).into(new java.util.ArrayList<>());
    }

    /** Collection size diagnostics — {@code $collStats} is DocumentDB-incompatible. */
    public Document stats() {
        return audit.aggregate(Arrays.asList(new Document("$collStats", new Document("latencyStats", new Document("histograms", true)))))
                    .first();
    }

    @PreDestroy
    void close() {
        if (client != null) client.close();
    }
}
