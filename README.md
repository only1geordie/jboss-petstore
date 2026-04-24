# order-service (JBoss EAP 7.4)

A Java EE 7 pet-store application currently running on JBoss EAP 7.4
on-premises. Intentionally small, intentionally full of migration
blockers, designed as the target for a ContextForge JBoss → AWS
modernisation workflow.

## Current architecture

```
┌──────────────────────────────────────────────────────────┐
│  JBoss EAP 7.4 (Java SE 8)                               │
│                                                          │
│  REST (JAX-RS) → EJB session beans → JPA (EclipseLink)   │
│                  │                                       │
│                  └─ JMS @MessageDriven on                │
│                     queue/OrderProcessingQueue (HornetQ) │
│                                                          │
│  MongoDB client (for session + audit trail)              │
│  JNDI datasource: java:jboss/datasources/AppDS → Oracle  │
└──────────────────────────────────────────────────────────┘
```

## What's in here

| Path | What it is |
|---|---|
| `pom.xml` | Java EE 7 BOM + outdated deps |
| `src/main/resources/META-INF/persistence.xml` | JPA unit bound to JNDI datasource |
| `src/main/webapp/WEB-INF/jboss-web.xml` | JBoss-specific context root + security domain |
| `src/main/resources/jboss-config/standalone.xml` | Sanitised JBoss subsystem config (datasource, JMS queue, mail session) |
| `src/main/java/.../ejb/` | Session beans with `@Resource(lookup="java:jboss/...")` JNDI lookups |
| `src/main/java/.../jms/` | MDBs consuming HornetQ queues |
| `src/main/java/.../rest/` | JAX-RS resources |
| `src/main/java/.../util/MongoClient.java` | MongoDB 3.4-era client using `$text` search + `$collStats` (both DocumentDB-incompatible) |

## Known migration blockers (for the demo agents)

1. **JNDI lookups** — every EJB has `@Resource(lookup="java:jboss/...")`. Needs replacement with environment variables or Secrets Manager.
2. **JBoss-specific descriptors** — `jboss-web.xml`, `jboss-ejb3.xml` (not in here yet), `standalone.xml` subsystems.
3. **HornetQ JMS queues** — need to move to Amazon SQS.
4. **MongoDB incompatibilities** — uses `$text` (DocumentDB doesn't support), uses `$collStats` aggregation (not in DocumentDB), uses `$regex` on non-indexed fields.
5. **Vulnerable dependencies** — pom.xml pins several known-CVE versions.
6. **No Dockerfile** — must be created.
7. **No Terraform / IaC** — must be authored.
8. **No CI/CD** — must be scaffolded.
9. **Java 8 baseline** — migration target is Corretto 17.

## Target architecture

- Runtime: Amazon Corretto 17 on ECS Fargate (512 MB / 0.25 vCPU per task initially)
- Database: Aurora PostgreSQL for relational, Amazon DocumentDB for document store
- Messaging: Amazon SQS (FIFO)
- Secrets: AWS Secrets Manager
- Logs / Metrics / Traces: CloudWatch Logs + OpenTelemetry → X-Ray
- CI/CD: GitHub Actions → ECR → ECS blue/green deploy
