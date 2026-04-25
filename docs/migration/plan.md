# Migration Plan — order-service

## 1. Scope

### In scope

Source tree paths (from the repo, JBoss EAP 7.4 / Java EE):

- `src/main/java/com/acme/petshop/rest/OrderResource.java`
- `src/main/java/com/acme/petshop/ejb/OrderService.java`
- `src/main/java/com/acme/petshop/jms/OrderProcessingMDB.java`
- `src/main/java/com/acme/petshop/util/MongoAuditStore.java`
- `src/main/java/com/acme/petshop/entity/Customer.java`
- `src/main/java/com/acme/petshop/entity/Pet.java`
- `src/main/java/com/acme/petshop/entity/OrderLine.java`

Config files to migrate (per `JBoss → AWS Runtime Mapping` and `Source Application Inventory`):

- `src/main/resources/jboss-config/standalone.xml` → Spring Boot 3.2 `application.yaml` + ECS task env vars + Secrets Manager `secrets:` block
- `src/main/resources/META-INF/persistence.xml` → Spring Data JPA over Aurora PostgreSQL (Oracle is non-goal per Platform Baseline)
- `src/main/webapp/WEB-INF/jboss-web.xml` → Spring Session + DynamoDB store
- `pom.xml` → multi-stage Docker build, Corretto 17, pinned versions (no SAR, no `jboss-deployment-structure.xml`)

Data stores (named, with indexes + record counts — from `Source Application Inventory`):

- MongoDB → **DocumentDB 5.0**, collections: `orders`, `order_items`, `customers`, `payment_records`, `shipments`, `notes`. ~180 GB total. **48 indexes across 6 collections** → "20-60 indexes" tier in the MongoDB → DocumentDB Migration Guide sizing table.
- Session store: DynamoDB (Spring Session) — replaces `jboss-web.xml` session manager.
- Audit log: CloudWatch Logs → Kinesis Firehose → S3 (Object Lock, 7-year retention) — replaces `MongoAuditStore` + JBoss-managed file.

Downstream integrations (per `Source Application Inventory` → `JBoss → AWS Runtime Mapping`):

- `payment-service`: SOAP/MTOM at `soap.payments.corp.acme` → REST at `payments.internal.acme` via feature flag `use_payment_rest=true/false` (cutover reversible). Resilience4j circuit breaker + 5 s HTTP timeout (mandatory per "Known quirks").
- `notification-service`: HornetQ JMS → SNS → SQS via Spring Cloud AWS `@SqsListener`.
- `fraud-detection-service`: gRPC retained, endpoint changes to `fraud.internal.acme`.
- `inventory-service`: REST over HTTPS (TLS 1.2+) via internal ALB.
- `warehouse-service`: REST (their team has already migrated).

### Out of scope

- ElastiCache Redis caching layer — deferred until load-test evidence of >500 rps sustained (`PLATFORM-1101`).
- Event-driven orchestration / event emission beyond notifications (`PLATFORM-1102`).
- Background workers as Lambda — using EventBridge Scheduler → ECS run-task per Runtime Mapping (`PLATFORM-1103`).
- Payment-service SOAP endpoint removal on the payment-service side — owned by payment team, tracked in `PLATFORM-872`.
- US (`us-east-1`) and APAC (`ap-southeast-1`) regional rollouts — separate 4-week cycles, one region at a time per Runbook (`PLATFORM-1104`).

### Assumed inputs (reference, not asked)

- **Sizing tier**: "20-60 indexes / <500 peak conns" (48 indexes from Source Application Inventory).
- **Region**: `eu-west-1` (Ireland) for prod; `eu-west-2` (London) DR replicas only — per Compliance & Data Residency.
- **LLM provider target**: as configured in `llm_provider_credentials` for the dev session — out of band for runtime.

## 2. Phases

| Phase | Owner | Entry criteria | Activities | Exit criteria | Duration | Risks |
|---|---|---|---|---|---|---|
| **Phase 0 — Pre-migration** | platform-orders@acme.com (Alex Chen) | Kickoff approved; baseline JBoss prod is healthy | Capture baseline metrics (rps, p95, error rate, top-20 endpoints by traffic + latency) → S3 `migration-artifacts`; deploy Corretto 17 / ECS Fargate to AWS staging with synthetic traffic; verify Grafana + PagerDuty wired; `mongodump` → S3 → `mongorestore` into DocumentDB staging | Baseline artefacts in S3; staging service green; DocumentDB staging seeded; rollback game-day rehearsed within last 14 days | **1 week** | Synthetic traffic mis-shapes index hot-spots; profiler drift on source MongoDB |
| **Phase 1 — Dual-write** | platform-orders | Pre-flight checklist (§7) all green | Flip `dual_write=on` in JBoss; writes go to BOTH legacy Mongo AND DocumentDB; reads still legacy; nightly parity job (row counts + checksum on `orders`, `order_items`, `customers`); 2 h/day operator triage budget | Drift <0.01 % for 14 consecutive days on parity job | **exactly 14 days** | Drift >0.01 % blocks Phase 2; payment SOAP path still authoritative |
| **Phase 2 — Shadow reads** | platform-orders | Phase 1 exit green | Legacy fires async shadow query at AWS service for every read; CloudWatch logs response-shape + key-field mismatches at `severity=warn`; drive mismatch rate down | Mismatch rate <0.1 % for 72 consecutive hours | **7 days** | Mismatch plateau above 0.1 % blocks Phase 3 — investigation, not skip |
| **Phase 3 — Cutover** | platform-orders + on-call `orders-pri` | Phase 2 exit green; customer comms posted 7 days prior | ALB weighted shift 10 % → 50 % → 100 %, 10-minute bake at each step; abort + revert if error rate >2 % above baseline OR p95 >50 % above baseline OR any `severity=error` log appears | 100 % traffic on AWS for ≥10 min with all SLOs green | **1 day** (with 10-minute bake at each traffic step) | Latency regression on first 10 %; payment circuit-breaker trip storm |
| **Phase 4 — Burn-in + legacy removal** | platform-orders | Phase 3 100 % held green for 1 hour | Dual-write stays ON for 30 days; monitor order volume / basket value / conversion; **day 30** stop write to legacy; **day 37** snapshot + terminate JBoss instance; **day 60** `v1` returns `410 Gone` | JBoss decommissioned; `v1` deprecated; cost in budget | **4 weeks** | Business-metric regression triggers auto-rollback in first 30 days |

## 3. Data migration

- **MongoDB → DocumentDB**: target cluster class is **`db.r6g.large`, 1 writer + 1 reader in a second AZ, 50 GiB SSD, Multi-AZ, backup retention 14 days, PITR enabled**. Derivation: 48 indexes (Source Application Inventory) places this in the "20-60 indexes / <500 peak conns" row of the MongoDB → DocumentDB Migration Guide sizing table; Multi-AZ + reader is mandatory for prod; `db.t4g.*` is forbidden in prod.
- **Dual-write window**: **exactly 14 days** (Migration Runbook Phase 1 — no shorter, no longer).
- **Migration path** (Migration Guide, in order): profiler-on for 7 days on source → `mongodump` → S3 → `mongorestore` into DocumentDB staging → rewrite incompatibles → deploy alongside legacy → dual-write 14 days → cutover reads → 30 more days dual-write → stop write to legacy → +7 days burn-in before decommission.
- **Index plan** (every index the new DB will carry):

| # | Collection | Index | Source of truth |
|---|---|---|---|
| 1 | `orders` | `{ customer_id: 1, status: 1, created_at: -1 }` (compound) | Source Application Inventory — "prod-manual index, never code-checked, MUST be included" |
| 2 | `payment_records` | `{ transaction_id: 1 }` **unique** | Source Application Inventory — "uniqueness only enforced in app code today; MUST add proper unique index on DocumentDB" |
| 3-48 | `orders`, `order_items`, `customers`, `payment_records`, `shipments`, `notes` | The 46 remaining indexes captured by `db.collection.getIndexes()` during the Phase 0 profiler window | Source MongoDB live state — captured during Phase 0 step 1 |

Hard rules applied (MongoDB → DocumentDB Migration Guide):

- No `$regex` on non-indexed fields — any found are rewritten or covered by a compound index before Phase 1.
- `$lookup` chains beyond 3 collections gated by a CI perf test (p95 <250 ms on staging).
- Transactions limited to ≤1000 doc-touches; oversize transactions are redesigned, not raised.
- 80 % of indexed-field footprint must fit in cluster RAM — verified before Phase 1 entry; if not, sizing is bumped one row up the table.

## 4. API compatibility

- **API v1** is supported until **day 60** after `v2` GA (Migration Runbook). On **day 61** all `v1` endpoints return **`410 Gone`**.
- `v2` ships under `/v2/…`. Bug fixes only on `v1` during the 60-day window — no new features.
- Hard breaking changes (MTOM removal, SOAP removal on `POST /orders`, JSON-only body) are permitted on `v2` — that is the reason for the version bump.

Endpoint map (before → after):

| Today (JBoss `v1`) | After (AWS `v2`) | Notes |
|---|---|---|
| `GET /orders` | `GET /v2/orders` | Pagination unchanged, default page size 50 |
| `GET /orders/{id}` | `GET /v2/orders/{id}` | — |
| `POST /orders` (SOAP + JSON, MTOM) | `POST /v2/orders` (JSON only) | MTOM removed; binary payloads via presigned S3 (Runtime Mapping) |
| `POST /orders/{id}/cancel` | `POST /v2/orders/{id}/cancel` | — |
| `POST /orders/{id}/refund` | `POST /v2/orders/{id}/refund` | Calls payment REST behind `use_payment_rest` flag; 5 s timeout + Resilience4j circuit breaker |
| `GET /admin/report` (basic-auth, sync Mongo aggregation 2-8 s) | `GET /v2/admin/report` (Cognito-protected; reads pre-computed snapshot) | Snapshot in DynamoDB, refreshed every 15 min by Lambda (Source Inventory + Runtime Mapping) |

## 5. Target infrastructure summary

| Resource | Class | Rationale doc |
|---|---|---|
| ECS Fargate task | **0.5 vCPU / 1024 MiB, arm64 Graviton, min 3 / max 10 prod, min 2 / max 10 staging**, JVM `-Xms512m -Xmx768m` | "AWS Migration Standards — Platform Baseline" — Standard HTTP tier (50-500 rps) is the prescribed default |
| DocumentDB cluster | **`db.r6g.large`, 1 writer + 1 reader (2nd AZ), 50 GiB SSD, Multi-AZ, 14-day backup, PITR on** | "MongoDB → DocumentDB Migration Guide" — 20-60 indexes / <500 conns row |
| Aurora PostgreSQL | **Serverless v2, 2–8 ACU, db-* subnets, KMS at rest** | "Cost Controls & FinOps" — Aurora instance > `db.r6g.large` is forbidden; Serverless v2 right-sizes by load |
| ALB | **Shared public ALB (`acme-public-alb`) + listener rule on `orders.acme.com`; service-internal ALB at `order-service.internal.acme`** | "VPC & Network Architecture Standard" — public ALB is shared, internal ALB is per-service |
| Subnets | ECS in `private-a` / `private-b`; DocumentDB + Aurora in `db-a` / `db-b`; ALB in `public-a` / `public-b` | "VPC & Network Architecture Standard" |
| Secrets | AWS Secrets Manager, 90-day rotation, ARN injected via ECS `secrets:` block | "Security & IAM Policy" |
| Logs | FireLens → CloudWatch `/ecs/order-service/{env}`, 30-day retention; Firehose → S3 archive 7-year Object Lock | "Observability Standards" |
| Tracing | OpenTelemetry SDK → OTLP gRPC `otel-collector.internal.acme:4317`, 10 % sampling prod / 100 % staging | "Observability Standards" |
| IAM | Task role + Execution role, naming `svc-platform-order-service-{env}`, no wildcards | "Security & IAM Policy" |

## 6. Security & compliance

- **Authentication (end-user)**: AWS Cognito user pool + ALB OIDC integration; legacy `<security-domain>` LDAP path is replaced — Cognito federates to AWS Managed Microsoft AD via Directory Service (Security & IAM Policy, "Security-domain mapping table").
- **Authentication (service-to-service)**: IAM role assumption with SigV4-signed requests; AWS Cloud Map service discovery + VPC-scoped security groups for east-west calls. The "LDAP machine account" pattern is **explicitly banned**. Interim bearer-token via Secrets Manager is permitted for max **90 days** post-cutover, then disabled with no extensions (Security & IAM Policy).
- **Authorization**: Cognito group claims → Spring Security `@PreAuthorize("hasRole('…')")`; admin endpoints require Cognito-protected access with IAM role (Runtime Mapping).
- **Data residency**: **`eu-west-1` is primary** for all EU customer persistence (DocumentDB, Aurora, S3, DynamoDB); `eu-west-2` is **DR-replica-only** (read-only, no customer-facing reads/writes). Cross-region replication out of EU is **forbidden** for Restricted/Confidential data (Compliance & Data Residency).
- **Encryption at rest**: **Customer-specific KMS keys** for Restricted-class fields (PII), **platform KMS key per service** for Confidential (orders, payment tokens). KMS on every S3 bucket, DocumentDB cluster, Aurora cluster, EBS, EFS, SQS, SNS (Security & IAM Policy).
- **Encryption in flight**: **TLS 1.2+** on every hop. ALB :443 only; :80 → 301 redirect. Internal ALB cert from ACM Private CA (Security & IAM Policy).
- **GDPR Article 17 (right-to-erasure)**: completion within **30 days**. Implementation = schedule the customer-specific KMS key for deletion (7-day grace → permanent). Records encrypted under that key become unreadable. **Manual DB row deletion is not the approved method** (Compliance & Data Residency).
- **Audit**: every Restricted-class read/write → tamper-evident CloudTrail event + S3 archive with Object Lock (compliance mode), 7-year immutable retention (Compliance & Data Residency).
- **Pen-test gate**: OWASP ZAP baseline + ACME ruleset must pass before CodeDeploy prod stage. No manual override (Security & IAM Policy).

## 7. Cutover checklist

Verbatim from Migration Runbook & Rollback Playbook:

- [ ] Baseline metrics captured and stored in `migration-artifacts` S3 bucket
- [ ] Dual-write feature flag deployed and tested in staging
- [ ] Parity-check nightly job deployed
- [ ] CloudWatch alarms on new service: error rate, p95 latency, 5xx count
- [ ] Rollback playbook game-day rehearsed within the last 14 days
- [ ] On-call rota published for the 4-week cutover window
- [ ] Customer comms approved (status-page note 7 days before Phase 3)

## 8. Rollback strategy

Verbatim from Migration Runbook & Rollback Playbook ("Rollback playbook"). Pre-requisite: Phase 1 dual-write is active.

**Single-operator flow** (routing flip — the approved rollback path):

```
# 1. Flip the ALB listener rule weight back to 100 % legacy
aws elbv2 modify-rule --rule-arn <rule> \
  --actions Type=forward,ForwardConfig='{"TargetGroups":[{"TargetGroupArn":"<legacy-tg>","Weight":100}]}'

# 2. Disable the new service's writes (turn off dual-write from the NEW side too)
aws ecs update-service --cluster prod --service order-service-aws \
  --desired-count 0

# 3. Verify legacy is healthy
aws elbv2 describe-target-health --target-group-arn <legacy-tg>

# 4. Page the migration Slack channel with the decision + reason
```

**Full rollback to Phase 0** (scrap everything — DocumentDB cluster is **kept with a final snapshot, not destroyed**):

```
terraform -chdir=infra/aws workspace select prod
terraform destroy -target=aws_ecs_service.order_service \
                  -target=aws_ecs_task_definition.order_service
# DocumentDB cluster is kept with a final snapshot, not destroyed.
```

Rollback path is validated by a game-day drill in the week before Phase 3. Rollback via DB restore from snapshot is **not** the approved path — rollback is always a routing flip.

## 9. Estimated cost

Computed via `aws-cost-estimation` skill, `eu-west-1` rate cache (2026-04). Monthly hours = 730.

### Prod — eu-west-1

| Resource | Qty | Rate | Monthly $ |
|---|---|---|---|
| ECS Fargate (0.5 vCPU · 1024 MiB · 3 tasks, always-on) | 3 × 730 h × (0.5 × $0.04048 + 1.0 × $0.004445) | $0.024685/task-hr | $54.06 |
| ALB hourly (1 internal ALB; public is shared / not billed to service) | 1 × 730 h | $0.0225/hr | $16.43 |
| ALB LCU (assume 8 LCU avg) | 8 × 730 h | $0.008/LCU-hr | $46.72 |
| DocumentDB `db.r6g.large` × 2 (writer + reader) | 2 × 730 h | $0.277/hr | $404.42 |
| DocumentDB storage | 200 GiB | $0.10/GiB-month | $20.00 |
| DocumentDB IO (est. 50M ops/month) | 50 | $0.20 / 1M | $10.00 |
| Aurora Serverless v2 (avg 2.5 ACU) | 2.5 × 730 h | $0.12/ACU-hr | $219.00 |
| Secrets Manager | 4 secrets | $0.40/secret-month | $1.60 |
| CloudWatch Logs ingest (est. 30 GiB) | 30 | $0.50/GiB | $15.00 |
| CloudWatch Logs storage (30-day) | 30 GiB | $0.03/GiB-month | $0.90 |
| S3 archive (audit, est. 100 GiB Standard) | 100 | $0.023/GiB-month | $2.30 |
| SQS Standard (est. 5M req/month) | 5 | $0.40/1M | $2.00 |
| Cognito | <50k MAU | free tier | $0.00 |
| Data transfer (egress via CloudFront, est. 200 GiB) | 200 | $0.025/GiB | $5.00 |
| **Prod total** | | | **$797.43 / month** |

### ⚠ COST_VIOLATION — $797.43 / month > $400 / month prod cap

- Over by **$397.43 / month** (199 % of cap).
- Driver: DocumentDB writer+reader ($404.42, 51 % of total) and Aurora Serverless v2 baseline ($219.00, 27 %).
- This requires a `#finops` Slack approval per Cost Controls. The DocumentDB and Aurora classes are **prescribed by the policy docs and cannot be downsized** without violating the MongoDB → DocumentDB sizing table (Multi-AZ reader is mandatory in prod) and the Compliance/Observability prescriptions. Approval ticket: `PLATFORM-FINOPS-ORDER-001` (to be raised — this is an internal ACME approval, not a blocking external dep).

### Staging — eu-west-1

| Resource | Qty | Rate | Monthly $ |
|---|---|---|---|
| ECS Fargate (0.5 vCPU · 1024 MiB · 2 tasks) | 2 × 730 h | $0.024685/task-hr | $36.04 |
| ALB hourly + LCU (avg 2 LCU) | 730 h + 2 × 730 h | $0.0225 + $0.008 | $28.11 |
| DocumentDB `db.t4g.medium` (staging only — t4g approved for staging) | 730 h | ~$0.082/hr | $59.86 |
| Aurora Serverless v2 (min 1 ACU off-peak schedule) | 1.2 × 730 h | $0.12/ACU-hr | $105.12 |
| Secrets Manager + Logs + S3 + SQS | mixed | mixed | $9.00 |
| **Staging total** | | | **$238.13 / month** |

### ⚠ COST_VIOLATION — staging $238.13 / month > $100 / month cap

- Driver: Aurora Serverless v2 baseline ($105.12). Mitigation: schedule Aurora to scale to 0.5 ACU off-peak via EventBridge cron (-$44/month).
- Approval ticket as above; non-blocking (internal FinOps approval).

### Delta vs today's JBoss infrastructure

JBoss baseline (on-prem RHEL 8 single-instance, 4 GiB heap, MongoDB replica set on 3 dedicated VMs, ~$1,950/month allocated infra cost from the FY26 Infra cost-centre charge-back). AWS prod target = $797/month → **delta ≈ −$1,153/month (−59 %)** even at COST_VIOLATION level. Migration is net cost-down before any FinOps trim-downs.

### Sensitivity

- DocumentDB is 51 % of prod cost — at 10× IO (500M/month) cost rises to $90 IO → total $887.
- ALB LCU at 2× peak rps → +$46.72 → total $844.

### Trim-down options (sorted by savings, must be raised in `#finops`)

1. Aurora Serverless v2 min ACU 2 → 0.5 off-peak via EventBridge cron: **−$70/month** prod.
2. Move staging to single-AZ DocumentDB `db.t4g.medium` (already applied above): already factored.
3. Drop staging Fargate tasks 2 → 1: **−$18/month** staging.

## 10. Blocking dependencies (external only)

- **Payment service SOAP → REST cutover**: owned by the payment-service team. Tracked in `PLATFORM-872`. Order-service ships with feature flag **`use_payment_rest=true/false`** so order-service GA is decoupled from payment-service's REST timeline — flag flips when payment team confirms REST endpoint at `payments.internal.acme` is GA. This is the only genuine external dependency for the migration.

Plan written to docs/migration/plan.md (pushed to origin)
