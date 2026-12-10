# Multi-Tenant Metrics Monitoring System

## 1. Problem Statement

Modern distributed platforms generate massive volumes of numeric time-series telemetry across hundreds or thousands of services, environments, and regions. Without a dedicated, multi-tenant metrics platform, teams suffer from slow dashboard queries, noisy-neighbor contention when one service spikes, duplicate metrics across replicated regions, and runaway storage costs when high-retention raw data sits on expensive block or SSD storage.

We need to design a **multi-tenant, multi-region Distributed Metrics Monitoring System** capable of:
- Onboarding services and provisioning tenants automatically via a lightweight control-plane registration API (`POST /v1/services:register`) based on team ownership, expected throughput (`PPS`), and isolation needs (`isolated_tenant`) rather than manual tenant selection.
- Ingesting high-throughput time-series batches locally per region with `< 100 ms` end-to-end acceptance latency (`p99`), strict tenant isolation, server-side canonicalization + `origin_region` stamping, and `429` backpressure against rate or cardinality abuse.
- Replicating telemetry asynchronously across DCs/regions for disaster recovery and global visibility without slowing local writes or double-counting overlapping points during multi-region queries (`GET /v1/metrics/query_range`).
- Evaluating real-time alert rules dynamically (via WAL CDC + Apache Flink) and deduplicating/routing notifications.
- Operating reliably across multiple regions and DCs with continuous self-verification and infrastructure health monitoring across every underlying store and broker.

---

## 2. Requirements

### 2.1 Functional Requirements

- **Service Registration & Tenant Placement:** Register services via `POST /v1/services:register`, automatically deciding whether to attach to an existing team/org shared tenant with sufficient PPS headroom or provision a new isolated tenant asynchronously (`202 Accepted`), and supporting status polling via `GET /v1/services/{service_id}/status`.
- **High-Throughput Metric Ingestion:** Accept batches of numeric metric samples `(metric_name, tags, ts_ms, value)` scoped to an authenticated tenant, canonicalize tag ordering, compute `series_id` and stamp `origin_region` server-side, and enforce PPS rate and active-series cardinality quotas.
- **Time-Series Range & Cross-Region Queries:** Query metrics by `tenant_id`, optional `regions` / `scope`, metric selector, tag filters, `[start, end]` window, `step_ms`, and aggregations (`avg`, `p99`, `rate`, `sum`, `min`, `max`), spanning hot storage, S3 cold/downsampled rollups, and multiple regions without double-counting replicated points.
- **Real-Time Alerting & Notification Deduplication:** Evaluate stateful window/threshold alert rules updated dynamically at runtime without job restarts, deduplicate and group alert events by deterministic fingerprint, and dispatch to PagerDuty, Slack, or webhooks.
- **Tiered Retention & Downsampling:** Retain recent high-resolution data on fast storage, compact/downsample older data into rollups, and archive long-term history to S3.

### 2.2 Non-Functional Requirements (NFRs), Multi-DC / Multi-Region & Outage Guarantees

- **Throughput & Latency:**
  - Sustained ingestion target: **`500,000` points/sec (`DPS` / `PPS`)** (`~43.2 billion` points/day), with query load around `~1,000` requests/sec (`QPS`).
  - Ingestion acceptance latency: **`< 100 ms` (`p99`)** at the regional entry tier (`202 Accepted` after durable handoff to Kafka).
  - Query latency: sub-second to a few seconds for recent/dashboard ranges; bounded, explicit latency for wide historical S3 range queries or cross-region fan-out.
- **Logical Tenants vs. Physical Infrastructure:**
  - Most tenants share physical infrastructure (Edge, Ingestion, Kafka, Redis, TSDB/Cassandra, S3) with logical isolation via `tenant_id`, per-tenant PPS/cardinality quotas (`429`), composite Kafka keys, and S3 prefixes.
  - `isolated_tenant: true` provisions a dedicated logical tenant (and optionally dedicated shard/prefix/key boundaries when scale or isolation requires), while still amortizing physical capacity when appropriate.
  - **Scaling & Tenant Migration Over Time:** As a service's PPS/DPS grows, quotas and cluster capacity scale out; if a service outgrows a shared tenant or needs strict isolation, we provision a dedicated tenant, cut over new writes via CDC, and bridge old + new `tenant_id`s in the Query Service during transition.
- **Control Plane vs. Data Plane Topology:**
  - **Logically Global Control Plane + Regional Data-Plane Caches:** A single-primary PostgreSQL control plane holds authoritative tenant, service, quota, and alert-rule state (with optional read replicas), while **Debezium WAL CDC** pushes updates to regional caches so local ingestion and alerting never depend on a synchronous cross-region control-plane call.
  - **Active-Active Regional Ingestion & Querying:** Both `south-central-1` and `us-east-1` actively accept local writes and serve queries for their local/scoped workloads, paired with **asynchronous cross-region replication**—not synchronous multi-master active-active across regions.
  - **Querying & Cross-Region Aggregation:** The Control Plane does **not** sit on the hot query data path. The **Query Service** reads cached tenant metadata (active regions, retention tiers, isolation/residency rules), fans out in parallel to requested regions/tiers, deduplicates overlapping replicated points by `(series_id, ts_ms)`, aligns `step_ms` buckets, and merges safely (`sum/count` for `avg`, per-region or sketch/histogram `p99`).
- **Replication Boundaries & Multi-DC / Multi-Region Outage Handling:**
  - **Intra-Region (DC-to-DC / AZ-to-AZ):** Replicates **100% of accepted local telemetry** across AZs/DCs within a region (e.g., `RF=2` or `RF=3` across AZs in `south-central-1`) across local Kafka, TSDB/Cassandra, Redis, and stateless services. Absorbs a single AZ/DC/facility failure locally with zero cross-region hop.
  - **Inter-Region (Region-to-Region for DR):** Runs **asynchronously** over WAN links (`metrics.repl.v1` -> Replicator workers -> peer region) while preserving immutable `origin_region`. Rather than blindly copying 100% of low-priority metrics at full WAN/storage cost, cross-region DR replication is **selective/scoped** by default (e.g., critical/DR-enabled tenants, production services, key SLO/health metrics, or 100% only for explicitly designated Tier-0 tenants/residency rules).
  - **Cross-Region WAN Degradation / Partition:** Because writes are **local-first**, a broken or slow WAN link between `south-central-1` and `us-east-1` does **not** fail local `POST /v1/metrics:batch` writes or block local Flink alerting; async replication queues buffer locally and catch up once the link recovers.
  - **Full Regional Outage / DR Failover (e.g., all AZs in `south-central-1` down):** `us-east-1` continues running for its own workloads and serves any replicated `origin_region="south-central-1"` data present in `us-east-1`. Unreplicated `south-central-1` series, un-flushed emitter buffers (`0–10s`), lagging `metrics.repl.v1` tail data, and local `south-central-1` Flink alert evaluations are unavailable/degraded. The Query Service enforces strict timeouts on `south-central-1`, returns **partial results** from available regions, and surfaces explicit `unavailable_regions` and `max_replication_lag_sec` metadata rather than failing the entire query or hiding missing data.
  - **Cross-Region Fan-Out & `p99`:** Even with replication enabled, cross-region queries fan out to target regions because replication is asynchronous (local writes are fresher) and selective/scoped (no single region necessarily holds 100% of series/history). Multi-region fan-out increases query **`p99`** due to tail-latency amplification (waiting on the slowest region) plus WAN RTT and merge work—so keep single-region queries local, cap sub-query timeouts, and cache hot queries.

---

## 3. Capacity Estimates

### 3.1 Bottom-Up Write Derivation (`500,000` DPS / `PPS`)

Each metric sample `(metric_name, tags, ts_ms, value)` counts as **one data point**.

Assume a baseline fleet of:
- **`100` tenants** × **`5` active service instances per tenant** = **`500` active emitters** (equivalently, `1,000` emitters producing `5,000` points every `10` seconds).
- Each active emitter generates **`10,000` data points every `10` seconds** (for example, `100` active series per emitter × `10` samples per series over `10` seconds, or `200` series × `50` samples).

1. **Points per `10` seconds across all emitters:**
   `500 emitters × 10,000 points per 10s = 5,000,000 points every 10s`
2. **Data Points Per Second (`DPS` / `PPS`):**
   `5,000,000 points / 10 seconds = 500,000 data points/sec`

### 3.2 Batching (`500` Points/Batch) & `10`-Second Buffer Mechanics

- **Batch Limit:** Up to `500` data points per `POST /v1/metrics:batch` call.
- **Max Buffer Window:** `10` seconds (client-side flush timer so low-volume buffers do not sit in memory indefinitely).
- **Latency & Buffer Trade-Off:** Batching reduces HTTP/TLS and gateway overhead, while buffering up to `10` seconds adds **up to `10` seconds of source-side emission/flush delay** before data leaves the emitter. Server-side `< 100 ms` (`p99`) latency measures ingestion acceptance once the batch reaches the Edge/Ingestion tier.
- **HTTP Batch Call Rate at `500,000` DPS:**
  - Per emitter (`1,000` points/sec = `10,000` points per `10s`): `10,000 / 500 = 20` batches of `500` points every `10s` = **`2` HTTP calls/sec per emitter**.
  - Across `500` emitters: `500 × 2` = **`1,000` HTTP batch calls/sec** (`500,000 / 500 = 1,000` batches/sec). *(If an emitter only produces `500` points every `10s`, it flushes `1` batch every `10s`.)*
- **Burst Headroom:** Because `10s` timers can align across emitters, size Edge rate limiters (`429`), Kafka partitions, and Redis checks for **`2x–3x` burst headroom** above `500,000` DPS.

### 3.3 Daily, Monthly & Read Capacity Math

- **Points per `10` seconds:** `5,000,000` points (`10,000` batches)
- **Points per Day:** `500,000 pts/sec × 86,400 sec/day = 43,200,000,000` (`43.2B` points/day, or `~86.4M` batches of `500` points).
- **Points per `30`-Day Month:** `43.2B × 30 ≈ 1.296 trillion` points/month.
- **Read Capacity (`~1,000` QPS):**
  - Baseline external query load is **`~1,000` requests/sec** (`~86.4M` queries/day), matching the `~1,000` batches/sec scale at the API edge while differing in payload/scan shape.
  - A single `GET /v1/metrics/query_range` call may fan out across shards, hot + S3 tiers, and multiple regions (`2x` regional fan-out for cross-region queries), multiplying `1,000` incoming QPS into **`2,000–3,000+` internal sub-queries/sec**.
- **Raw vs. Compressed Wire/Disk Size:**
  - Assume ~`16 bytes` per raw numeric sample (`8B` timestamp + `8B` `float64`) plus ~`8–16 bytes` amortized series/tag overhead per point -> ~`24–32 bytes/point` unpacked (`~12–16 MB/s` raw = `~1.0–1.4 TB/day` raw).
  - With time-series delta/XOR/Zstd compression (~`1.5–3 bytes/point` effective across chunks), compressed data volume is roughly **`~65–130 GB/day`** (`~2.0–3.9 TB/month` per region before replication factor and inverted/series index overhead).
  - With intra-region replication (`RF = 2` or `RF = 3`) plus async cross-DC/cross-region replication to a peer region, raw physical footprint scales by the replication factor.

### 3.4 Retention & Tiering Sizing

- **Hot Tier (TSDB NVMe/SSD — `7` to `14` days):** Holds recent raw high-resolution samples for live dashboards and incident debugging (~`0.5–1.8 TB` compressed per region depending on retention and RF).
- **Warm Tier (Downsampled Rollups — `14` to `30` days):** `1m` / `5m` rollups (`min`, `max`, `avg`, `sum`, `count`) cutting point count by `6x–30x` for weekly/sprint trend queries.
- **Cold Tier (S3 Parquet — `30` days to `1–3+` years):** Partitioned columnar blocks/rollups stored cheaply in object storage (~`2–4 TB/month` compressed before multi-year accumulation).

---

## X. Metric Taxonomy, Golden Signals & Example Payloads

To prevent cardinality explosions (`max_active_series`) while enabling fast multi-region rollups, metrics are standardized across **Infrastructure**, **Service (Four Golden Signals)**, and **Business** layers using **bounded tags** (never high-cardinality IDs like `tx_id`, `user_id`, or `request_id`).

### X.1 Four Golden Signals & Layered Metric Examples

| Layer | Category / Golden Signal | Metric Name | Type | Bounded Tags (`key=value`) | Sample Value |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Infrastructure** | **Saturation** (CPU / Memory) | `node_cpu_utilization_ratio` | Gauge | `env="prod"`, `region="south-central-1"`, `cluster="sc1-prod-a"`, `node_pool="tsdb-hot"` | `0.74` (`74%`) |
| **Infrastructure** | **Saturation** (Queue / Lag) | `kafka_consumer_group_lag_records` | Gauge | `env="prod"`, `region="south-central-1"`, `topic="metrics.raw.v1"`, `consumer_group="tsdb-ingester"` | `1420` |
| **Infrastructure** | **Errors** (Storage / Disk) | `storage_write_errors_total` | Counter | `env="prod"`, `region="south-central-1"`, `store="tsdb-hot"`, `error_code="timeout"` | `3` |
| **Service** | **Latency** (Golden Signal) | `http_request_duration_ms` | Histogram / Summary | `service="payments-orch"`, `env="prod"`, `route="/v1/charge"`, `status_class="2xx"` | `38.4` (`p99: 142.0`) |
| **Service** | **Traffic** (Golden Signal) | `http_requests_total` | Counter | `service="payments-orch"`, `env="prod"`, `method="POST"`, `route="/v1/charge"` | `12450` |
| **Service** | **Errors** (Golden Signal) | `http_request_errors_total` | Counter | `service="payments-orch"`, `env="prod"`, `route="/v1/charge"`, `status_code="503"` | `14` |
| **Service** | **Saturation** (Golden Signal) | `db_connection_pool_in_use_ratio` | Gauge | `service="payment-core"`, `env="prod"`, `db_cluster="pg-payments-primary"` | `0.82` (`82%`) |
| **Business** | **Throughput / Conversion** | `payments_authorized_total` | Counter | `service="payment-core"`, `env="prod"`, `payment_rail="upi"`, `currency="INR"`, `outcome="approved"` | `4890` |
| **Business** | **Revenue / Volume** | `payment_settlement_amount_minor` | Counter / Histogram | `service="payments-settlement"`, `env="prod"`, `merchant_tier="enterprise"`, `currency="USD"` | `1250000` (`$12,500.00`) |
| **Business** | **Domain Failure Rate** | `payments_declined_total` | Counter | `service="payment-core"`, `env="prod"`, `payment_rail="card"`, `decline_reason="insufficient_funds"` | `62` |

### X.2 Cardinality & Aggregation Guardrails Illustrated by These Examples
* **Bounded Tag Enforcement:** Tags such as `service`, `env`, `route` (normalized template, not raw path parameters), `status_class`, and `payment_rail` keep active series bounded; high-cardinality fields (`tx_id`, `customer_id`) belong in logs/traces, not metric tags.
* **Cross-Region & Rollup Math:**
  * **Additive Counters (`http_requests_total`, `payments_authorized_total`):** Sum safely across `south-central-1` and `us-east-1` after `(series_id, ts_ms)` deduplication.
  * **Ratios (`node_cpu_utilization_ratio`, `db_connection_pool_in_use_ratio`):** Store `sum` and `count` (or raw numerator/denominator series) during downsampling so `avg = sum / count` remains exact.
  * **Tail Latency (`http_request_duration_ms`):** Tracked via histogram buckets (`le`) so `p95`/`p99` can be aggregated accurately across pods, time buckets, and regions.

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

- **`202 Accepted`:** Written locally and queued for async cross-DC/cross-region replication:
  ```json
  {
    "accepted": 1,
    "rejected": 0,
    "batch_id": "idem-sc1-991a2b",
    "origin_region": "south-central-1"
  }
  ```
- **`429 Too Many Requests`:** Per-tenant PPS rate limit or active-series cardinality cap exceeded:
  ```json
  {
    "error": "QUOTA_EXCEEDED",
    "reason": "TENANT_PPS_RATE_LIMIT_EXCEEDED",
    "tenant_id": "tnt-payments-1",
    "retry_after_sec": 10
  }
  ```

### 4.3 Range Query API (Single-Region vs. Cross-Region Aggregation)

- **Single-Region Query (`south-central-1` only):**
```http
POST https://query.metrics.internal/v1/metrics/query_range
Authorization: Bearer <tenant_token_tnt_payments_1>
Content-Type: application/json
```

**Request Payload**
```json
{
  "tenant_id": "tnt-payments-1",
  "regions": ["south-central-1"],
  "query": "avg(payment_tx_latency_ms{env=\"prod\", status_class=\"2xx\"})",
  "start_ms": 1796832540000,
  "end_ms": 1796836140000,
  "step_ms": 60000,
  "options": {
    "allow_partial": true,
    "subquery_timeout_ms": 800
  }
}
```

- **Cross-Region Query (`south-central-1` + `us-east-1` merged with deduplication):**
```http
POST https://query.metrics.internal/v1/metrics/query_range
Authorization: Bearer <tenant_token_tnt_payments_1>
Content-Type: application/json
```

**Request Payload**
```json
{
  "tenant_id": "tnt-payments-1",
  "regions": ["south-central-1", "us-east-1"],
  "query": "sum(rate(payments_authorized_total{env=\"prod\", payment_rail=\"upi\"}[1m]))",
  "start_ms": 1796832540000,
  "end_ms": 1796832720000,
  "step_ms": 60000,
  "options": {
    "allow_partial": true,
    "subquery_timeout_ms": 800,
    "deduplicate": true
  }
}
```

```**Response Payload (`200 OK`)**
{
  "status": "success",
  "partial": false,
  "data": {
    "result_type": "matrix",
    "sources_used": ["hot_tsdb"],
    "queried_regions": ["south-central-1", "us-east-1"],
    "unavailable_regions": [],
    "deduplicated_by": ["series_id", "ts_ms"],
    "max_replication_lag_sec": 1.4,
    "series": [
      {
        "series_id": "ser_91a84f2010",
        "metric": "payments_authorized_total",
        "tags": {
          "env": "prod",
          "payment_rail": "upi",
          "origin_region": "south-central-1"
        },
        "values": [
          [1796832540000, 1420.0],
          [1796832600000, 1495.0],
          [1796832660000, 1510.0]
        ]
      },
      {
        "series_id": "ser_34c77b9104",
        "metric": "payments_authorized_total",
        "tags": {
          "env": "prod",
          "payment_rail": "upi",
          "origin_region": "us-east-1"
        },
        "values": [
          [1796832540000, 980.0],
          [1796832600000, 1015.0],
          [1796832660000, 1040.0]
        ]
      }
    ],
    "aggregated_total": [
      [1796832540000, 2400.0],
      [1796832600000, 2510.0],
      [1796832660000, 2550.0]
    ]
  }
}
```

---

## 5. High-Level Flow

1. **Onboarding (`POST /v1/services:register`):** The global control plane authenticates the caller, checks `owner_team` and `isolated_tenant` against existing tenants in **PostgreSQL**, verifies `expected_pps` headroom, decides `ATTACHED_EXISTING` vs. `NEW_TENANT`, persists metadata, and returns `202 Accepted` while background workers and **WAL CDC (Debezium)** push updates to regional caches.
2. **Local Edge & Ingestion (`POST /v1/metrics:batch`):**
   - A service in `south-central-1` (or `us-east-1`) calls its **local** regional Edge Gateway.
   - Edge checks auth/tenant binding, idempotency (`X-Idempotency-Key` / `batch_id`) in **local Redis**, and PPS rate limits (`429`).
   - Ingestion canonicalizes tag keys, computes `series_id` server-side, stamps immutable `origin_region` (e.g., `"south-central-1"`), checks active-series cardinality in **local Redis** (`429`), and publishes to **local Kafka** (`metrics.raw.v1` and `metrics.repl.v1`) while consumer/storage workers drain into the **local TSDB** across multi-AZ/DC replicas within `< 100 ms` (`p99`) acceptance.
3. **Async Cross-DC / Cross-Region Replication:** Local Replicator workers read `metrics.repl.v1` and ship batches asynchronously over the WAN to peer regions (`south-central-1` <-> `us-east-1`), preserving `origin_region` so replicated data is clearly identifiable and idempotent on `(series_id, ts_ms)`.
4. **Local Stateful Alerting (`Kafka` -> `Flink` -> `Notification Service`):** Each region's **Apache Flink** job consumes local `metrics.raw.v1` plus CDC rule updates (`config.rules.v1`), evaluates windows/state transitions (`OK` -> `PENDING` -> `FIRING` -> `RESOLVED`), and emits transitions to the **Notification Service**, which deduplicates by alert fingerprint in **Redis**.
5. **Compaction, Downsampling, Rollups & Cross-Region Querying:** Daily **Spark** jobs compact and downsample older partitions into **S3 Parquet** rollups (`1m`, `5m`, `1h`). For a query, the **Query Service** uses cached tenant metadata to pick active regions/tiers, fans out in parallel to requested regions/storage tiers, deduplicates overlapping replicated samples by `(series_id, ts_ms)`, aligns `step_ms` buckets, and aggregates safely (`sum/count` for `avg`, per-region or sketch/histogram `p99`).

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
            TSDB1[("Local TSDB (VictoriaMetrics / Mimir)\n(Multi-AZ Replicas)")]
            Flink1["Local Flink Alerting"]
            Rep1["Async WAN Replicator"]
        end
        Spark1["Daily Spark Job\n(Compaction & Rollups)"]
        S3_1[("S3 Cold / Rollup Tier\n(south-central-1)")]
    end

    subgraph R2["Region 2: us-east-1 (Multi-DC / Multi-AZ)"]
        subgraph R2_DC1["DC / AZ-1"]
            Edge2["Edge Gateway"]
            Ingest2["Ingestion Service\n(Stamps origin_region=ue-1)"]
            Redis2[("Redis\nIdempotency, Cardinality, Dedup")]
        end
        subgraph R2_DC2["DC / AZ-2"]
            Kafka2["Local Kafka\nmetrics.raw.v1 / metrics.repl.v1 / config.rules.v1"]
            TSDB2[("Local TSDB (VictoriaMetrics / Mimir)\n(Multi-AZ Replicas)")]
            Flink2["Local Flink Alerting"]
            Rep2["Async WAN Replicator"]
        end
        Spark2["Daily Spark Job\n(Compaction & Rollups)"]
        S3_2[("S3 Cold / Rollup Tier\n(us-east-1)")]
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
    Ingest1 --> Kafka1
    Kafka1 --> TSDB1
    Kafka1 --> Flink1
    Kafka1 --> Rep1

    Edge2 <--> Redis2
    Edge2 --> Ingest2 <--> Redis2
    Ingest2 --> Kafka2
    Kafka2 --> TSDB2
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
    participant Kafka as SC Kafka (raw + repl)
    participant Store as SC TSDB (Multi-AZ)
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
            Ingest->>Kafka: Publish metrics.raw.v1 & metrics.repl.v1
            Ingest-->>Edge: Accepted
            Edge-->>App: 202 Accepted (< 100ms p99)
            Kafka->>Store: Drain & write local multi-AZ replicas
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

- **`tenants`**:
  - `tenant_id` (`TEXT PRIMARY KEY`) — e.g., `tnt-payments-1` or `tnt-payments-iso-2`
  - `org_id` (`TEXT NOT NULL`, indexed)
  - `owner_team` (`TEXT NOT NULL`, indexed)
  - `isolated_tenant` (`BOOLEAN NOT NULL DEFAULT FALSE`)
  - `active_regions` (`TEXT[] NOT NULL`) — e.g., `['south-central-1', 'us-east-1']`
  - `max_pps` (`BIGINT NOT NULL`)
  - `max_active_series` (`BIGINT NOT NULL`)
  - `hot_retention_days` (`INT NOT NULL DEFAULT 14`)
  - `cold_retention_days` (`INT NOT NULL DEFAULT 365`)
  - `status` (`TEXT NOT NULL`) — `PROVISIONING` | `ACTIVE` | `SUSPENDED`
  - `created_at`, `updated_at` (`TIMESTAMPTZ`)
- **`services`**:
  - `service_id` (`TEXT PRIMARY KEY`)
  - `service_name` (`TEXT NOT NULL`)
  - `tenant_id` (`TEXT NOT NULL REFERENCES tenants(tenant_id)`)
  - `owner_team` (`TEXT NOT NULL`)
  - `expected_pps` (`BIGINT NOT NULL`)
  - `isolated_tenant` (`BOOLEAN NOT NULL DEFAULT FALSE`)
  - `status` (`TEXT NOT NULL`) — `PROVISIONING` | `ACTIVE`
  - `UNIQUE (tenant_id, service_name)`
- **`alert_rules`**:
  - `rule_id` (`TEXT PRIMARY KEY`)
  - `tenant_id` (`TEXT NOT NULL REFERENCES tenants(tenant_id)`)
  - `name` (`TEXT NOT NULL`)
  - `metric_name` (`TEXT NOT NULL`)
  - `tag_filters_json` (`JSONB NOT NULL`)
  - `aggregation` (`TEXT NOT NULL`) — `avg` | `p99` | `rate` | `sum`
  - `window_sec` (`INT NOT NULL`)
  - `for_duration_sec` (`INT NOT NULL`)
  - `threshold` (`DOUBLE PRECISION NOT NULL`)
  - `group_by_json` (`JSONB NOT NULL`)
  - `notify_channel` (`TEXT NOT NULL`)
  - `enabled` (`BOOLEAN NOT NULL DEFAULT TRUE`)
  - `version` (`BIGINT NOT NULL`)

### 7.2 TSDB Storage Model (Recommended Primary — Clustered TSDB, e.g., VictoriaMetrics / Grafana Mimir)

- **Logical Series Identity:** `series_id = sha256(tenant_id + "|" + metric_name + "|" + canonical_sorted_tags + "|origin=" + origin_region)` (computed server-side; `origin_region` is stamped on initial write and preserved across async replication).
- **Partitioning & Sharding:** Partitioned by `tenant_id` and time blocks/windows, and sharded across storage nodes (such as consistent-hashing to storage nodes in VictoriaMetrics Cluster, or tenant/block partitioning across ingesters and object storage blocks in Grafana Mimir) so chronological chunks of a series colocate for tight delta/XOR compression.
- **Index Structure:** Inverted posting lists mapping `tenant_id` + `tag_key=tag_val` and `metric_name` to matching `series_id`s, then reading compressed sample blocks `[ts_ms, float64_val]`.

### 7.3 Apache Cassandra Storage Model (Wide-Column Alternative)

When evaluating Cassandra as a custom wide-column time-series store:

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

- **Partition Key (`(tenant_id, series_id, time_bucket)`):** Bucketing by `time_bucket` (e.g., 1 hour) prevents unbounded partition growth on long-lived high-PPS series, while keeping a single series's hourly window on one partition for sequential clustering scans by `ts_ms`.
- **Tag Lookup Table (`series_by_tag`):** Maintain an inverted lookup table keyed by `(tenant_id, tag_key, tag_val, metric_name)` -> `series_id` to resolve multi-tag selectors efficiently.

### 7.4 Amazon S3 Cold Storage Model (Parquet + Rollups)

- **Object Path Partitioning:**
  - Raw compacted blocks: `s3://metrics-cold-prod/raw/tenant_id={tenant_id}/store_region={store_region}/dt=YYYY-MM-DD/hh=HH/part-{shard}-{uuid}.parquet`
  - Downsampled rollups (`1m`, `5m`, `1h`): `s3://metrics-cold-prod/rollup_{res}/tenant_id={tenant_id}/store_region={store_region}/dt=YYYY-MM-DD/metric={metric_name}/part-{uuid}.parquet`
- **Parquet Schema Columns:** `tenant_id`, `origin_region`, `store_region`, `series_id`, `metric_name`, `tags_sorted`, `ts_bucket_ms` (or `ts_ms`), `min_val`, `max_val`, `sum_val`, `count_val`, `avg_val`. Partition pruning on `tenant_id`, `store_region`, `dt`, and `metric_name` avoids full-bucket scans.

---

## 8. Persistence Layer, Rollups & Trade-Offs (TSDB vs. Cassandra vs. ClickHouse / Snowflake vs. S3)

### 8.1 Why Clustered TSDB (VictoriaMetrics / Grafana Mimir) Is Recommended
- **Kafka decouples `< 100 ms` ingestion & bursts:** Because Kafka sits right behind the ingestion tier and absorbs immediate bursts before responding `< 100 ms` (`p99`), a clustered TSDB easily meets the `100 ms` ACK SLA while downstream consumers + TSDB nodes scale to sustain `500,000` PPS drain without lag.
- **Superior time-series ergonomics:** Clustered TSDBs provide native delta/XOR compression, inverted tag indexes, time-series query primitives (`rate`, `sum`, `avg`, quantiles), and object-storage tiering without custom wide-column query plumbing.
- **Why Not Snowflake or ClickHouse as the Primary Metrics TSDB:**
  - **Snowflake:** Built for analytical warehousing/BI, not low-latency operational metric serving (`~1,000` QPS) at `43.2B` points/day; better suited as an offline BI/warehouse sink.
  - **ClickHouse:** Strong columnar OLAP engine, better suited as a **high-volume logs or analytical store** than as the primary time-series metrics engine.

### 8.2 Compaction, Downsampling & Rollups
- **Compaction:** Merges smaller immutable blocks into larger, denser blocks and prunes expired data without changing time granularity.
- **Downsampling & Rollups:** Converts older high-frequency raw samples into coarser time buckets (`1m`, `5m`, `1h`) in warm/cold object storage (`S3`) to cut storage cost and speed up wide-range historical queries.
- **Aggregation Correctness Rules:**
  - Merge `sum`, `count`, `min`, and `max` across buckets/regions; compute `avg` from `sum / count` rather than averaging averages.
  - Do not average raw percentiles (`p95`/`p99`); use histograms or quantile sketches where cross-bucket/cross-region quantile rollups are required.
  - Strip high-cardinality labels (such as individual pod/instance IDs) when producing service-level rollups to prevent cardinality explosion.

### 8.3 Store Comparison Matrix

| Aspect | Clustered TSDB (VictoriaMetrics / Mimir) | Apache Cassandra + Custom Layer | S3 Cold Tier (Parquet / Rollups) |
| :--- | :--- | :--- | :--- |
| **Primary Strength** | Purpose-built time-series compression (delta/XOR), fast tag/selector filtering, high write/query efficiency per node | Linear multi-DC write scaling, tunable consistency (`LOCAL_QUORUM`), fine-grained control over wide-column buckets | Very low cost per TB, durable object storage, great for batch Spark compaction & long-term retention |
| **Key Trade-Offs** | Requires careful cardinality management & cluster sizing; operational model differs by engine | No native TSDB tag-inverted index or automatic time-series rollup engine; requires `time_bucket` design, `TimeWindowCompactionStrategy`, and custom tag-to-`series_id` resolution | Higher query latency than hot SSD/RAM; unsuitable for low-latency real-time alerting or sub-second live dashboards |
| **Best Role in Design** | **Recommended Hot Tier** for high-PPS telemetry, tag filtering, and fast recent range queries | **Alternative Wide-Column Option** when existing Cassandra multi-DC expertise or custom bucketing is required | **Warm/Cold Tier (`14–30d+` to years)** populated by daily Spark jobs and queried for historical/audit ranges |

---

## 9. Kafka Design

### 9.1 Topics & Purpose (Per Region)

1. **`metrics.raw.v1`:** Carries canonicalized metric events from the local Ingestion Service for local downstream consumers (such as **Apache Flink** alerting and TSDB/analytics drains).
2. **`metrics.repl.v1`:** Durable local queue of batches/events destined for **async cross-DC / cross-region replication** to peer regions.
3. **`config.rules.v1`:** Carries CDC events from PostgreSQL (`tenants`, `services`, `alert_rules`) via Debezium for zero-downtime hot reloading into regional caches and Flink.

### 9.2 Partition Key, Ordering & Throughput Strategy

- **Partition Key (`tenant_id + ":" + series_id` or `tenant_id + ":" + service_name` + hash bucket):**
  - Keying by `tenant_id` + `series_id` (or composite `tenant_id + service + bucket`) ensures points for the same series/service land on ordered partitions while **preventing a single chatty service or tenant from creating a single hot partition** when salted/bucketed across partitions.
  - For `config.rules.v1`, partition by `rule_id` or `tenant_id` so mutations to the same rule/tenant stay strictly ordered.
- **Retention & Backpressure:** Retain `metrics.raw.v1` and `metrics.repl.v1` for e.g. `24–72 hours` with LZ4/Zstd batch compression and `acks=all` (or `min.insync.replicas` tuned to durability target) on critical paths. If Kafka lags or backs up, the Edge/Ingestion tier applies `429` / `503` backpressure rather than letting unbounded queues exhaust memory/disk.

---

## 10. Apache Flink & Redis Details

### 10.1 Apache Flink (Stateful Stream Alerting & Dynamic Rules)

- **Dynamic Rule Loading (Broadcast State):** Each region's Flink job consumes `config.rules.v1` (Debezium CDC from PostgreSQL) into a **Broadcast State** stream paired with the keyed `metrics.raw.v1` stream (`keyBy(tenant_id, rule_id, group_labels_hash)`). Rule additions, threshold changes, or disables take effect at runtime without job restarts.
- **Windowing & State Transitions:** Uses event-time or processing-time windows (with bounded out-of-orderness watermarks) to compute `avg`, `rate`, `sum`, or `p99`/sketch metrics per group key and track alert state transitions (`OK` -> `PENDING` once threshold holds for `for_duration_sec`, `PENDING` -> `FIRING`, and `FIRING` -> `RESOLVED`), emitting transition events to the **Notification Service**.
- **Checkpointing & State Backend:** Uses RocksDB state backend with incremental checkpoints to durable object storage (`S3`) so Flink recovers window and `PENDING`/`FIRING` state quickly after node/task restarts.

### 10.2 Redis (Low-Latency Edge & Ingestion Guardrails)

- **Idempotency Keys:** Stores `batch_id` / `X-Idempotency-Key` with a short TTL (e.g., `5–15 minutes`) so retried batches (`POST /v1/metrics:batch`) do not double-trigger side effects or skew rate counters.
- **Token-Bucket PPS Rate Limiting:** Enforces per-tenant `max_pps` at the Edge (`429 Too Many Requests` with `Retry-After`) with `2x–3x` burst allowance.
- **Active-Series Cardinality Tracking:** Tracks active `series_id`s per `tenant_id` (via HyperLogLog / sets / TTL keys) to reject cardinality explosions (`429`) before they blow up TSDB memory and inverted tag indexes.
- **Alert Notification Deduplication:** Deduplicates rapid alert state emissions by alert fingerprint (`hash(tenant_id, rule_id, group_labels)`) with a suppression/cooldown TTL before sending to PagerDuty, Slack, or webhooks.

---

## 11. Operational Excellence: Self-Verification, Infrastructure Health & Outage Playbooks

- **Continuous Self-Verification (Synthetic & Canary Checks):**
  - Synthetic emitters continuously send known canary series/batches through `POST /v1/metrics:batch` in each region and verify end-to-end presence in local TSDB, async arrival in peer regions (`max_replication_lag_sec`), and Flink alert evaluation—catching silent data drops or lag before customers notice.
- **Infrastructure & Store Health Monitoring:**
  - Monitor Kafka consumer lag, under-replicated partitions, and disk/ISR health; TSDB ingestion rates, active series count, compaction/WAL health, and query `p99`; Redis memory/evictions/latency; PostgreSQL replication/WAL lag; Debezium CDC connector lag; Flink checkpoint duration/failures; and S3/Spark rollup job freshness.
- **Outage & Degradation Playbooks:**
  - **AZ / DC Failure:** Traffic shifts across surviving AZs/DCs in the same region; local `RF=2/3` replicas and Kafka ISR keep writes and reads local with zero cross-region hop.
  - **Cross-Region WAN Outage / High Lag:** Local ingestion and Flink alerting continue unaffected; `metrics.repl.v1` queues buffer and drain on recovery; cross-region queries report elevated `max_replication_lag_sec`.
  - **Full Region Outage (e.g., `south-central-1`):** `us-east-1` continues serving its workloads plus any replicated `origin_region="south-central-1"` data; Query Service times out dead sub-queries fast and returns explicit `partial: true` / `unavailable_regions` metadata.
