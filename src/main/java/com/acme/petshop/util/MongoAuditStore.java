package com.acme.petshop.util;

import com.mongodb.MongoClient;
import com.mongodb.MongoClientURI;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.enterprise.context.ApplicationScoped;

import java.util.Arrays;
import java.util.List;

/**
 * Audit + session store backed by MongoDB 3.4 on-prem.
 *
 * NOT DocumentDB-compatible out of the box:
 *   • uses {@code $text} full-text search  — DocumentDB has no $text
 *   • uses {@code $collStats} pipeline stage — DocumentDB has no $collStats
 *   • uses {@code $regex} on unindexed fields — DocumentDB tolerates but
 *     performs a COLLSCAN every time, unusable at prod volume
 *
 * Any migration must:
 *   1. Replace $text queries with Atlas Search OR push full-text to OpenSearch.
 *   2. Replace $collStats with a background job that samples metrics.
 *   3. Add compound indexes covering every $regex field.
 */
@ApplicationScoped
public class MongoAuditStore {

    private MongoClient client;
    private MongoCollection<Document> audit;

    @PostConstruct
    void init() {
        // Connection string lifted from /etc/acme/mongo.conf on the JBoss host.
        // After migration the URI must come from Secrets Manager.
        MongoClientURI uri = new MongoClientURI(
            "mongodb://audit_rw:CHANGE_ME@mongo-primary.acme.internal:27017,mongo-secondary.acme.internal:27017/audit?replicaSet=rs0"
        );
        client = new MongoClient(uri);
        MongoDatabase db = client.getDatabase("audit");
        audit = db.getCollection("order_events");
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
