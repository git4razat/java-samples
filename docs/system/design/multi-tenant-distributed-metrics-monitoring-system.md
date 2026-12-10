# Multi-Tenant Distributed Metrics Monitoring System — Consolidated Design Document

## 1. Problem Statement

Modern distributed platforms generate massive volumes of numeric time-series telemetry across hundreds or thousands of services, environments, and regions. Without a dedicated, multi-tenant metrics platform, teams suffer from slow dashboard queries, noisy-neighbor contention when one service spikes, duplicate metrics across replicated regions, and runaway storage costs when high-retention raw data sits on expensive block or SSD storage.

We need to design a **multi-tenant, multi-region Distributed Metrics Monitoring System** capable of:
* Onboarding services and provisioning tenants automatically via a lightweight control-plane registration API (`POST /v1/services:register`) based on team ownership, expected throughput (`PPS`), and isolation needs (`isolated_tenant`) rather than manual tenant selection.
* Ingesting high-throughput time-series batches locally per region with `< 100 ms` end-to-end acceptance latency (`p99`), strict tenant isolation, server-side canonicalization + `origin_region` stamping, and `429` backpressure against rate or cardinality abuse.
* Replicating telemetry asynchronously across DCs/regions for disaster recovery and global visibility without slowing local writes or double-counting overlapping points during multi-region queries (`GET /v1/metrics/query_range`).
* Evaluating real-time alert rules dynamically (via WAL CDC + Apache Flink) and deduplicating/routing notifications.
* Operating reliably across multiple regions and DCs with continuous self-verification and infrastructure health monitoring across every underlying store and broker.

---

## 2. Requirements

### 2.1 Functional Requirements

* **Service Registration & Tenant Placement:** Register services via `POST /v1/services:register`, automatically deciding whether to attach to an existing team/org shared tenant with sufficient PPS headroom or provision a new isolated tenant asynchronously (`202 Accepted`), and supporting status polling via `GET /v1/services/{service_id}/status`.
* **High-Throughput Metric Ingestion:** Accept batches of numeric metric samples `(metric_name, tags, ts_ms, value)` scoped to an authenticated tenant, canonicalize tag ordering, compute `series_id` and stamp `origin_region` server-side, and enforce PPS rate and active-series cardinality quotas.
* **Time-Series Range & Cross-Region Queries:** Query metrics by `tenant_id`, optional `regions` / `scope`, metric selector, tag filters, `[start, end]` window, `step_ms`, and aggregations (`avg`, `p99`, `rate`, `sum`, `min`, `max`), spanning hot storage, S3 cold/downsampled rollups, and multiple regions without double-counting replicated points.
* **Real-Time Alerting & Notification Deduplication:** Evaluate stateful window/threshold alert rules updated dynamically at runtime without job restarts, deduplicate and group alert events by deterministic fingerprint, and dispatch to PagerDuty, Slack, or webhooks.
* **Tiered Retention & Downsampling:** Retain recent high-resolution data on fast storage, compact/downsample older data into rollups, and archive long-term history to S3.

### 2.2 Non-Functional Requirements (NFRs), Multi-DC / Multi-Region & Outage Guarantees

* **Throughput & Latency:**
  * Sustained ingestion target: **`500,000` points/sec (PPS)** (`~43.2 billion` points/day), with query load around `~1,000` requests/sec.
  * Ingestion acceptance latency: **`< 100 ms` (`p99`)** at the regional entry tier.
  * Query latency: sub-second to a few seconds for recent/dashboard ranges; bounded, explicit latency for wide historical S3 range queries or cross-region fan-out.
* **Logical Tenants vs. Physical Infrastructure:**
  * Most tenants share physical infrastructure (Edge, Ingestion, Kafka, Redis, TSDB/Cassandra, S3) with logical isolation via `tenant_id`, per-tenant PPS/cardinality quotas (`429`), composite Kafka keys, and S3 prefixes.
  * `isolated_tenant: true` provisions a dedicated logical tenant (and optionally dedicated shard/prefix/key boundaries when scale or isolation requires), while still amortizing physical capacity when appropriate.
  * **Scaling & Tenant Migration Over Time:** As a service's PPS/DPS grows, quotas and cluster capacity scale out; if a service outgrows a shared tenant or needs strict isolation, we provision a dedicated tenant, cut over new writes via CDC, and bridge old + new `tenant_id`s in the Query Service during transition.
* **Control Plane vs. Data Plane Topology:**
  * **Logically Global Control Plane + Regional Data-Plane Caches:** A single-primary PostgreSQL control plane holds authoritative tenant, service, quota, and alert-rule state (with optional read replicas), while **Debezium WAL CDC** pushes updates to regional caches so local ingestion and alerting never depend on a synchronous cross-region control-plane call.
  * **Querying & Cross-Region Aggregation:** The Control Plane does **not** sit on the hot query data path. The **Query Service** reads cached tenant metadata (active regions, retention tiers, isolation/residency rules), fans out in parallel to requested regions/tiers, deduplicates overlapping replicated points by `(series_id, ts_ms)`, aligns `step_ms` buckets, and merges safely (`sum/count` for `avg`, per-region or sketch/histogram `p99`).
* **Multi-DC (Intra-Region) vs. Multi-Region (Inter-Region) Outage Handling:**
  * **Single AZ / Single DC Outage Within a Region:** Replicas of Kafka, TSDB/Cassandra, Redis, and stateless services span multiple DCs/AZs inside each region (`south-central-1` and `us-east-1`), absorbing single-DC/facility failures with zero cross-region round trips.
  * **Cross-Region WAN Degradation / Partition:** Because writes are **local-first**, a broken or slow WAN link between `south-central-1` and `us-east-1` does **not** fail local `POST /v1/metrics:batch` writes or block local Flink alerting; async replication queues buffer locally and catch up once the link recovers.
  * **Full Regional Outage / DR Failover:** Asynchronous cross-DC/cross-region replication (`metrics.repl.v1` $\rightarrow$ Replicator workers $\rightarrow$ peer region) keeps a copy of recent metrics in the peer region with immutable `origin_region`, allowing engineers to query replicated data (`origin_region`) for incident triage and DR dashboards even if a region goes dark.
  * **Global / Cross-Region Rollup Queries:** When querying across `south-central-1` and `us-east-1` together, the Query Service deduplicates `(series_id, ts_ms)` across regions so replicated copies are never double-counted, and surfaces `max_replication_lag_sec` / partial-region status if one region lags or is unreachable.

---

## 3. Capacity Estimates

### 3.1 Ingestion & Storage Math (`500,000` PPS Baseline)

* **Points per Day:** `500,000 pts/sec × 86,400 sec/day = 43,200,000,000` (`43.2B` points/day).
* **Points per 30-Day Month:** `43.2B × 30 ≈ 1.296 trillion` points/month.
* **Raw vs. Compressed Wire/Disk Size:**
  * Assume ~`16 bytes` per raw numeric sample (`8B` timestamp + `8B` `float64`) plus ~`8–16 bytes` amortized series/tag overhead per point $\rightarrow$ ~`24–32 bytes/point` unpacked (`~12–16 MB/s` raw = `~1.0–1.4 TB/day` raw).
  * With time-series delta/XOR/Zstd compression (~`1.5–3 bytes/point` effective across chunks), compressed data volume is roughly **`~65–130 GB/day`** (`~2.0–3.9 TB/month` per region before replication factor and inverted/series index overhead).
  * With intra-region replication (`RF = 2` or `RF = 3`) plus async cross-DC/cross-region replication to a peer region, raw physical footprint scales by the replication factor.

### 3.2 Retention & Tiering Sizing

* **Hot Tier (TSDB NVMe/SSD — `7` to `14` days):** Holds recent raw high-resolution samples for live dashboards and incident debugging (~`0.5–1.8 TB` compressed per region depending on retention and RF).
* **Warm Tier (Downsampled Rollups — `14` to `30` days):** `1m` / `5m` rollups (`min`, `max`, `avg`, `sum`, `count`) cutting point count by `6x–30x` for weekly/sprint trend queries.
* **Cold Tier (S3 Parquet — `30` days to `1–3+` years):** Partitioned columnar blocks/rollups stored cheaply in object storage (~`2–4 TB/month` compressed before multi-year accumulation).

---

## 4. API Design (Concrete Endpoints, Tenants & Regions)

### 4.1 Service Registration & Tenant Placement API

```http
POST [https://controlplane.metrics.internal/v1/services:register](https://controlplane.metrics.internal/v1/services:register)
Authorization: Bearer <service_or_admin_token>
Content-Type: application/json
```

**Request 1 — First Service in `payments` Org (`payments-orch`, Shared Tenant):**
```json
{
  "service_name": "payments-orch",
  "owner_team": "payments",
  "expected_pps": 30000,
  "isolated_tenant": false
}
```

**Response 1 (`202 Accepted` — New Shared Tenant Created):**
```json
{
  "service_id": "svc_2001",
  "tenant_id": "tnt-payments-1",
  "decision": "NEW_TENANT",
  "status": "PROVISIONING",
  "assigned_quotas": {
    "max_pps": 100000,
    "max_active_series": 300000
  },
  "poll_url": "[https://controlplane.metrics.internal/v1/services/svc_2001/status](https://controlplane.metrics.internal/v1/services/svc_2001/status)",
  "regional_ingest_endpoints": {
    "south-central-1": "[https://ingest.south-central-1.metrics.internal/v1/metrics:batch](https://ingest.south-central-1.metrics.internal/v1/metrics:batch)",
    "us-east-1": "[https://ingest.us-east-1.metrics.internal/v1/metrics:batch](https://ingest.us-east-1.metrics.internal/v1/metrics:batch)"
  }
}
```

**Request 2 — Second Service in `payments` Org (`payment-core`, Attaches to `tnt-payments-1`):**
```json
{
  "service_name": "payment-core",
  "owner_team": "payments",
  "expected_pps": 25000,
  "isolated_tenant": false
}
```

**Response 2 (`202 Accepted` — Attached to Existing Shared Tenant When Headroom Fits):**
```json
{
  "service_id": "svc_2002",
  "tenant_id": "tnt-payments-1",
  "decision": "ATTACHED_EXISTING",
  "status": "PROVISIONING",
  "assigned_quotas": {
    "max_pps": 100000,
    "max_active_series": 300000
  },
  "poll_url": "[https://controlplane.metrics.internal/v1/services/svc_2002/status](https://controlplane.metrics.internal/v1/services/svc_2002/status)",
  "regional_ingest_endpoints": {
    "south-central-1": "[https://ingest.south-central-1.metrics.internal/v1/metrics:batch](https://ingest.south-central-1.metrics.internal/v1/metrics:batch)",
    "us-east-1": "[https://ingest.us-east-1.metrics.internal/v1/metrics:batch](https://ingest.us-east-1.metrics.internal/v1/metrics:batch)"
  }
}
```

**Request 3 — High-Scale or Isolated Service (`payments-settlement`, `isolated_tenant: true`):**
```json
{
  "service_name": "payments-settlement",
  "owner_team": "payments",
  "expected_pps": 150000,
  "isolated_tenant": true
}
```

**Response 3 (`202 Accepted` — Dedicated Tenant Provisioned):**
```json
{
  "service_id": "svc_2003",
  "tenant_id": "tnt-payments-iso-2",
  "decision": "NEW_TENANT",
  "status": "PROVISIONING",
  "assigned_quotas": {
    "max_pps": 200000,
    "max_active_series": 600000
  },
  "poll_url": "[https://controlplane.metrics.internal/v1/services/svc_2003/status](https://controlplane.metrics.internal/v1/services/svc_2003/status)",
  "regional_ingest_endpoints": {
    "south-central-1": "[https://ingest.south-central-1.metrics.internal/v1/metrics:batch](https://ingest.south-central-1.metrics.internal/v1/metrics:batch)",
    "us-east-1": "[https://ingest.us-east-1.metrics.internal/v1/metrics:batch](https://ingest.us-east-1.metrics.internal/v1/metrics:batch)"
  }
}
```

**Provisioning Status Check (`GET /v1/services/{service_id}/status`):**
```http
GET [https://controlplane.metrics.internal/v1/services/svc_2001/status](https://controlplane.metrics.internal/v1/services/svc_2001/status)
Authorization: Bearer <service_or_admin_token>
```
```json
{
  "service_id": "svc_2001",
  "tenant_id": "tnt-payments-1",
  "status": "ACTIVE",
  "updated_at": "2026-12-10T06:52:00Z"
}
```

### 4.2 Metric Batch Ingestion API (Local Regional Endpoints)

`payments-orch` running in `south-central-1` posts to its **local** regional endpoint (`south-central-1`), while the instance running in `us-east-1` posts to **its local** regional endpoint (`us-east-1`):

```http
POST [https://ingest.south-central-1.metrics.internal/v1/metrics:batch](https://ingest.south-central-1.metrics.internal/v1/metrics:batch)
Authorization: Bearer <tenant_token_tnt_payments_1>
X-Tenant-ID: tnt-payments-1
X-Idempotency-Key: idem-sc1-991a2b
Content-Type: application/json
```

```json
{
  "batch_id": "idem-sc1-991a2b",
  "points": [
    {
      "metric": "payment_tx_latency_ms",
      "tags": {
        "service": "payments-orch",
        "env": "prod",
        "region": "south-central-1",
        "status": "200"
      },
      "ts_ms": 1796836140000,
      "val": 38.4
    }
  ]
}
```

* **`202 Accepted`:** Written locally and queued for async cross-DC/cross-region replication:
  ```json
  {
    "accepted": 1,
    "rejected": 0,
    "batch_id": "idem-sc1-991a2b",
    "origin_region": "south-central-1"
  }
  ```
* **`429 Too Many Requests`:** Per-tenant PPS rate limit or active-series cardinality cap exceeded:
  ```json
  {
    "error": "QUOTA_EXCEEDED",
    "reason": "TENANT_PPS_RATE_LIMIT_EXCEEDED",
    "tenant_id": "tnt-payments-1",
    "retry_after_sec": 10
  }
  ```

### 4.3 Range Query API (Single-Region vs. Cross-Region Aggregation)

* **Single-Region Query (`south-central-1` only):**
```http
GET [https://query.metrics.internal/v1/metrics/query_range?tenant_id=tnt-payments-1&regions=south-central-1&query=avg(payment_tx_latency_ms](https://query.metrics.internal/v1/metrics/query_range?tenant_id=tnt-payments-1&regions=south-central-1&query=avg(payment_tx_latency_ms){service="payments-orch",env="prod"})&start=1796832540000&end=1796836140000&step_ms=60000
Authorization: Bearer <tenant_token_tnt_payments_1>
```

* **Cross-Region Query (`south-central-1` + `us-east-1` merged with deduplication):**
```http
GET [https://query.metrics.internal/v1/metrics/query_range?tenant_id=tnt-payments-1&regions=south-central-1,us-east-1&query=avg(payment_tx_latency_ms](https://query.metrics.internal/v1/metrics/query_range?tenant_id=tnt-payments-1&regions=south-central-1,us-east-1&query=avg(payment_tx_latency_ms){env="prod"})&start=1796832540000&end=1796836140000&step_ms=60000
Authorization: Bearer <tenant_token_tnt_payments_1>
```

**Response Payload (`200 OK`):**
```json
{
  "status": "success",
  "data": {
    "result_type": "matrix",
    "sources_used": ["hot_tsdb", "s3_cold_rollup"],
    "queried_regions": ["south-central-1", "us-east-1"],
    "deduplicated_by": ["series_id", "ts_ms"],
    "max_replication_lag_sec": 1.4,
    "series": [
      {
        "series_id": "ser_8841c09e12",
        "metric": "payment_tx_latency_ms",
        "tags": {
          "env": "prod",
          "origin_region": "south-central-1"
        },
        "values": [
          [1796832540000, 37.9],
          [1796832600000, 39.1]
        ]
      }
    ]
  }
}
```

---

## 5. High-Level Flow

1. **Onboarding (`POST /v1/services:register`):** The global control plane authenticates the caller, checks `owner_team` and `isolated_tenant` against existing tenants in **PostgreSQL**, verifies `expected_pps` headroom, decides `ATTACHED_EXISTING` vs. `NEW_TENANT`, persists metadata, and returns `202 Accepted` while background workers and **WAL CDC (Debezium)** push updates to regional caches.
2. **Local Edge & Ingestion (`POST /v1/metrics:batch`):**
   * A service in `south-central-1` (or `us-east-1`) calls its **local** regional Edge Gateway.
   * Edge checks auth/tenant binding, idempotency (`X-Idempotency-Key` / `batch_id`) in **local Redis**, and PPS rate limits (`429`).
   * Ingestion canonicalizes tag keys, computes `series_id` server-side, stamps immutable `origin_region` (e.g., `"south-central-1"`), checks active-series cardinality in **local Redis** (`429`), writes to the **local TSDB/Cassandra** store (across multi-AZ/DC replicas within that region), and publishes to **local Kafka** (`metrics.raw.v1` and `metrics.repl.v1`) before returning `202 Accepted`.
3. **Async Cross-DC / Cross-Region Replication:** Local Replicator workers read `metrics.repl.v1` and ship batches asynchronously over the WAN to peer DCs/regions (`south-central-1` $\leftrightarrow$ `us-east-1`), preserving `origin_region` so replicated data is clearly identifiable and idempotent on `(series_id, ts_ms)`.
4. **Local Stateful Alerting (`Kafka` $\rightarrow$ `Flink` $\rightarrow$ `Notification Service`):** Each region's **Apache Flink** job consumes local `metrics.raw.v1` plus CDC rule updates (`config.rules.v1`), evaluates windows/state transitions (`OK` $\rightarrow$ `PENDING` $\rightarrow$ `FIRING` $\rightarrow$ `RESOLVED`), and emits transitions to the **Notification Service**, which deduplicates by alert fingerprint in **Redis**.
5. **Tiering & Cross-Region Querying:** Daily **Spark** jobs compact and downsample older partitions into **S3 Parquet**. For a query, the **Query Service** uses cached tenant metadata to pick active regions/tiers, fans out in parallel to requested regions/storage tiers, deduplicates overlapping replicated samples by `(series_id, ts_ms)`, aligns `step_ms` buckets, and aggregates safely (`sum/count` for `avg`, per-region or sketch/histogram `p99`).

---

## 6. High-Level Design (Topology & Sequence Diagrams)

### 6.1 Multi-Region, Multi-DC (AZ) Topology, Async Replication & Cross-Region Query

```mermaid
flowchart TB
    subgraph GCP["Global Control Plane"]
        RegAPI["POST /v1/services:register"]
        Placement["Tenant Placement Engine\n(Org Lookup + PPS & Isolation)"]
        PG[("PostgreSQL Primary\nTenants, Services, Quotas, Rules")]
        CDC["Debezium WAL CDC"]
    end

    subgraph R1["Region 1: south-central-1 (Multi-DC / Multi-AZ)"]
        subgraph R1_DC1["DC / AZ-1"]
            Edge1["Edge Gateway"]
            Ingest1["Ingestion Service\n(Stamps origin_region=sc-1)"]
            Redis1[("Redis\nIdempotency, Cardinality, Dedup")]
        end
        subgraph R1_DC2["DC / AZ-2"]
            Kafka1["Local Kafka\nmetrics.raw.v1 / metrics.repl.v1 / config.rules.v1"]
            TSDB1[("Local TSDB / Cassandra\n(Multi-AZ Replicas)")]
            Flink1["Local Flink Alerting"]
            Rep1["Async WAN Replicator"]
        end
        Spark1["Daily Spark Job"]
        S3_1[("S3 Cold Tier\n(south-central-1)")]
    end

    subgraph R2["Region 2: us-east-1 (Multi-DC / Multi-AZ)"]
        subgraph R2_DC1["DC / AZ-1"]
            Edge2["Edge Gateway"]
            Ingest2["Ingestion Service\n(Stamps origin_region=ue-1)"]
            Redis2[("Redis\nIdempotency, Cardinality, Dedup")]
        end
        subgraph R2_DC2["DC / AZ-2"]
            Kafka2["Local Kafka\nmetrics.raw.v1 / metrics.repl.v1 / config.rules.v1"]
            TSDB2[("Local TSDB / Cassandra\n(Multi-AZ Replicas)")]
            Flink2["Local Flink Alerting"]
            Rep2["Async WAN Replicator"]
        end
        Spark2["Daily Spark Job"]
        S3_2[("S3 Cold Tier\n(us-east-1)")]
    end

    subgraph QueryLayer["Federated Query & Alert Delivery"]
        QuerySvc["Federated Query Service\n(Fan-Out, Dedup (series_id, ts_ms), Merge)"]
        Notif["Notification Service\n(Fingerprint Dedup + Routing)"]
    end

    RegAPI --> Placement <--> PG --> CDC
    CDC -->|"Config / Quota / Rule Push"| Kafka1
    CDC -->|"Config / Quota / Rule Push"| Kafka2

    Edge1 <--> Redis1
    Edge1 --> Ingest1 <--> Redis1
    Ingest1 --> TSDB1
    Ingest1 --> Kafka1
    Kafka1 --> Flink1
    Kafka1 --> Rep1

    Edge2 <--> Redis2
    Edge2 --> Ingest2 <--> Redis2
    Ingest2 --> TSDB2
    Ingest2 --> Kafka2
    Kafka2 --> Flink2
    Kafka2 --> Rep2

    Rep1 -->|"Async WAN Replication\n(Keeps origin_region=sc-1)"| TSDB2
    Rep2 -->|"Async WAN Replication\n(Keeps origin_region=ue-1)"| TSDB1

    TSDB1 --> Spark1 --> S3_1
    TSDB2 --> Spark2 --> S3_2

    Flink1 --> Notif
    Flink2 --> Notif

    QuerySvc -->|"Local / Cross-Region Fan-Out"| TSDB1
    QuerySvc -->|"Local / Cross-Region Fan-Out"| TSDB2
    QuerySvc --> S3_1
    QuerySvc --> S3_2
```

### 6.2 Service Registration & Tenant Placement Sequence

```mermaid
sequenceDiagram
    autonumber
    participant Client as payments-orch / payment-core
    participant CP as Registration API
    participant DB as PostgreSQL Primary
    participant CDC as Debezium -> Kafka
    participant Regs as Regional Caches (SC-1 & UE-1)

    Client->>CP: POST /v1/services:register (service_name, owner_team, expected_pps, isolated_tenant)
    CP->>DB: Look up team tenant & check PPS headroom
    alt isolated_tenant=false & existing tenant has PPS headroom
        CP->>DB: Attach service to existing tenant_id (status=PROVISIONING)
    else isolated_tenant=true or no headroom / no existing tenant
        CP->>DB: Create new tenant_id + attach service (status=PROVISIONING)
    end
    DB-->>CP: Committed
    CP-->>Client: 202 Accepted (service_id, tenant_id, decision, poll_url, endpoints)
    DB->>CDC: WAL change event
    CDC->>Regs: Push tenant/quota/rule updates to SC-1 & UE-1
    Regs-->>Regs: Warm local caches & provision prefixes -> mark ACTIVE
```

### 6.3 Local Ingestion & Async Cross-Region Replication Sequence

```mermaid
sequenceDiagram
    autonumber
    participant App as payments-orch (south-central-1)
    participant Edge as SC Edge Gateway
    participant Redis as SC Local Redis
    participant Ingest as SC Ingestion Service
    participant Store as SC TSDB / Cassandra (Multi-AZ)
    participant Kafka as SC Kafka (raw + repl)
    participant Flink as SC Flink Alerting
    participant Peer as Peer Region (us-east-1)

    App->>Edge: POST /v1/metrics:batch (Bearer token, X-Tenant-ID, Idempotency-Key, points)
    Edge->>Redis: Check Idempotency-Key & PPS token bucket
    alt Rate limit / quota exceeded
        Edge-->>App: 429 Too Many Requests (Retry-After)
    else Allowed
        Edge->>Ingest: Forward validated batch + tenant_id
        Ingest->>Ingest: Sort tags, compute series_id, stamp origin_region=south-central-1
        Ingest->>Redis: Check active-series cardinality quota
        alt Cardinality exceeded
            Ingest-->>App: 429 Too Many Requests (Retry-After)
        else Within quota
            par Local durable write & stream enqueue
                Ingest->>Store: Write local multi-AZ replicas
                Ingest->>Kafka: Publish metrics.raw.v1 & metrics.repl.v1
            end
            Ingest-->>Edge: Accepted
            Edge-->>App: 202 Accepted (< 100ms p99)
            Kafka->>Flink: Consume metrics.raw.v1 for local alerts
            Kafka-->>Peer: Async WAN replicator ships metrics.repl.v1 (preserves origin_region)
        end
    end
```

### 6.4 Single-Region & Cross-Region Federated Query Sequence

```mermaid
sequenceDiagram
    autonumber
    participant Caller as Dashboard / SRE / API Client
    participant Query as Federated Query Service
    participant Cache as Tenant Metadata Cache
    participant SC as south-central-1 (TSDB + S3)
    participant UE as us-east-1 (TSDB + S3)

    Caller->>Query: GET /v1/metrics/query_range (tenant_id, regions, query, start, end, step_ms)
    Query->>Cache: Verify tenant auth/scope & allowed/active regions
    alt Single region requested (e.g., south-central-1)
        Query->>SC: Query local hot TSDB + pruned S3 partitions
        SC-->>Query: Regional series / rollup buckets
    else Multiple regions requested (e.g., south-central-1, us-east-1)
        par Parallel fan-out
            Query->>SC: Query SC hot TSDB + S3 partitions
            Query->>UE: Query UE hot TSDB + S3 partitions
        end
        SC-->>Query: SC series + replication lag metadata
        UE-->>Query: UE series + replication lag metadata
        Query->>Query: Deduplicate overlapping points by (series_id, ts_ms)
        Query->>Query: Align step_ms buckets & merge (sum/count for avg, per-region/sketch p99)
    end
    Query-->>Caller: 200 OK (merged series, sources_used, max_replication_lag_sec)
```

---

## 7. Data Model

### 7.1 PostgreSQL (Global Control Plane Metadata, Quotas & Alert Rules)

* **`tenants`**:
  * `tenant_id` (`TEXT PRIMARY KEY`) — e.g., `tnt-payments-1` or `tnt-payments-iso-2`
  * `org_id` (`TEXT NOT NULL`, indexed)
  * `owner_team` (`TEXT NOT NULL`, indexed)
  * `isolated_tenant` (`BOOLEAN NOT NULL DEFAULT FALSE`)
  * `active_regions` (`TEXT[] NOT NULL`) — e.g., `['south-central-1', 'us-east-1']`
  * `max_pps` (`BIGINT NOT NULL`)
  * `max_active_series` (`BIGINT NOT NULL`)
  * `hot_retention_days` (`INT NOT NULL DEFAULT 14`)
  * `cold_retention_days` (`INT NOT NULL DEFAULT 365`)
  * `status` (`TEXT NOT NULL`) — `PROVISIONING` | `ACTIVE` | `SUSPENDED`
  * `created_at`, `updated_at` (`TIMESTAMPTZ`)
* **`services`**:
  * `service_id` (`TEXT PRIMARY KEY`)
  * `service_name` (`TEXT NOT NULL`)
  * `tenant_id` (`TEXT NOT NULL REFERENCES tenants(tenant_id)`)
  * `owner_team` (`TEXT NOT NULL`)
  * `expected_pps` (`BIGINT NOT NULL`)
  * `isolated_tenant` (`BOOLEAN NOT NULL DEFAULT FALSE`)
  * `status` (`TEXT NOT NULL`) — `PROVISIONING` | `ACTIVE`
  * `UNIQUE (tenant_id, service_name)`
* **`alert_rules`**:
  * `rule_id` (`TEXT PRIMARY KEY`)
  * `tenant_id` (`TEXT NOT NULL REFERENCES tenants(tenant_id)`)
  * `name` (`TEXT NOT NULL`)
  * `metric_name` (`TEXT NOT NULL`)
  * `tag_filters_json` (`JSONB NOT NULL`)
  * `aggregation` (`TEXT NOT NULL`) — `avg` | `p99` | `rate` | `sum`
  * `window_sec` (`INT NOT NULL`)
  * `for_duration_sec` (`INT NOT NULL`)
  * `threshold` (`DOUBLE PRECISION NOT NULL`)
  * `group_by_json` (`JSONB NOT NULL`)
  * `notify_channel` (`TEXT NOT NULL`)
  * `enabled` (`BOOLEAN NOT NULL DEFAULT TRUE`)
  * `version` (`BIGINT NOT NULL`)

### 7.2 TSDB Storage Model (Scenario A — Clustered TSDB, e.g., VictoriaMetrics / Mimir)

* **Logical Series Identity:** `series_id = sha256(tenant_id + "|" + metric_name + "|" + canonical_sorted_tags + "|origin=" + origin_region)` (computed server-side; `origin_region` is stamped on initial write and preserved across async replication).
* **Partitioning & Sharding:** Partitioned by `tenant_id` and time blocks/windows, and sharded across storage nodes (such as `vminsert` consistent-hashing onto `vmstorage` nodes in VictoriaMetrics Cluster, or tenant/block partitioning across ingesters and object storage blocks in Grafana Mimir) so chronological chunks of a series colocate for tight delta/XOR compression.
* **Index Structure:** Inverted posting lists mapping `tenant_id` + `tag_key=tag_val` and `metric_name` to matching `series_id`s, then reading compressed sample blocks `[ts_ms, float64_val]`.

### 7.3 Apache Cassandra Storage Model (Scenario B — Wide-Column Alternative)

When using Cassandra as a custom wide-column time-series store:

```cql
CREATE TABLE metrics.samples_by_series (
    tenant_id      TEXT,
    metric_name    TEXT,
    series_id      TEXT,
    origin_region  TEXT,
    time_bucket    BIGINT,   -- e.g., epoch_ms / 3600000 (1-hour bucket to bound partition size)
    ts_ms          BIGINT,
    val            DOUBLE,
    tags_sorted    TEXT,
    PRIMARY KEY ((tenant_id, series_id, time_bucket), ts_ms)
) WITH CLUSTERING ORDER BY (ts_ms ASC)
  AND compaction = {
    'class': 'TimeWindowCompactionStrategy',
    'compaction_window_unit': 'HOURS',
    'compaction_window_size': 1
  };
```

* **Partition Key (`(tenant_id, series_id, time_bucket)`):** Bucketing by `time_bucket` (e.g., 1 hour) prevents unbounded partition growth on long-lived high-PPS series, while keeping a single series's hourly window on one partition for sequential clustering scans by `ts_ms`.
* **Tag Lookup Table (`series_by_tag`):** Maintain an inverted lookup table keyed by `(tenant_id, tag_key, tag_val, metric_name)` $\rightarrow$ `series_id` to resolve multi-tag selectors efficiently.

### 7.4 Amazon S3 Cold Storage Model (Parquet + Rollups)

* **Object Path Partitioning:**
  * Raw compacted blocks: `s3://metrics-cold-prod/raw/tenant_id={tenant_id}/store_region={store_region}/dt=YYYY-MM-DD/hh=HH/part-{shard}-{uuid}.parquet`
  * Downsampled rollups (`1m`, `5m`, `1h`): `s3://metrics-cold-prod/rollup_{res}/tenant_id={tenant_id}/store_region={store_region}/dt=YYYY-MM-DD/metric={metric_name}/part-{uuid}.parquet`
* **Parquet Schema Columns:** `tenant_id`, `origin_region`, `store_region`, `series_id`, `metric_name`, `tags_sorted`, `ts_bucket_ms` (or `ts_ms`), `min_val`, `max_val`, `sum_val`, `count_val`, `avg_val`. Partition pruning on `tenant_id`, `store_region`, `dt`, and `metric_name` avoids full-bucket scans.

---

## 8. Persistence Layer & Trade-Offs (TSDB vs. Cassandra vs. S3)

| Aspect | Clustered TSDB (e.g., VictoriaMetrics / Mimir) | Apache Cassandra + Custom Layer | S3 Cold Tier (Parquet / Rollups) |
| :--- | :--- | :--- | :--- |
| **Primary Strength** | Purpose-built time-series compression (delta/XOR), fast tag/selector filtering, high write/query efficiency per node | Linear multi-DC write scaling, tunable consistency (`LOCAL_QUORUM`), fine-grained control over wide-column buckets | Very low cost per TB, durable object storage, great for batch Spark compaction & long-term retention |
| **Key Trade-Offs** | Requires careful cardinality management & cluster sizing; operational model differs by engine (e.g., VictoriaMetrics uses `vminsert`/`vmstorage`/`vmselect` with high compression, while Mimir separates ingesters/queriers/compactors around object-store blocks) | No native TSDB tag-inverted index or automatic time-series rollup engine; requires `time_bucket` design, `TimeWindowCompactionStrategy`, and custom tag-to-`series_id` resolution | Higher query latency than hot SSD/RAM; unsuitable for low-latency real-time alerting or sub-second live dashboards |
| **Best Role in Design** | **Default Hot Tier (Scenario A)** for high-PPS telemetry, tag filtering, and fast recent range queries | **Alternative Hot/Warm Store (Scenario B)** when existing Cassandra multi-DC expertise or custom wide-column partitioning is preferred | **Warm/Cold Tier (`14–30d+` to years)** populated by daily Spark jobs and queried for historical/audit ranges |

---

## 9. Kafka Design

### 9.1 Topics & Purpose (Per Region)

1. **`metrics.raw.v1`:** Carries canonicalized metric events from the local Ingestion Service for local downstream consumers (such as **Apache Flink** alerting and optional analytics/auditing).
2. **`metrics.repl.v1`:** Durable local queue of batches/events destined for **async cross-DC / cross-region replication** to peer regions.
3. **`config.rules.v1`:** Carries CDC events from PostgreSQL (`tenants`, `services`, `alert_rules`) via Debezium for zero-downtime hot reloading into regional caches and Flink.

### 9.2 Partition Key, Ordering & Throughput Strategy

* **Partition Key (`tenant_id + ":" + series_id` or `tenant_id + ":" + service_name` + hash bucket):**
  * Keying by `tenant_id` + `series_id` (or composite `tenant_id + service + bucket`) ensures points for the same series/service land on ordered partitions while **preventing a single chatty service or tenant from creating a single hot partition** when salted/bucketed across partitions.
  * For `config.rules.v1`, partition by `rule_id` or `tenant_id` so mutations to the same rule/tenant stay strictly ordered.
* **Retention & Backpressure:** Retain `metrics.raw.v1` and `metrics.repl.v1` for e.g. `24–72 hours` with LZ4/Zstd batch compression and `acks=all` (or `min.insync.replicas` tuned to durability target) on critical paths. If Kafka lags or backs up, the Edge/Ingestion tier applies `429` / `503` backpressure rather than letting unbounded queues exhaust memory/disk.

---

## 10. Apache Flink & Redis Details

### 10.1 Apache Flink (Stateful Stream Alerting & Dynamic Rules)

* **Dynamic Rule Loading (Broadcast State):** Each region's Flink job consumes `config.rules.v1` (Debezium CDC from PostgreSQL) into a **Broadcast State** stream paired with the keyed `metrics.raw.v1` stream (`keyBy(tenant_id, rule_id, group_labels_hash)`). Rule additions, threshold changes, or disables take effect at runtime without restarting the Flink job.
* **Windowing & State Machine:** Evaluates tumbling/sliding event-time windows with **watermarks and allowed lateness** to tolerate delayed agent batches. Each active series/group tracks `OK` $\rightarrow$ `PENDING` (once `for_duration` is met) $\rightarrow$ `FIRING` $\rightarrow$ `RESOLVED` in RocksDB/Flink managed state backed by periodic checkpoints, and registers timers to detect missing/silent series when configured.
* **Output:** Emits alert state-transition events to the **Notification Service**.

### 10.2 Redis (Low-Latency Ephemeral State & Deduplication — Local Per Region)

* **Idempotency Cache:** Stores `X-Idempotency-Key` / `batch_id` with a short TTL (e.g., `5–15 minutes`) so retried `POST /v1/metrics:batch` requests do not re-execute redundant quota/downstream work.
* **Active-Series Cardinality Tracking (`429` Guard):** Tracks distinct `series_id`s per `tenant_id` over a rolling window (e.g., `1 hour` TTL via HyperLogLog / bounded set + quota lookup) so new series exceeding `max_active_series` immediately trigger `429 Too Many Requests`.
* **Alert Deduplication & Suppression State:** Keyed by `alert_fingerprint = hash(tenant_id, rule_id, sorted_group_labels)` with TTLs and timestamps (`last_state`, `last_notified_at`, `delivery_key`) so the **Notification Service** suppresses duplicate pages on repeated firing ticks, enforces `repeat_interval` cooldowns, and prevents double-sends on webhook/PagerDuty retries.

---

## 11. Platform Health Verification & Infrastructure Observability

Because this system serves multiple tenants across DCs and regions and relies on stateful infrastructure, we monitor both **end-to-end platform accuracy** and **underlying infrastructure health** across every layer:

### 11.1 End-to-End Platform Verification (Canaries, Fairness & Meta-Alerts)
* **Synthetic Canary Probes:** Per-region probe agents write `platform_canary_probe` metrics to shared and isolated tenants every few seconds, query them back via `GET /v1/metrics/query_range` (both locally and across regions), and assert on write latency (`< 100 ms` p99), read-after-write freshness, cross-region replication lag, and alert pipeline liveness.
* **Multi-Tenant Isolation & Quota Checks:** Monitor per-tenant `429` counts (PPS vs. cardinality), active series vs. `max_active_series`, and registration provisioning duration; run automated auth/tenant-scoping tests to verify strict tenant isolation.
* **Dedicated Meta-Monitoring:** Keep an isolated platform-health monitoring/alerting path so infrastructure failures still page on-call if the shared metrics path is degraded.

### 11.2 Underlying Infrastructure Health Checks

| Infrastructure Component | Key Health & Saturation Signals to Monitor | Failure Impact if Unhealthy |
| :--- | :--- | :--- |
| **Apache Kafka** | Consumer **time-lag (`lag_seconds`)** per group/partition (`metrics.raw.v1`, `metrics.repl.v1`, `config.rules.v1`), `UnderReplicatedPartitions` (`0`), `OfflinePartitionsCount` (`0`), broker disk/throttle time | Delayed alerts, stale cross-DC/cross-region replicas, or durability exposure under broker loss |
| **PostgreSQL** | WAL/CDC replication lag & **Debezium WAL slot/disk retention** (preventing unconsumed WAL from bloating disk), connection pool saturation, lock waits, query `p99` | Slow `POST /v1/services:register`, stalled quota/rule propagation, or WAL disk pressure |
| **TSDB Cluster** | Local write & query `p99` latency, WAL/chunk flush errors, NVMe/SSD disk fill, pending compaction backlog, memory/heap pressure, active series churn | Write backpressure (`503`), slower queries, or memory/compaction bottlenecks |
| **Apache Cassandra** | Write/read `p99` latency, `ReadTimeout` / `WriteTimeout` / `UnavailableException` under `LOCAL_QUORUM`, **TimeWindowCompactionStrategy (TWCS)** pending compactions, hinted handoffs, GC pauses | Elevated `LOCAL_QUORUM` latency, stalled compactions, or missed repair/recovery windows |
| **Redis** | `used_memory` vs. `maxmemory`, `evicted_keys` (prematurely evicting idempotency or alert-dedup keys), command `p99` latency, replica lag, cluster slot/failover health | Duplicate batch processing, duplicate alerts, or slower quota/dedup lookups |
| **Apache Flink** | Checkpoint duration/failures, operator backpressure, **watermark lag** (`current_event_time - watermark_ms`), RocksDB/state size, late/dropped records | Delayed alert state transitions (`PENDING` $\rightarrow$ `FIRING`) and heavier restart recovery |
| **Edge, Ingestion, Replicator & Spark S3** | `202` / `429` / `503` rates, `cross_dc_replication_lag_seconds`, Spark compaction/rollup job success & **oldest uncompacted/unarchived partition age** | Throttled ingestion, stale peer-DC/region data, or delayed S3 cold/rollup tiering |
