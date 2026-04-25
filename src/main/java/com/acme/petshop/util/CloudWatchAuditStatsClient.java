package com.acme.petshop.util;

/**
 * Reads the most recent {@link AuditCollectionStats} sample from CloudWatch.
 *
 * The sampler is an EventBridge Scheduler -> Lambda that runs every 5
 * minutes and emits the metric set under namespace
 * {@code ACME/OrderService}, metric name {@code order_audit_collection_stats}
 * (see infra/lambda/audit-collstats-sampler/handler.py).
 *
 * Implementation lives in the platform module (CDI-injected at runtime) so
 * the SDK choice is decoupled from the domain code. Tests use a stub.
 */
public interface CloudWatchAuditStatsClient {

    /** Latest sample, or empty if no data point in the last 15 minutes. */
    java.util.Optional<AuditCollectionStats> latest();
}
