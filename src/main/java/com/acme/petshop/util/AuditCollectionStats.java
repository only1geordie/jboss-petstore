package com.acme.petshop.util;

/**
 * Snapshot of audit-collection diagnostics, sourced from CloudWatch custom
 * metrics emitted by the audit-collstats-sampler Lambda
 * (see infra/lambda/audit-collstats-sampler/).
 *
 * Fields mirror the MongoDB {@code $collStats} stage subset that the legacy
 * call produced — but the values come from CloudWatch GetMetricData, not a
 * live aggregation pipeline (DocumentDB has no {@code $collStats}).
 */
public record AuditCollectionStats(
        long timestampMillis,
        long documentCount,
        long sizeBytes,
        long avgLatencyMicros) {
}
