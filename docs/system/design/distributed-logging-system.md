# Multi-Tenant, Multi-Region Distributed Logging System — Consolidated Architecture Design

## 1. Problem Statement

Microservices, batch workers, and infrastructure agents emit high-volume streams of structured and semi-structured logs, stack traces, and audit events across multiple availability zones and regions. Without a governed multi-tenant logging platform, organizations face runaway storage costs during error storms, slow incident triage across multi-terabyte daily logs, unredacted PII/secrets leaking into storage, and noisy-neighbor contention when one service floods the pipeline.

We need a **multi-tenant, multi-region Distributed Logging System** that:
- Onboards services and assigns or provisions tenants via a control-plane registration API (`POST /v1/logs/services:register`) using team ownership, expected log rate (`LPS`), byte rate (`MB/s`), retention tier, and `isolated_tenant`.
- Accepts batched log records locally per region (`< 100 ms` `p99` acceptance after durable Kafka handoff), stamps immutable `origin_region` and `ingested_at_ms`, redacts sensitive fields/PII at ingestion, and enforces per-tenant rate and byte quotas (`429`).
- Replicates asynchronously across regions for disaster recovery and global incident investigation without blocking local writes or double-counting replicated events during cross-region queries (`POST /v1/logs/query`).
- Supports real-time log alerting/anomaly detection (via Kafka + Apache Flink), tiered retention (`hot` ClickHouse columnar + selective text indexes -> `S3` Parquet cold archive), and continuous health self-verification.

---

## 2. Requirements

### 2.1 Functional Requirements

- **Service Registration & Tenant Placement:** Register log emitters via `POST /v1/logs/services:register`, placing services into a new dedicated tenant (`isolated_tenant: true` when capacity thresholds are met), an existing team shared tenant (`ATTACHED_EXISTING`), or a common sandbox tenant for prototypes/non-critical workloads (`ATTACHED_COMMON`), with status polling via `GET /v1/logs/services/{service_id}/status`.
- **High-Throughput Log Batch Ingestion:** Ingest batches of log entries `(event_id, ts_ms, level, service, message, trace_id, span_id, attributes)` scoped to `tenant_id`, canonicalize metadata, stamp `origin_region`, apply PII/secret scrubbing rules, and enforce rate/byte quotas.
- **Cross-Region Log Search, Filter & Aggregation Queries:** Query logs via `POST /v1/logs/query` by `tenant_id`, `regions`, time window `[start_ms, end_ms]`, structured attribute filters, token/text matchers, and SQL-style `GROUP BY` aggregations across hot storage and S3 archives without duplicating replicated events (`event_id`).
- **Real-Time Log Alerting:** Evaluate error-rate spikes, keyword/pattern triggers, or structured field thresholds dynamically via PostgreSQL WAL CDC + Apache Flink Broadcast State and route deduplicated notifications.
- **Tiered Retention & Lifecycle Management:** Keep recent logs hot in ClickHouse for fast triage (`3–7` days), compact/archive older partitions into S3 Parquet (`7–90+` days), and enforce per-tenant retention windows and compliance rules.

### 2.2 Non-Functional Requirements (NFRs), Multi-DC / Multi-Region & Outage Guarantees

- **Throughput & Latency:**
  - Baseline write throughput: **`500,000` log lines/sec (`LPS`)** (`~43.2B` log events/day), averaging `~512 B` raw per log entry (`~256 MB/s` raw ingress, `~22.1 TB/day` raw).
  - Ingestion acceptance latency: **`< 100 ms` (`p99`)** at the regional Edge/Ingestion tier (`202 Accepted` after durable Kafka handoff).
  - Baseline query throughput: **`~500` external query requests/sec (`QPS`)** (log searches, live tailing, and aggregations), fanning out across shards, hot + S3 tiers, and regions.
- **Three-Tier Tenancy & Isolation Model:**
  - **Shared / Team Tenancy (`isolated_tenant: false`):** Services share a team tenant (e.g., `tnt-wfs`) or common sandbox tenant (`tnt-common-sandbox`) with per-tenant `max_lps` / `max_bytes_per_sec` quotas, shared Kafka partitions/consumers, and logical `tenant_id` separation—maximizing bin-packing for low-to-moderate volume or non-critical workloads.
  - **Dedicated Logical + Resource-Pool Tenancy (`isolated_tenant: true` on shared physical clusters):** High-volume or SLA-critical tenants (e.g., `tnt-payments-iso`) receive unshared quotas, dedicated Kafka partitions, dedicated consumer worker pools, and dedicated storage shards/prefixes while still sharing underlying physical hosts for cost efficiency.
  - **Dedicated Physical Infrastructure (Upgrade Tier):** Reserved for strict regulatory/security compliance, extreme sustained scale, or severe blast-radius requirements where physical compute/storage cannot be co-located.
- **Control Plane vs. Data Plane Topology:**
  - **Single-Primary PostgreSQL Control Plane + WAL CDC (Debezium):** Stores tenants, quotas, PII redaction rules, retention policies, and log alert rules; streams changes via Kafka (`logs.config.v1`) to regional caches and Flink Broadcast State.
  - **Active-Active Regional Ingestion & Querying:** Each region ingests locally and serves queries locally or across requested regions, paired with **asynchronous cross-region replication** (`logs.repl.v1`).
- **Intra-Region vs. Inter-Region Replication & Outage Behavior:**
  - **Intra-Region (AZ/DC-to-AZ/DC):** Replicates **100% of accepted local logs** across AZs/DCs (`RF=2/3`) within a region so a single AZ/DC failure does not lose acknowledged writes.
  - **Inter-Region (DR / Global Investigation):** Runs **asynchronously** over WAN while preserving immutable `origin_region`. Replicates **selectively/scoped** by tenant policy (e.g., `ERROR`/`FATAL` logs, audit/security streams, or critical DR-enabled tenants) rather than copying noisy `DEBUG`/`INFO` streams across regions.
  - **Outage Handling:** Cross-region WAN stalls never block local ingestion or local Flink alerting (`logs.repl.v1` buffers and drains on recovery). During a full region outage, peer regions keep operating and the Query Service returns **partial results** (`partial: true`, `unavailable_regions`, `max_replication_lag_sec`), deduplicating any overlapping replicated events by `event_id`.

---

## 3. Capacity Estimates

### 3.1 Bottom-Up Write Derivation (`500,000` LPS)

Assume a baseline fleet of:
- **`100` tenants** $\times$ **`5` active service instances per tenant** = **`500` active log emitters**.
- Each active emitter produces **`10,000` log lines every `10` seconds** (`1,000` lines/sec per emitter).

1. **Log lines per `10` seconds across all emitters:**
   $$500\text{ emitters} \times 10,000\text{ lines per }10\text{s} = 5,000,000\text{ lines every }10\text{s}$$
2. **Log Lines Per Second (`LPS`):**
   $$\frac{5,000,000\text{ lines}}{10\text{ seconds}} = 500,000\text{ log lines/sec}$$

### 3.2 Batching (`200` Lines/Batch) & Flush Window (`2–5` Seconds)

- Emitters buffer up to **`200` log lines** (or `~256 KB` uncompressed, whichever comes first) with a **`2s–5s` max flush timer** before calling `POST /v1/logs:batch` (sent over HTTP/2 with gzip/zstd payload compression on the wire).
- At `500,000` LPS and `200` lines/batch:
  $$\frac{500,000\text{ lines/sec}}{200\text{ lines/batch}} = 2,500\text{ batch requests/sec across the fleet}$$
- Size Edge rate limiters, Redis token buckets, and Kafka partitions for **`2x–3x` burst headroom** (`1.0M–1.5M` LPS during incident error storms).

### 3.3 Storage & Compression Footprint

- **Daily & Monthly Raw Volume:**
  - `500,000 LPS × 86,400 sec = 43.2B` log lines/day (`~216M` batches/day).
  - At `~512 B` average per raw log entry, raw ingress is **`~256 MB/s`** = **`~22.1 TB/day`** (`~664 TB/30-day month` per region before replication).
- **How Log Compression Differs from Metrics TSDB:**
  - Unlike metrics (which compress `ts_ms` via delta-of-delta and `float64` via XOR), logs are text- and JSON-heavy. ClickHouse groups values by column (`service`, `level`, `status_code`, `message`, `attributes`) and applies **Zstd / LZ4 / dictionary encoding** across granules, achieving **`~5x–8x` compression** (`~2.8–4.4 TB/day` compressed before RF and selective index overhead).
- **Tiered Sizing per Region (before RF):**
  - **Hot Tier (`7` days in ClickHouse NVMe/SSD):** `~19.6–30.8 TB` compressed + selective text/skip indexes.
  - **Cold Tier (`90` days in S3 Parquet):** `~250–396 TB` compressed across `83` cold days.

---

## 4. API Design

### 4.1 Log Service Registration (`POST /v1/logs/services:register`)

```http
POST [https://controlplane.logs.internal/v1/logs/services:register](https://controlplane.logs.internal/v1/logs/services:register)
Authorization: Bearer <service_or_admin_token>
Content-Type: application/json
```

```json
{
  "service_name": "payments-orch",
  "owner_team": "payments",
  "expected_lps": 25000,
  "expected_bytes_per_sec": 13107200,
  "isolated_tenant": true,
  "environment": "prod",
  "retention_days": {
    "hot": 7,
    "cold": 90
  },
  "dr_replication": {
    "enabled": true,
    "target_regions": ["us-east-1"],
    "min_severity": "ERROR"
  }
}
```

* **Placement & Response (`202 Accepted`):**
  * If `isolated_tenant: true` and capacity meets the dedicated threshold -> provisions `NEW_TENANT` (`tnt-payments-iso-2`).
  * If `isolated_tenant: false` and `owner_team` has an existing tenant with quota headroom -> attaches to `ATTACHED_EXISTING` (`tnt-wfs`).
  * If `environment` is non-prod/prototype or low-volume non-critical -> places in `ATTACHED_COMMON` (`tnt-common-sandbox`).
  * Returns `service_id`, `tenant_id`, `decision`, `status` (`PROVISIONING`), `poll_url`, and regional ingestion endpoints.

### 4.2 Log Batch Ingestion (`POST /v1/logs:batch`)

```http
POST [https://ingest.south-central-1.logs.internal/v1/logs:batch](https://ingest.south-central-1.logs.internal/v1/logs:batch)
Authorization: Bearer <tenant_token_tnt_payments_iso_2>
X-Tenant-ID: tnt-payments-iso_2
X-Idempotency-Key: log-batch-sc1-77812
Content-Type: application/json
```

```json
{
  "batch_id": "log-batch-sc1-77812",
  "records": [
    {
      "event_id": "evt_0194e2c1-8a40-7b12-901a-3d2f1a8c4410",
      "ts_ms": 1796836140125,
      "level": "ERROR",
      "service": "payments-orch",
      "message": "Upstream authorization timeout after 2500ms",
      "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
      "span_id": "00f067aa0ba902b7",
      "attributes": {
        "env": "prod",
        "payment_rail": "upi",
        "status_code": 504
      }
    }
  ]
}
```

* **Responses:** `202 Accepted` (published to local Kafka within `< 100 ms` `p99`, with `origin_region` stamped and PII redacted), `400 Bad Request`, `429 Too Many Requests` (`max_lps` or `max_bytes_per_sec` exceeded), `503 Service Unavailable`.

### 4.3 Cross-Region Log Search & Aggregation Query (`POST /v1/logs/query`)

Using `POST` avoids URI length limits and escaping issues for complex filters, token searches, and aggregations:

```http
POST [https://query.logs.internal/v1/logs/query](https://query.logs.internal/v1/logs/query)
Authorization: Bearer <tenant_token_tnt_payments_iso_2>
Content-Type: application/json
```

```json
{
  "tenant_id": "tnt-payments-iso-2",
  "regions": ["south-central-1", "us-east-1"],
  "filter": {
    "service": "payments-orch",
    "env": "prod",
    "min_level": "ERROR",
    "tokens_all": ["authorization", "timeout"],
    "attributes": {
      "payment_rail": "upi"
    }
  },
  "aggregation": {
    "group_by": ["origin_region", "status_code"],
    "bucket_ms": 60000
  },
  "start_ms": 1796832540000,
  "end_ms": 1796836140000,
  "limit": 200,
  "options": {
    "allow_partial": true,
    "subquery_timeout_ms": 1200,
    "deduplicate_by": "event_id"
  }
}
```

* **Response (`200 OK`):** Returns matching log entries and/or grouped time-bucketed counts, deduplicated across regions by `event_id` while preserving `origin_region`, plus `sources_used` (`hot_clickhouse`, `s3_parquet`), `unavailable_regions`, and `max_replication_lag_sec`.

---

## 5. End-to-End Flow, High-Level Architecture & Sequence Diagrams

### 5.1 End-to-End Flow

1. **Control Plane & CDC Configuration:**
   - Service registers via `POST /v1/logs/services:register`; Control Plane validates quotas/placement in **PostgreSQL** and asynchronously provisions Kafka/ClickHouse/S3 resources.
   - **Debezium WAL CDC** streams changes from PostgreSQL (`tenants`, `pii_redaction_rules`, `log_alert_rules`) onto Kafka (`logs.config.v1`), updating regional Edge/Ingestion local caches, regional Redis, and **Flink Broadcast State**.
2. **Regional Ingestion Path (`< 100 ms` `p99`):**
   - Emitters (Fluent Bit / OpenTelemetry Collector / SDK) batch `200` lines or flush every `2–5s` to the nearest regional **API Gateway / Edge**.
   - **Ingestion Service** authenticates `tenant_id`, checks `X-Idempotency-Key` and per-tenant `max_lps` / `max_bytes_per_sec` token buckets in **local Redis**, applies compiled regex/key **PII & secret redaction**, stamps immutable `origin_region` and `ingested_at_ms`, and produces to **local Kafka** (`logs.raw.v1`, plus scoped `logs.repl.v1` if `dr_replication.enabled` and severity matches) before returning `202 Accepted`.
3. **Storage, Stream Alerting, Replication & Archival:**
   - **Log Storage Consumers** read `logs.raw.v1` in large batches and insert into **ClickHouse** (`ReplicatedMergeTree` across AZs/DCs).
   - **Apache Flink** consumes `logs.raw.v1` + Broadcast State alert rules to detect error spikes or pattern thresholds in real time, pushing alerts to the **Notification Service** (deduplicated via Redis).
   - **Cross-Region Replicator** asynchronously ships `logs.repl.v1` to peer regions' Kafka (`logs.raw.v1` with `store_region != origin_region`).
   - **Archival / Compaction Worker** exports aged ClickHouse partitions (`> 7` days) into **S3 Parquet** files and enforces TTL/retention drops.
4. **Query & Federation Path:**
   - **Query Service** authenticates `tenant_id`, checks canonical query cache in Redis (optional), fans out parallel subqueries to target regions (`hot_clickhouse` for recent windows, `s3_parquet` via ClickHouse S3 table functions / query workers for historical windows), deduplicates on `event_id`, merges results, and returns partial responses if a region times out.

### 5.2 High-Level Architecture Diagram

```mermaid
flowchart TB
    subgraph CP["Control Plane (Global / Primary)"]
        REG["Control Plane API<br/>POST /v1/logs/services:register"]
        PG[("PostgreSQL Primary<br/>Tenants | Quotas | PII | Alerts")]
        CDC["Debezium WAL CDC"]
        REG <--> PG
        PG --> CDC
    end

    CDC --> CFG_TOPIC[("Kafka: logs.config.v1<br/>(Compacted)")]

    subgraph REG_A["Region A (south-central-1)"]
        EDGE["Edge / L7 LB"]
        ING["Ingestion Service<br/>Auth | Quota | PII Scrub | Stamp"]
        RED[("Regional Redis<br/>Rate Limit | Idempotency | Dedup")]
        LOC_CACHE["Local In-Process Cache<br/>(Quotas, Routing, PII Rules)"]

        K_RAW[("Kafka: logs.raw.v1")]
        K_REPL[("Kafka: logs.repl.v1<br/>(Scoped DR Stream)")]
        K_DLQ[("Kafka: logs.dlq.v1")]

        CH_CONS["ClickHouse Consumers"]
        CH_HOT[("ClickHouse Hot Tier<br/>ReplicatedMergeTree + Text Index")]
        S3_COLD[("S3 Cold Archive<br/>Parquet + Zstd")]

        FLINK["Apache Flink<br/>Alerting + Broadcast State"]
        NOTIF["Notification Service"]
        REPL_JOB["Async DR Replicator"]
        Q_SVC["Query Service<br/>Fan-out + Dedupe (event_id)"]

        EDGE --> ING
        ING <--> RED
        ING <--> LOC_CACHE
        ING --> K_RAW
        ING --> K_REPL
        ING -. invalid/poison .-> K_DLQ

        K_RAW --> CH_CONS --> CH_HOT
        CH_HOT -. age/TTL export .-> S3_COLD

        K_RAW --> FLINK
        FLINK --> NOTIF
        NOTIF <--> RED

        K_REPL --> REPL_JOB
        Q_SVC <--> RED
        Q_SVC --> CH_HOT
        Q_SVC --> S3_COLD
    end

    subgraph REG_B["Region B (us-east-1)"]
        K_RAW_B[("Kafka: logs.raw.v1")]
        Q_SVC_B["Query Service (us-east-1)"]
        CH_HOT_B[("ClickHouse Hot Tier")]
    end

    CFG_TOPIC -.-> LOC_CACHE
    CFG_TOPIC -.-> FLINK
    REPL_JOB -- "Async WAN" --> K_RAW_B
    Q_SVC -- "Cross-Region Subquery" --> Q_SVC_B
    Q_SVC_B --> CH_HOT_B
```

### 5.3 Sequence Diagrams — Major Flows

#### A. Service Onboarding & Tenant Placement Flow

```mermaid
sequenceDiagram
    autonumber
    actor Dev as Service / Platform Team
    participant CP as Control Plane API
    participant PG as PostgreSQL Primary
    participant CDC as Debezium WAL CDC
    participant KCFG as Kafka (logs.config.v1)
    participant CACHE as Regional Caches & Flink

    Dev->>CP: POST /v1/logs/services:register (service_name, owner_team, expected_lps, isolated_tenant)
    CP->>PG: BEGIN TX; check team/common tenant capacity & quotas
    alt isolated_tenant == true & capacity OK
        CP->>PG: INSERT INTO tenants (... isolation_mode='dedicated_logical' ...)
    else isolated_tenant == false & team tenant has headroom
        CP->>PG: UPDATE tenants SET max_lps = max_lps + delta WHERE tenant_id = team_tenant
    else non-prod / prototype / low-volume fallback
        CP->>PG: Attach to tnt-common-sandbox (enforce strict quota)
    end
    CP->>PG: INSERT INTO log_services (... status='PROVISIONING' ...); COMMIT
    CP-->>Dev: 202 Accepted (service_id, tenant_id, decision, poll_url)
    PG->>CDC: Emit WAL change event
    CDC->>KCFG: Publish config update
    KCFG-->>CACHE: Stream update to local caches, Redis & Flink Broadcast State
```

#### B. Log Batch Ingestion & Async Fan-Out Flow

```mermaid
sequenceDiagram
    autonumber
    actor Emitter as Log Emitter (Fluent Bit / OTel / SDK)
    participant Edge as Regional Edge / L7 LB
    participant Ing as Ingestion Service
    participant Redis as Regional Redis
    participant KRaw as Kafka (logs.raw.v1)
    participant KRepl as Kafka (logs.repl.v1)
    participant CH as ClickHouse Consumers
    participant Flink as Apache Flink

    Emitter->>Edge: POST /v1/logs:batch (X-Tenant-ID, X-Idempotency-Key, 200 records)
    Edge->>Ing: Forward authenticated request
    Ing->>Redis: SET NX idempotency_key (TTL 10m) & consume max_lps / max_bytes_per_sec tokens
    alt Duplicate batch_id
        Ing-->>Edge: 202 Accepted (idempotent replay)
        Edge-->>Emitter: 202 Accepted
    else Quota exceeded
        Ing-->>Edge: 429 Too Many Requests (Retry-After)
        Edge-->>Emitter: 429 Too Many Requests
    else Allowed
        Ing->>Ing: Scrub PII/secrets & stamp origin_region, ingested_at_ms
        par Durable local Kafka handoff (< 100ms p99)
            Ing->>KRaw: Produce batch (acks=all)
            opt dr_enabled & level >= dr_min_severity
                Ing->>KRepl: Produce scoped DR records (acks=all)
            end
        end
        Ing-->>Edge: 202 Accepted
        Edge-->>Emitter: 202 Accepted
        KRaw-->>CH: Consume & batch-insert into ClickHouse Hot Tier
        KRaw-->>Flink: Consume for real-time error/pattern alert evaluation
    end
```

#### C. Cross-Region Search & Aggregation Query Flow

```mermaid
sequenceDiagram
    autonumber
    actor Client as SRE / Dashboard / Alert Client
    participant QS as Query Service (Local Region)
    participant Redis as Regional Redis (Query Cache)
    participant CH_A as ClickHouse + S3 (Region A)
    participant QS_B as Query Service (Peer Region B)
    participant CH_B as ClickHouse + S3 (Region B)

    Client->>QS: POST /v1/logs/query (tenant_id, regions=[A, B], filter, aggregation, start_ms, end_ms)
    QS->>QS: Authorize tenant_id & compute canonical query hash
    QS->>Redis: GET query_cache:{hash}
    alt Cache Hit
        Redis-->>QS: Cached merged response
        QS-->>Client: 200 OK
    else Cache Miss
        par Parallel regional subquery fan-out
            QS->>CH_A: Query hot ClickHouse & S3 Parquet (timeout: subquery_timeout_ms)
            QS->>QS_B: Subquery for Region B (timeout: subquery_timeout_ms)
            QS_B->>CH_B: Query Region B hot ClickHouse & S3 Parquet
            CH_B-->>QS_B: Region B rows/aggregates + lag_sec
            QS_B-->>QS: Region B result
        end
        alt Peer Region B times out & allow_partial == true
            QS->>QS: Mark B in unavailable_regions; set partial = true
        end
        QS->>QS: Deduplicate overlapping replicated logs by event_id; preserve origin_region; merge aggregates
        QS->>Redis: SET query_cache:{hash} (short TTL)
        QS-->>Client: 200 OK (results, sources_used, unavailable_regions, max_replication_lag_sec)
    end
```

---

## 6. Data Model, Sharding & Partitioning

### 6.1 PostgreSQL Control-Plane Schema

```sql
CREATE TABLE tenants (
  tenant_id           TEXT PRIMARY KEY,
  owner_team          TEXT NOT NULL,
  isolation_mode      TEXT NOT NULL CHECK (isolation_mode IN ('shared_common', 'team_shared', 'dedicated_logical', 'dedicated_physical')),
  max_lps             BIGINT NOT NULL,
  max_bytes_per_sec   BIGINT NOT NULL,
  hot_retention_days  INT NOT NULL DEFAULT 7,
  cold_retention_days INT NOT NULL DEFAULT 90,
  dr_enabled          BOOLEAN NOT NULL DEFAULT FALSE,
  dr_target_regions   TEXT[] NOT NULL DEFAULT '{}',
  dr_min_severity     TEXT NOT NULL DEFAULT 'ERROR',
  status              TEXT NOT NULL DEFAULT 'ACTIVE',
  created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE log_services (
  service_id          TEXT PRIMARY KEY,
  service_name        TEXT NOT NULL,
  tenant_id           TEXT NOT NULL REFERENCES tenants(tenant_id),
  expected_lps        BIGINT NOT NULL,
  expected_bps        BIGINT NOT NULL,
  status              TEXT NOT NULL DEFAULT 'PROVISIONING',
  created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  UNIQUE (tenant_id, service_name)
);

CREATE TABLE pii_redaction_rules (
  rule_id             TEXT PRIMARY KEY,
  tenant_id           TEXT, -- NULL means global platform rule
  field_path          TEXT, -- e.g., 'attributes.card_number' or 'message'
  regex_pattern       TEXT NOT NULL,
  replacement         TEXT NOT NULL DEFAULT '[REDACTED]',
  version             INT NOT NULL DEFAULT 1,
  enabled             BOOLEAN NOT NULL DEFAULT TRUE
);
```

### 6.2 ClickHouse Hot Storage Schema (Columnar + Selective Inverted Text Index)

ClickHouse v26.2+ supports GA native inverted `text` indexes alongside Bloom-filter skip indexes and Zstd columnar compression. We index low-to-moderate cardinality dimensions in the primary sort key and apply a selective `text` index on `message` while avoiding heavy indexing on high-cardinality IDs (`trace_id` uses a Bloom filter instead):

```sql
CREATE TABLE logs_hot (
  tenant_id       LowCardinality(String),
  origin_region   LowCardinality(String),
  service         LowCardinality(String),
  level           LowCardinality(String),
  ts_ms           DateTime64(3, 'UTC'),
  event_id        UUID,
  trace_id        String,
  span_id         String,
  status_code     UInt16,
  message         String CODEC(ZSTD(3)),
  attributes      Map(String, String) CODEC(ZSTD(3)),

  INDEX idx_message_text message TYPE text(tokenizer = 'splitByNonAlpha', preprocessor = lower(message)) GRANULARITY 64,
  INDEX idx_trace_bloom  trace_id TYPE bloom_filter(0.01) GRANULARITY 4
)
ENGINE = ReplicatedMergeTree('/clickhouse/tables/{shard}/logs_hot', '{replica}')
PARTITION BY (toYYYYMMDD(ts_ms), tenant_id)
ORDER BY (tenant_id, service, level, ts_ms, event_id)
TTL toDateTime(ts_ms) + INTERVAL 7 DAY DELETE;
```

### 6.3 S3 Cold Storage Layout (Parquet)

Partitioned to enable fast partition pruning per tenant, region, date, and service:
```text
s3://logs-cold-prod/tenant_id={tenant_id}/store_region={store_region}/dt=YYYY-MM-DD/service={service}/part-{shard}-{uuid}.parquet
```

### 6.4 Sharding & Partitioning Strategy

- **Kafka Partitioning:**
  - `logs.raw.v1`: Keyed by `hash(tenant_id + ":" + service + ":" + shard_bucket)` so events distribute evenly across partitions without hot-spotting on a single `service`.
  - **Tenant Isolation:** Shared tenants (`isolated_tenant: false`) share a general partition pool; `isolated_tenant: true` tenants (`tnt-payments-iso-2`) route to dedicated partition ranges and dedicated consumer groups so noisy neighbors cannot cause head-of-line blocking.
- **ClickHouse Sharding & Ordering Key:**
  - Sharded across ClickHouse shards by `sipHash64(tenant_id, service, intDiv(toUnixTimestamp(ts_ms), 300))` (or dedicated shards for `isolated_tenant: true` / dedicated-physical tenants).
  - `ORDER BY (tenant_id, service, level, ts_ms, event_id)` co-locates all logs for a tenant, service, and severity in contiguous time-ordered granules, making both filtered searches and `GROUP BY` error aggregations fast.

---

## 7. Kafka, Apache Flink, Redis & Query Service Details

### 7.1 Apache Kafka Topics & Configuration

| Topic | Purpose | Partition Key | Retention & Replication |
| :--- | :--- | :--- | :--- |
| `logs.raw.v1` | Durable regional log ingestion buffer | `tenant_id + service + bucket` | `24h–48h` retention, `RF=3`, `acks=all`, Zstd/LZ4 compression |
| `logs.repl.v1` | Scoped cross-region DR replication stream (`ERROR+` / audit / DR tenants) | `tenant_id + origin_region + bucket` | `72h` retention (absorbs WAN outages), `RF=3` |
| `logs.config.v1` | Debezium WAL CDC stream for tenant quotas, PII rules, and alert rules | `tenant_id` (or `global`) | Compacted topic (`cleanup.policy=compact`), `RF=3` |
| `logs.dlq.v1` | Malformed records or poison-pill payloads failing schema/redaction parsing | `tenant_id + service` | `7d` retention for replay/debugging |

### 7.2 Apache Flink (Real-Time Log Alerting & Anomaly Detection)

- **State Architecture:** Consumes `logs.raw.v1` keyed by `(tenant_id, service, alert_rule_id)` and joins with `logs.config.v1` stored in **Flink Broadcast State** (local task-manager memory/state, checkpointed to S3—no external Redis calls per log event).
- **Windowing & Watermarks:** Supports tumbling/sliding windows (e.g., *"more than 500 `ERROR` logs with `status_code=504` in 1 minute"*) with bounded out-of-orderness watermarks (`5s–10s`) and emits alert events to the Notification Service.

### 7.3 Multi-Role Redis Usage & Local Caches

- **Regional Redis Cluster:**
  1. **Rate & Byte Quota Enforcement:** Sliding-window / token-bucket counters per `tenant_id` for `max_lps` and `max_bytes_per_sec` (`429` on breach).
  2. **Batch Idempotency (`X-Idempotency-Key`):** `SET NX` with `10m` TTL so retried client batches after timeouts do not double-count quotas or duplicate processing.
  3. **Alert Notification Deduplication:** Suppresses duplicate alert pages (`SET NX` on `tenant_id + rule_id + fingerprint` with cooldown TTL).
  4. **Hot Query Result Cache (Optional):** Caches canonical SHA-256 digests of `POST /v1/logs/query` payloads (`15s–30s` TTL) for live dashboards.
- **In-Process Service Caches:** Edge, Ingestion, and Query pods maintain short-TTL in-memory caches (`5s–15s`, refreshed via `logs.config.v1` / Redis) for tenant routing, quotas, and compiled PII regexes so the hot path avoids PostgreSQL lookups.

---

## 8. Storage Engine Comparison: ClickHouse vs. Elasticsearch / OpenSearch

ClickHouse (v26.2+) now provides native inverted `text` indexes for token-based search alongside columnar compression, narrowing the gap with Lucene-based search engines—though each excels at different workloads:

| Dimension | ClickHouse + S3 Parquet *(Chosen Primary)* | Elasticsearch / OpenSearch *(Lucene)* |
| :--- | :--- | :--- |
| **Core Storage Architecture** | Columnar storage with per-column Zstd/LZ4 compression + selective inverted `text` and Bloom-filter skip indexes | Document-oriented inverted indexes + doc values + stored `_source` segments |
| **Compression & Disk Cost at `22.1 TB/day`** | **High (`~5x–8x` compression)**; keeps hot NVMe footprint and S3 cold tier economical | **Higher disk & RAM overhead** due to full inverted indexes and JVM/Lucene segment caching |
| **Aggregations & `GROUP BY` Analytics** | **Best-in-class**; scans only referenced columns/granules across billions of rows | Moderate; heavier memory/CPU cost on high-cardinality aggregations |
| **Full-Text Search & Relevance Ranking** | Fast deterministic token/substring matching (`hasToken`, `hasAllTokens`, `text` index), **no BM25/TF-IDF relevance ranking** or linguistic stemmers | **Industry-standard full-text search**: BM25 scoring, phrase proximity, fuzzy matching, analyzers/stemmers, and hit highlighting |
| **Schema & Operations** | Explicit typed columns + `Map`/`JSON` column; minimal shard churn at scale | Dynamic JSON field mapping (convenient, but risks mapping explosion on messy logs) |
| **When to Choose** | High-volume (`10+ TB/day`) structured/semi-structured logs, incident triage, metrics-style `GROUP BY` analytics, and long retention | Heavy unstructured text forensics, relevance-ranked search, or turnkey SIEM/security ecosystems |

---

## 9. Important Additions Often Missed in Logging Designs

To make this design complete for production and senior/staff-level interviews, include these five often-overlooked operational pillars:

1. **Ingestion-Time PII & Secret Redaction:**
   - Unlike numeric metrics, logs frequently leak JWTs, API keys, credit card numbers, or emails inside `message` and `attributes`. Redacting via compiled rules at the Ingestion Service ensures sensitive strings are scrubbed **before** hitting Kafka, ClickHouse, Flink, or S3.
2. **Trace Correlation (`trace_id` & `span_id` First-Class Columns):**
   - Making `trace_id` a dedicated column with a Bloom-filter skip index enables instant cross-service jump-to-logs from distributed traces (and vice versa) without running expensive wildcard scans.
3. **Dynamic Log Sampling / Adaptive Shedding Under Error Storms:**
   - During cascading outages, services often emit repetitive stack traces at `10x–50x` normal rate. Beyond hard `429` caps, supporting tenant-configurable **tail/head sampling** on `DEBUG`/`INFO` or deduplicating identical stack traces preserves `ERROR` visibility while protecting cluster stability.
4. **Live Tail Streaming (`SSE` / `WebSocket` from Kafka or Query Tier):**
   - Engineers actively debugging a deploy expect real-time `tail -f` log streaming (`GET /v1/logs/tail` via Server-Sent Events) routed directly from regional Kafka consumer taps with strict tenant auth and connection caps.
5. **Operational Playbooks & Self-Verification:**
   - **Synthetic Canary Probe:** Emits tagged canary logs every `30s` per region and verifies ingestion-to-ClickHouse visibility (`< 5s`), Flink alert rule firing, and cross-region `event_id` deduplication.
   - **Playbook — Kafka Lag Spike During Outage:** Verify whether lag is isolated (`isolated_tenant: true` consumer pool) or shared; scale ClickHouse consumer replicas, temporarily tighten `DEBUG`/`INFO` rate limits for noisy tenants, and confirm `logs.repl.v1` buffers without blocking local writes.
   - **Playbook — High-Cardinality Attribute / Index Bloat:** Inspect `system.parts` and `system.data_skipping_indices` in ClickHouse; enforce key allowlists on `attributes` (`Map`) and keep `text` indexes scoped strictly to `message` rather than unbounded attributes.
