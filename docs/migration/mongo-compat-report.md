# DocumentDB Compatibility Report — src/main/**/*.{java,kt}

## Summary
- Files scanned: 7
- Files with Mongo usage: 1
- BLOCKED findings: 5
- WATCH findings: 0
- Cluster class required (from sizing table): **db.r6g.large** (1 writer + 1 reader, 50 GiB SSD)
- Multi-AZ required (prod): yes
- Dual-write window (runbook-fixed): 14 days

## Findings

### Findings (grouped by file)

#### src/main/java/com/acme/petshop/util/MongoAuditStore.java

| Line | Pattern | Verdict | Required rewrite |
|---|---|---|---|
| 3-4 | `import com.mongodb.MongoClient` / `MongoClientURI` (driver 3.4.3 from `pom.xml`) | **BLOCKED** | Upgrade to `mongodb-driver-sync:5.x` + TLS + `retryWrites=false` (Mongo→DocDB Guide — Version targeting) |
| 40 | `new MongoClientURI("mongodb://audit_rw:CHANGE_ME@…")` — hard-coded DSN with embedded credential | **BLOCKED** | Resolve via Secrets Manager, name `docdb/order-service/<env>`, shape `{"uri": "..."}` (Mongo→DocDB Guide — IAM + secrets) |
| 43 | `new MongoClient(uri)` — direct driver construction | **BLOCKED** | Spring Data MongoDB `MongoClient` bean wired to Secrets Manager (Runtime Mapping — Persistence) |
| 56 | `$text` full-text search in `searchPayloads` | **BLOCKED** | Dual-write to Amazon OpenSearch Service; query by `doc_id` foreign key (Mongo→DocDB Guide — Incompatible features table) |
| 61 | `$collStats` aggregation stage in `stats()` | **BLOCKED** | EventBridge Scheduler → Lambda → CloudWatch custom metric (Mongo→DocDB Guide — Incompatible features table) |

#### src/main/java/com/acme/petshop/rest/OrderResource.java
No Mongo patterns.

#### src/main/java/com/acme/petshop/ejb/OrderService.java
No Mongo patterns. Container-managed JTA transaction reference (line 24, comment) — covered by Runtime Mapping ("JTA distributed transactions → NOT SUPPORTED on AWS target. Rewrite as saga / outbox pattern"); not in scope of this report.

#### src/main/java/com/acme/petshop/jms/OrderProcessingMDB.java
No Mongo patterns.

#### src/main/java/com/acme/petshop/entity/Customer.java
No Mongo patterns.

#### src/main/java/com/acme/petshop/entity/OrderLine.java
No Mongo patterns.

#### src/main/java/com/acme/petshop/entity/Pet.java
No Mongo patterns.

### Cluster sizing decision

- Indexes (per `Source Application Inventory — order-service`): **48 across 6 collections** (`orders`, `order_items`, `customers`, `payment_records`, `shipments`, `notes`)
- Peak connections: **< 500** (Source App Inventory tier; HikariCP-equivalent pool will be 30 max per Runtime Mapping)
- → Required instance class per sizing table: **`db.r6g.large`**, 1 writer + 1 reader, 50 GiB SSD
- → Multi-AZ (1 writer + 1 reader in a different AZ): **required for prod**
- → Backup retention: **14 days**, PITR enabled

## Sizing decision citation

> | 20 – 60 | < 500 | `db.r6g.large` | 1 writer, 1 reader | 50 GiB SSD |
>
> — *MongoDB → DocumentDB Migration Guide*, "Default cluster sizing (by index count + peak connections)". Multi-AZ is required for production (minimum 1 reader in a different AZ). Backup retention = 14 days. Point-in-time recovery = enabled.

## Commit plan (ordered, non-negotiable)

For each BLOCKED finding, produce one `migrate/` commit. Order is fixed by the skill:

1. `migrate/ACME-1234-MongoAuditStore-secrets-manager` — replace `MongoClientURI` literal at line 40-43 with Secrets Manager lookup (`docdb/order-service/<env>`, shape `{"uri": "..."}`); remove the embedded `audit_rw:CHANGE_ME` credential.
2. `migrate/ACME-1234-MongoAuditStore-driver-v5-upgrade` — bump `mongo.version` 3.4.3 → 5.x in `pom.xml`; switch artifact to `mongodb-driver-sync`; enable TLS; set `retryWrites=false` (DocumentDB requirement).
3. `migrate/ACME-1234-MongoAuditStore-opensearch-integration` — remove `$text` query at line 56; introduce dual-write to Amazon OpenSearch Service; query by `doc_id` foreign key returned from OpenSearch back into DocumentDB.
4. `migrate/ACME-1234-MongoAuditStore-remove-unsupported-stages` — remove `$collStats` aggregation at line 61; replace with EventBridge Scheduler → Lambda emitting CloudWatch custom metric `order_audit_collection_stats`.
5. `migrate/ACME-1234-MongoAuditStore-add-indexes` — add the 48 indexes from the Source App Inventory profiler capture, including the prod-manual compound `{ customer_id: 1, status: 1, created_at: -1 }` on `orders` and the new unique index on `payment_records.transaction_id`; add TTL `expireAfterSeconds` on `audit.order_events` to replace any capped-collection semantics.
6. `migrate/ACME-1234-MongoAuditStore-transaction-redesign` — N/A for `MongoAuditStore` (no multi-doc txns present); tracked separately for `OrderService` JTA → outbox under `PLATFORM-1105`.

Each commit:
- References `Refs: ACME-1234` (CI/CD doc rule)
- Uses the `migrate(mongo-…)` type-scope from CI/CD doc
- Is independently revertable

## Next action

- Run commit #1 now: `migrate(mongo-MongoAuditStore-secrets-manager)` — replaces the hard-coded MongoDB DSN at `MongoAuditStore.java:40-43` with a Secrets Manager lookup, shape `{"uri": "..."}`, naming convention `docdb/order-service/<env>`.
- When commit #1 merges, proceed to commit #2 (driver v5 upgrade).

## Appendix: WATCH items (tracked but not committed this run)

None. The scan produced zero WATCH findings:

- No `$geoNear` usage detected.
- No `$lookup` usage detected (no aggregation joins).
- No multi-doc transaction blocks (`startSession` / `ClientSession`) detected — the only `transaction` reference is a JavaDoc comment in `OrderService.java:24` describing JBoss container-managed transactions, which is a JTA → saga/outbox concern owned by `PLATFORM-1105`, out of scope for the DocumentDB compat run.

documentdb compatibility report written to docs/migration/mongo-compat-report.md (pushed to origin)
