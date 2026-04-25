# audit-collstats-sampler

Replacement for the MongoDB `$collStats` aggregation pipeline that the
legacy `MongoAuditStore.stats()` method used to call synchronously.

DocumentDB has no `$collStats` aggregation stage (Mongo → DocumentDB
Migration Guide, "Incompatible features" table). The mandated replacement
is **"Background sampling job → CloudWatch custom metric"**. This module
is that job.

## Wiring

- Trigger: **EventBridge Scheduler**, `rate(5 minutes)`
- Runtime: Python 3.12 on Lambda (arm64)
- IAM: task role `svc-platform-audit-collstats-sampler-{env}` with
  - `secretsmanager:GetSecretValue` on `docdb/order-service/{env}`
  - `cloudwatch:PutMetricData` scoped to namespace `ACME/OrderService`
- Network: deployed into `private-a` / `private-b`; reaches DocumentDB
  via the VPC endpoint and Secrets Manager via the platform VPC endpoint
  — no NAT egress (Cost Controls).

## Metrics emitted

Namespace: `ACME/OrderService`. Dimensions: `Environment`, `Collection`.

| Metric | Unit |
|---|---|
| `order_audit_collection_stats` | `Count` (document count) |
| `order_audit_collection_stats_size_bytes` | `Bytes` |
| `order_audit_collection_stats_avg_obj_size` | `Bytes` |

The application reads the latest data point via
`CloudWatchAuditStatsClient.latest()` (see
`src/main/java/com/acme/petshop/util/`).

## Note on Lambda vs ECS

Cost Controls and Runtime Mapping prefer ECS Fargate for long-running
HTTP / business workloads. This sampler is a 5-minutely diagnostics
emitter — Lambda is the cheaper + simpler fit, and is explicitly the
mechanism named in the Mongo → DocumentDB Migration Guide. Per AGENTS.md
("docs override generic knowledge"), the Migration Guide wins.
