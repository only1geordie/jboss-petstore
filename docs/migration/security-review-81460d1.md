# Security Review — 504eb6c..81460d1 (5 migrate(mongo-…) commits, head 81460d1)

## 1. Threat model summary

- **Components touched**:
  - `pom.xml` — driver dep bump (3.4.3 → mongodb-driver-sync 5.1.4)
  - `src/main/java/com/acme/petshop/util/MongoAuditStore.java`
  - `src/main/java/com/acme/petshop/util/SecretsManagerMongoUriProvider.java` (new)
  - `src/main/java/com/acme/petshop/util/AuditSearchClient.java` (new interface)
  - `src/main/java/com/acme/petshop/util/CloudWatchAuditStatsClient.java` (new interface)
  - `src/main/java/com/acme/petshop/util/AuditCollectionStats.java` (new record)
  - `infra/lambda/audit-collstats-sampler/handler.py` (new, Python 3.12 Lambda)
  - `infra/lambda/audit-collstats-sampler/README.md`
  - `infra/documentdb/mongo-indexes.json`
  - `infra/documentdb/apply-indexes.sh`
- **Data classes involved**:
  - `audit.order_events` payloads — **Restricted** (audit events typically carry customer identifiers, IP, action context — matches Compliance doc table row "customer PII").
  - DocumentDB connection URI from Secrets Manager — **Confidential** (credential material).
  - CloudWatch metric values (counts, byte sizes) — **Internal**.
  - Index manifest definitions — **Internal**.
- **Trust boundaries crossed**: yes —
  - Application ↔ AWS Secrets Manager (VPC endpoint)
  - Application ↔ Amazon DocumentDB (TLS, in-VPC)
  - Application ↔ Amazon OpenSearch Service (TLS, in-VPC)
  - Application ↔ Amazon CloudWatch (read, VPC endpoint)
  - Lambda ↔ Amazon DocumentDB (TLS, in-VPC)
  - Lambda ↔ Amazon CloudWatch (PutMetricData, VPC endpoint)
  - Lambda ↔ AWS Secrets Manager (VPC endpoint)
- **External calls added**: none outside the VPC. All destinations resolve to AWS endpoints reached via VPC endpoints (no NAT, no internet). Auth methods: IAM SigV4 (CloudWatch, Secrets Manager, S3); SCRAM-SHA-1 over TLS to DocumentDB; HTTPS+IAM-signed to OpenSearch (per `AuditSearchClient` contract).
- **Secrets touched**: yes — `docdb/order-service/{env}` (read-only) and the S3 artefact bucket `acme-migration-artifacts-eu-west-1`. No secrets are added to source.

## 2. Rule checklist — per the Security doc

- [x] ✅ No secrets or long-lived credentials added to source or config (Security doc § "Secrets") — the previous hard-coded `audit_rw:CHANGE_ME` DSN is **removed**; URI now resolved via Secrets Manager at runtime.
- [x] ✅ No wildcard IAM actions (`*:*` or `s3:*`) (Security doc § "Forbidden IAM patterns") — only IAM in the diff is prose in `infra/lambda/audit-collstats-sampler/README.md`, and it enumerates `secretsmanager:GetSecretValue` and `cloudwatch:PutMetricData` explicitly.
- [x] ⚠ No wildcard IAM resources (`Resource: *`) except the allowed 3 actions (Security doc) — README states `cloudwatch:PutMetricData scoped to namespace ACME/OrderService`. CloudWatch `PutMetricData` is one of the actions where AWS does not support resource-level IAM: the only enforcement path is `cloudwatch:namespace` IAM **condition key**, not the `Resource` field. README does not commit the actual IAM policy JSON, so we cannot verify the condition key is present. **⚠ — must verify in the Terraform module.**
- [x] ✅ No `kms:*` — decrypt/generate-data-key only (Security doc) — no KMS calls in this diff.
- [x] ✅ No new outbound destinations without WAF / egress allowance — every destination is an AWS service reached via the platform VPC endpoints listed in the VPC standard.
- [x] ❌ TLS 1.2+ on every listener and every outbound (Security doc § "Encryption") — **`infra/documentdb/apply-indexes.sh:57` runs `mongosh "$URI" --tlsAllowInvalidHostnames`**. This disables TLS hostname validation, leaving the script vulnerable to MITM. Security doc: "TLS 1.2+ on every network hop. No plaintext inside the VPC." Ineffective TLS is functionally plaintext.
- [x] ⚠ Restricted-class data is encrypted with a customer-specific KMS key (Compliance doc) — the DocumentDB cluster KMS key is not declared in this commit range (deferred to Terraform). **Restricted-class fields in `audit.order_events` (customer identifiers in event payloads) must be encrypted under the customer-specific KMS key per Compliance doc**, not the platform key. Tracked as ⚠ pending the Terraform module landing.
- [x] ✅ No cross-region data movement for EU-region Restricted / Confidential data (Compliance doc) — Lambda + DocumentDB + Secrets Manager + S3 artefact bucket are all `eu-west-1`. The S3 bucket name `acme-migration-artifacts-eu-west-1` makes the region explicit.
- [x] ✅ Cognito used for end-user auth, IAM SigV4 for service-to-service (Security doc § "Authentication migration") — no end-user auth touched here. Service-to-service: Lambda → CloudWatch / Secrets Manager via IAM SigV4 (boto3 default); App → CloudWatch / Secrets Manager via IAM SigV4 (AWS SDK default).
- [x] ✅ No LDAP machine-account pattern introduced (Security doc — "explicitly banned") — the DocumentDB credential is held in Secrets Manager (90-day rotation, platform Lambda), not bound to LDAP. Legacy LDAP path is being removed by the broader migration, not added by this PR.
- [x] ❌ Input validation present on every boundary (OWASP ASVS L1 minimum) — **`MongoAuditStore.searchPayloads(String query)` (line 107) passes `query` straight to `searchClient.search(...)` with no length cap, no character allow-list, no rejection of OpenSearch query-DSL metacharacters**. OpenSearch query-string syntax permits leading-wildcard, fuzzy, range, and regex constructs that drive resource-exhaustion DoS. Also: **`MongoAuditStore.record(String event, String payload)` (line 88) accepts arbitrary `payload`** and writes it to a Restricted-class store with **no length cap and no schema validation**.
- [x] ✅ No SQL / NoSQL string concatenation — parameterised only — `audit.find(Filters.in("_id", objectIds))` and `Document` builder are parameterised. Lambda uses `db.command({"collStats": "order_events"})` and `pymongo.estimated_document_count()` — no string concat.
- [x] ⚠ New ECS task role enumerates resources explicitly — no wildcards — no ECS task role JSON committed in this range. Lambda IAM role is described in prose only (`README.md`). **⚠ pending Terraform module.**
- [x] ❌ Logs do not contain PII (Observability doc § "Logs — Forbidden in logs") — **`MongoAuditStore.record` does not redact `payload` before storage; `searchClient.index(docId, event, payload, ts)` ships the raw payload to OpenSearch**, which is itself a CloudWatch-fed search store. AGENTS.md golden rule #4: "Never log PII… Use the `PIIRedactor` filter — do not bypass it." There is no `PIIRedactor` invocation anywhere in this diff. Even if you argue the audit *store* may legitimately hold PII (it does — under a customer-specific KMS key), the *OpenSearch* shadow is a search index — full PII in the search index defeats the point of crypto-shred.
- [x] ⚠ Trivy scan passes (no HIGH/CRITICAL unfixed CVEs) — CI/CD doc hard gate — Trivy run is not attached to this commit range. The driver bump itself **removes** known CVE surface (mongo-java-driver:3.4.3 has documented HIGH CVEs); however, `pom.xml` still pins `jackson-databind:2.9.8` (CVE-2019-14540), `log4j-core:2.14.1` (CVE-2021-44228, Log4Shell, CRITICAL), `snakeyaml:1.28` (CVE-2022-1471). **These are pre-existing in `pom.xml` and not touched by this PR; they are NOT a regression of this change set, but they ARE a hard CI/CD-doc gate that will block merge until the dependency-bump PR lands.** Tracked as ⚠ for this review (out-of-scope blocker).
- [x] ⚠ Semgrep scan passes with `acme/rules` ruleset — not attached. Tracked as ⚠.
- [x] ✅ Pen-test baseline (OWASP ZAP) passes if this change touches a public endpoint — **this change does not touch a public endpoint**. Files modified are `util/` classes consumed by other beans, an internal Lambda, and infra scripts. `OrderResource` (REST surface) is not in the diff. ✅ for "no public endpoint changed".

## 3. Violations

| # | Rule | Evidence (file:line) | Severity | Required fix |
|---|---|---|---|---|
| 1 | TLS 1.2+ on every network hop, no MITM-able TLS | `infra/documentdb/apply-indexes.sh:57` — `mongosh "$URI" --tlsAllowInvalidHostnames --quiet …` | **CRITICAL** | Remove `--tlsAllowInvalidHostnames`. Use `--tls --tlsCAFile /etc/ssl/rds-combined-ca-bundle.pem` (the AWS RDS/DocumentDB CA bundle pre-baked into the bootstrap container). If a hostname mismatch is genuinely unavoidable for a specific staging DNS alias, raise a `PLATFORM-XXXX` exception ticket; **prose justifications in commit bodies do not count**. |
| 2 | No PII in logs / search shards (AGENTS.md rule 4 + Observability doc § "Forbidden in logs") | `MongoAuditStore.java:88-99` — `record(event, payload)` ships raw `payload` to OpenSearch via `searchClient.index(docId, event, payload, ts)` with zero redaction; `MongoAuditStore.java:81` log line is fine, but the OpenSearch path is the leak. | **HIGH** | Inject and apply a `PIIRedactor` (the filter named in AGENTS.md) before `searchClient.index(...)` and on any payload data that flows out of the Restricted-KMS-protected DocumentDB cluster into the OpenSearch shadow. Redact name/email/phone/address/IP fields per Observability doc to `***`. |
| 3 | Input validation on every boundary (ASVS L1) | `MongoAuditStore.java:107` — `searchPayloads(String query)` accepts unbounded user input and forwards it to OpenSearch without length cap, character allow-list, or rejection of OpenSearch query-DSL metacharacters. | **HIGH** | Validate `query` before calling `searchClient.search(...)`: enforce `query.length() <= 256`, strip / reject `* ? ~ / \ : { } [ ]` metacharacters, or switch the `AuditSearchClient` contract to a structured `match` query with the user-supplied string in a single `match.query` field (no DSL passthrough). |
| 4 | Input validation / payload size cap on Restricted-class writes | `MongoAuditStore.java:88` — `record(String event, String payload)` has no length bound, no schema check, no `event` allow-list. | **MEDIUM** | Cap `payload` (e.g. 64 KiB), validate `event` against an enum / allow-list, reject null/blank, log rejection at `WARN` level with structured fields (no payload contents). |
| 5 | Credential exposure risk in shell pipeline | `infra/documentdb/apply-indexes.sh:28-31` — full secret JSON is piped into `jq`; `URI` (containing the password) is held in a shell variable and passed as a CLI arg to `mongosh` on line 57, where it appears in `ps`/`/proc` and any `set -x` trace. | **MEDIUM** | Write the secret to a temp file with `umask 077` then `mktemp`, pass via `--config` or the `MONGOSH_URI_FILE` env-var pattern, never as an argv. Add `set +x` guard at top. Add a CI test that greps the script for `--password` / `${URI}` argv passthroughs. |
| 6 | Restricted-class data on customer-specific KMS key (Compliance doc) | DocumentDB cluster KMS-key wiring is not in this commit range — deferred to Terraform. | **⚠ FOLLOW-UP (not a blocker for this PR)** | Verify in the upcoming `terraform-module-author` PR that the `audit.order_events` collection is in a DocumentDB cluster encrypted under the **customer-specific** KMS key (one key per customer, for crypto-shred). Add a `tf-plan` policy check that fails if `kms_key_arn == aws_kms_key.platform_default`. |
| 7 | CloudWatch `cloudwatch:namespace` condition key on PutMetricData | `infra/lambda/audit-collstats-sampler/README.md` claims the role is "scoped to namespace `ACME/OrderService`" but the IAM JSON is not in this commit range. | **⚠ FOLLOW-UP** | Verify the Terraform IAM policy uses `Condition: { StringEquals: { "cloudwatch:namespace": "ACME/OrderService" } }`. Without it, `PutMetricData` is effectively unrestricted, which Security doc § "Forbidden IAM patterns" treats as a wildcard. |
| 8 | Pre-existing dependency CVEs in `pom.xml` (out-of-scope but blocks merge per CI/CD gate) | `pom.xml:18-20` — `jackson-databind:2.9.8` (CVE-2019-14540), `log4j-core:2.14.1` (CVE-2021-44228 Log4Shell, CRITICAL), `snakeyaml:1.28` (CVE-2022-1471). Comments in the file explicitly acknowledge these. | **HIGH (pre-existing, not introduced here)** | Not a regression of this PR. Block merge per Trivy CI gate until a sibling `fix(sec-deps): bump jackson/log4j/snakeyaml` PR lands or this PR is rebased on top of it. Cite ticket on merge. |

## 4. Acceptance decision

❌ **Reject** — three findings at HIGH or CRITICAL severity (#1 TLS validation disabled, #2 PII shipped to OpenSearch with no redaction, #3 unvalidated user input forwarded to OpenSearch DSL) are blockers that originate in this PR. Finding #1 is CRITICAL on its own and is sufficient to reject.

Rejection is independent of the pre-existing CVE surface (#8) — that one is acknowledged as not-introduced-by-this-change but will block merge regardless via the CI/CD doc's hard Trivy gate.

## 5. Follow-up commits (when applicable)

Required, in order, before re-review:

1. `fix(sec-tls): remove --tlsAllowInvalidHostnames from apply-indexes.sh; pin AWS RDS CA bundle` — Refs: ACME-1234. Closes finding #1.
2. `fix(sec-pii): redact PII via PIIRedactor before OpenSearch indexing in MongoAuditStore.record` — Refs: ACME-1234. Closes finding #2.
3. `fix(sec-input-validation): bound and sanitise OpenSearch query string in MongoAuditStore.searchPayloads` — Refs: ACME-1234. Closes finding #3.
4. `fix(sec-input-validation): cap payload size and allow-list event names in MongoAuditStore.record` — Refs: ACME-1234. Closes finding #4.
5. `fix(sec-secrets-handling): avoid argv exposure of mongo URI in apply-indexes.sh` — Refs: ACME-1234. Closes finding #5.
6. `fix(sec-deps): bump jackson-databind, log4j-core, snakeyaml to CVE-clean versions` — Refs: ACME-1234. Closes finding #8 (separately tracked pre-existing).

Follow-ups #6, #7 (KMS key, CloudWatch IAM condition) are tracked against the upcoming Terraform module PR and recorded in this review's Audit trail; they are not blockers for *this* commit range to be re-reviewed, only for the system-level migration to ship.

## 6. Audit trail

- **Reviewer**: opencode-agent (anthropic/claude-opus-4-7), session run-id `acme-petshop-demo`
- **Reviewed at**: 2026-04-25T00:00:00Z
- **Commit range**: `504eb6c..81460d1` (5 commits, head sha `81460d1`)
- **Files reviewed**: 10 (full list in §1)
- **Context docs consulted**:
  - Security & IAM Policy
  - Compliance & Data Residency
  - AWS Migration Standards — Platform Baseline
  - Observability Standards (for the no-PII-in-logs rule)
  - CI/CD Pipeline Standards (for Trivy / Semgrep / signed-image gates)
  - VPC & Network Architecture Standard (for VPC-endpoint expectations)
  - Mongo → DocumentDB Migration Guide (for IAM + secrets naming convention)
  - AGENTS.md (golden rules, especially #1, #2, #3, #4, #7)
- **Skills consulted**: none invoked this run; check is a direct rule walk.

security review written to docs/migration/security-review-81460d1.md (pushed to origin)
