# Inventory Management System (IMS) — System Design

## 1. Problem Statement

High-concurrency commerce and fulfillment platforms process thousands of concurrent stock reservations, payment-linked hold confirmations, TTL hold expirations, pre-shipment cancellations, warehouse dispatches, returns/RTOs, and high-frequency availability queries. Coupling stock mutations directly to synchronous cross-service locks, slow read queries, or uncoordinated event emitters leads to overselling, race conditions between payment confirmations and hold expirations, duplicate stock mutations on retries, and tail-latency spikes on critical paths.

This system designs a decoupled, strongly consistent **Inventory Management System (IMS)** focused on warehouse stock balances (`on_hand_qty`, `reserved_qty`, `available_qty`), `SOFT_HOLD` and `FIRM_LOCK` reservations, automatic TTL hold expiration, immutable stock ledger auditing, transactional outbox event publishing, asynchronous read projections in MongoDB, and event/command integration with **OMS**, **WMS**, and **Returns**—while keeping the core design lean and deferring omnichannel store/POS pool routing to later phases:

* **Sub-80 ms `p99` latency** on reservation write APIs (`POST /v1/inventory/reservations`, `/confirm`, `/release`).
* **Sub-30 ms `p99` latency** on balance read queries (`GET /v1/inventory/balances`) with **sub-500 ms `p99` read projection lag**.
* **Strict oversell prevention**, **atomic conditional updates**, **append-only ledger auditing**, **transactional outbox relay**, and **idempotent retries** across HTTP and Kafka.

## 2. Requirements

### 2.1 Functional Requirements

* **Per-SKU, Per-Warehouse Balance Tracking:** Maintain `on_hand_qty`, `reserved_qty`, and derived `available_qty` (`on_hand_qty - reserved_qty`) with database invariants ensuring `on_hand_qty >= 0`, `reserved_qty >= 0`, and `reserved_qty <= on_hand_qty`.
* **Idempotent Reservation Creation (`SOFT_HOLD` and `FIRM_LOCK`):**
  * Support `Idempotency-Key` on write APIs so retries never duplicate holds or double-mutate balances.
  * Create `SOFT_HOLD` reservations with a bounded TTL (`expires_at`) for unpaid/checkout (`PAYMENT_PENDING`) orders, and `FIRM_LOCK` reservations (`expires_at = NULL`) for confirmed/allocated or COD orders.
  * Reject atomically with item-level shortage details (`INSUFFICIENT_STOCK`) when any requested item cannot be satisfied.
* **Payment Confirmation Upgrade (`SOFT_HOLD` $\rightarrow$ `FIRM_LOCK`):** Transition an `ACTIVE` `SOFT_HOLD` to `FIRM_LOCK` (`status = CONFIRMED`, `expires_at = NULL`) when **OMS** issues a confirmation command after payment succeeds.
* **Automatic TTL Hold Expiration:** Scan due `SOFT_HOLD` reservations (`status = ACTIVE AND expires_at <= now()`) via a background **Hold Expiry Sweeper**, conditionally mark them `EXPIRED`, release `reserved_qty`, write an immutable ledger entry, and emit `RESERVATION_EXPIRED` so **OMS** cancels/expires unpaid orders.
* **Late Payment vs. Expiry Race Resolution:** Serialize late payment confirmations against expiry sweeps via conditional row updates (`WHERE status = 'ACTIVE'`); if expiry already released the stock, reject the confirmation (`409 RESERVATION_EXPIRED`) so **OMS** triggers a refund.
* **Pre-Shipment Cancellation:** Release `reserved_qty` when an order is cancelled prior to warehouse shipment (`RELEASE_RESERVATION`).
* **Fulfillment Deduction, Inbound Put-Away & Returns:**
  * Deduct both `on_hand_qty` and `reserved_qty` (`SHIP_DEDUCT`) when **WMS** dispatches a shipment (`SHIPMENT_DISPATCHED`).
  * Increment `on_hand_qty` for inbound warehouse put-away (`INBOUND_PUTAWAY`), cycle count adjustments (`CYCLE_COUNT_ADJUSTMENT`), and inspected sellable returns/RTOs (`RESTOCK_RETURN` / `RESTOCK_RTO`).
* **Immutable Stock Ledger & Transactional Outbox:** Append an immutable `stock_ledger_entries` record and insert `outbox_events` rows inside the same local ACID transaction as the balance/reservation update.
* **High-QPS Balance Read API:** Serve `GET /v1/inventory/balances` from a MongoDB read projection updated asynchronously from `ims.inventory.events.v1`.

### 2.2 Non-Functional Requirements

* **Latency SLAs:**
  * Reservation write path (`POST /v1/inventory/reservations`, `/confirm`, `/release`): **`p99 < 80 ms`**.
  * Balance read path (`GET /v1/inventory/balances`): **`p99 < 30 ms`** with MongoDB projection lag **`p99 < 500 ms`**.
  * Hold expiry sweeper lag: **`p99 < 10 s`** past `expires_at`.
* **Zero Overselling & Atomic Integrity:** Enforce atomic conditional SQL updates (`WHERE on_hand_qty - reserved_qty >= :qty`) on sharded PostgreSQL rather than relying on distributed locks or stale external caches.
* **Pragmatic Simplicity (Avoiding Over-Engineering):** Keep Redis strictly for fast idempotency deduplication/replay (`IN_PROGRESS` / `COMPLETED`) rather than building a hot-SKU cache layer by default; keep hot-SKU hints/guards optional only if telemetry proves severe single-row lock contention on specific SKUs.
* **At-Least-Once Eventing & Idempotency:** Publish reliably from PostgreSQL via the **Transactional Outbox** pattern and enforce consumer deduplication (`event_id`, `command_id`, `mutation_key`) plus conditional state guards.
* **Observability & Auditability:** Maintain an append-only ledger with `correlation_id`, `reference_id`, signed deltas, and post-mutation balance snapshots, paired with full metrics, alerts, and reconciliation jobs.

## 3. Capacity Estimates

Assumptions for baseline peak commerce traffic:

* **Peak Reservation Write Throughput:** `5,000` reservation req/s (`~7,500` item legs/s at `~1.5` items per reservation).
* **Asynchronous Kafka Event Volume:** `4,000–6,000` events/s across outbound (`ims.inventory.events.v1`) and inbound (`oms.inventory.commands.v1`, `wms.stock.events.v1`, `return.events.v1`) topics.
* **Balance Read Traffic (`GET /v1/inventory/balances`):** `25,000–40,000` read req/s served by the MongoDB read projection.
* **Active Balance Footprint:** `~10,000,000` active `(sku_id, warehouse_id)` balance rows across sharded PostgreSQL (`~2–3 GB` raw footprint + indexes across all shards).
* **Append-Only & High-Churn Table Growth (PostgreSQL):**
  * `reservations`, `reservation_items`, `stock_ledger_entries`, and `outbox_events` grow continuously with reservations, expirations, shipments, and returns.
  * Sharded by `sku_id` across PostgreSQL shards and range-partitioned by `created_at` (monthly/weekly partitions for history/ledger; daily/weekly partitions for `outbox_events` with automated partition creation and archival/cleanup).
* **Read Store & Idempotency Footprint:**
  * MongoDB stores denormalized per-SKU availability documents sharded by `{ sku_id: "hashed" }` to absorb `25,000–40,000` read QPS and `~4,000–6,000` projection updates/s.
  * Redis stores short-to-medium TTL idempotency entries (`idem:{key}`) for duplicate request detection and response replay, backed by PostgreSQL unique/mutation constraints.

## 4. Overall High-Level Flow

### 4.1 Create Stock Reservation (`POST /v1/inventory/reservations` — `SOFT_HOLD` / `FIRM_LOCK`)

1. **Idempotency Check:** Caller (**OMS**) sends `POST /v1/inventory/reservations` with `Idempotency-Key` and `X-Correlation-ID`. **IMS** checks Redis (`idem:{key}`). If `COMPLETED` with matching payload hash, it immediately replays the stored response. If `IN_PROGRESS`, it returns a retryable conflict (`409 REQUEST_IN_PROGRESS`). Otherwise it marks the key `IN_PROGRESS`.
2. **Shard Routing & Lock Ordering:** **IMS** maps each `sku_id` to its owning PostgreSQL shard via consistent hashing. For multi-SKU requests spanning shards, **IMS** groups items by shard and executes local transactions in deterministic sorted `(sku_id, warehouse_id)` order to prevent deadlocks.
3. **Atomic Conditional Mutation + Ledger + Outbox Commit:**
   * For `SOFT_HOLD`, **IMS** clamps `ttl_seconds` to policy bounds and stamps `expires_at = now() + effective_ttl`; for `FIRM_LOCK`, `expires_at` is `NULL`.
   * **IMS** executes an atomic conditional update on `inventory_balances`:
     `UPDATE inventory_balances SET reserved_qty = reserved_qty + :qty, version = version + 1, updated_at = now() WHERE sku_id = :sku_id AND warehouse_id = :warehouse_id AND (on_hand_qty - reserved_qty) >= :qty`.
   * If any item fails the conditional stock check, **IMS** rolls back and returns `409 INSUFFICIENT_STOCK` with item-level shortages (and writes a `RESERVATION_REJECTED` outbox event if auditing rejections).
   * On success, **IMS** inserts into `reservations` and `reservation_items`, appends an immutable `stock_ledger_entries` row (`RESERVE_SOFT_HOLD` or `RESERVE_FIRM_LOCK`), and inserts `RESERVATION_CREATED` into `outbox_events` in the same local transaction.
4. **Idempotency Completion:** **IMS** marks the Redis key `COMPLETED` with the response and returns `201 Created` (`p99 < 80 ms`).

### 4.2 Payment Success $\rightarrow$ Upgrade `SOFT_HOLD` to `FIRM_LOCK`

1. Payment succeeds and notifies **OMS**; **OMS** transitions the order from `PAYMENT_PENDING` to `ALLOCATED` / `CONFIRMED` and sends `CONFIRM_RESERVATION` (via `/confirm` or `oms.inventory.commands.v1`).
2. **IMS** executes a conditional update on `reservations` (`WHERE reservation_id = :id AND status = 'ACTIVE' AND reservation_mode = 'SOFT_HOLD'`) setting `reservation_mode = 'FIRM_LOCK'`, `status = 'CONFIRMED'`, and `expires_at = NULL`.
3. In the same local transaction, **IMS** appends a `SOFT_HOLD_TO_FIRM_LOCK` entry to `stock_ledger_entries` and inserts `RESERVATION_CONFIRMED` into `outbox_events`.
4. If the hold already expired (`status = 'EXPIRED'`), `0` rows match and **IMS** returns `409 RESERVATION_EXPIRED` so **OMS** initiates an automatic refund.

### 4.3 Payment Timeout $\rightarrow$ Hold Expiry Sweeper Releases Stock

1. The background **Hold Expiry Sweeper** polls due soft holds (`WHERE reservation_mode = 'SOFT_HOLD' AND status = 'ACTIVE' AND expires_at <= now()`) in small bounded batches ordered by `expires_at`.
2. For each due reservation, **IMS** runs a local transaction on the owning shard: conditionally sets `status = 'EXPIRED'`, decrements `reserved_qty` on `inventory_balances`, inserts a `RELEASE_EXPIRED` row into `stock_ledger_entries`, and inserts `RESERVATION_EXPIRED` into `outbox_events`.
3. The outbox relay publishes `RESERVATION_EXPIRED` to `ims.inventory.events.v1`; **OMS** consumes it and transitions any still-unpaid order to `CANCELLED` / `PAYMENT_EXPIRED`, while **Inventory Query Service** updates MongoDB.

### 4.4 Cancellation, Warehouse Fulfillment & Returns

* **Pre-Shipment Cancellation (`RELEASE_RESERVATION`):** Conditionally transitions `ACTIVE` or `CONFIRMED` reservation to `RELEASED`, decrements `reserved_qty`, appends `RELEASE_CANCELLED` to `stock_ledger_entries`, and emits `RESERVATION_RELEASED`.
* **Warehouse Shipment (`SHIPMENT_DISPATCHED` on `wms.stock.events.v1`):** Conditionally decrements both `on_hand_qty` and `reserved_qty` (`WHERE on_hand_qty >= :qty AND reserved_qty >= :qty`), updates item status to `SHIPPED`, appends `SHIP_DEDUCT` to `stock_ledger_entries`, and emits `STOCK_DEDUCTED`.
* **Inbound Put-Away, Cycle Counts & Returns (`wms.stock.events.v1` / `return.events.v1`):** Increments `on_hand_qty` on put-away (`INBOUND_PUTAWAY`), cycle count (`CYCLE_COUNT_ADJUSTMENT`), or inspected sellable returns/RTOs (`RESTOCK_RETURN` / `RESTOCK_RTO`), appends the corresponding ledger row, and emits `STOCK_RESTORED` / balance update events.

### 4.5 End-to-End Sequence Diagrams (Mermaid)

#### A. Reservation Creation & Payment Upgrade / Expiry

```mermaid
sequenceDiagram
    autonumber
    participant OMS as OMS / Checkout
    participant IMS as Inventory Service (IMS)
    participant Redis as Redis (Idempotency)
    participant PG as Sharded PostgreSQL (sku_id)
    participant Sweeper as Hold Expiry Sweeper
    participant Relay as Outbox Relay
    participant Kafka as Apache Kafka

    OMS->>IMS: POST /v1/inventory/reservations (Idempotency-Key, SOFT_HOLD)
    IMS->>Redis: Check / set idem:{key} (IN_PROGRESS)
    alt Cached COMPLETED
        Redis-->>IMS: Stored 201 Response
        IMS-->>OMS: 201 Created (Replayed)
    else New Request
        rect rgb(235, 245, 255)
            Note over IMS,PG: Local ACID TX on Shard(sku_id)
            IMS->>PG: Conditional UPDATE inventory_balances (available >= qty)
            IMS->>PG: INSERT reservations, reservation_items, stock_ledger_entries
            IMS->>PG: INSERT outbox_events (RESERVATION_CREATED)
            PG-->>IMS: COMMIT
        end
        IMS->>Redis: Store COMPLETED response
        IMS-->>OMS: 201 Created (reservation_id, expires_at)
    end

    PG->>Relay: Read unpublished outbox_events
    Relay->>Kafka: Publish RESERVATION_CREATED to ims.inventory.events.v1

    alt Payment Succeeds Before Expiry
        OMS->>IMS: POST /v1/inventory/reservations/{id}/confirm (FIRM_LOCK)
        IMS->>PG: Conditional UPDATE reservations (mode=FIRM_LOCK, status=CONFIRMED, expires_at=NULL)
        IMS->>PG: INSERT stock_ledger_entries + outbox_events (RESERVATION_CONFIRMED)
        IMS-->>OMS: 200 OK
    else Payment Does Not Arrive Before expires_at
        Sweeper->>PG: Query SOFT_HOLD where status=ACTIVE and expires_at <= now()
        Sweeper->>PG: Conditional UPDATE status=EXPIRED + decrement reserved_qty + ledger + outbox
        Relay->>Kafka: Publish RESERVATION_EXPIRED
        Kafka-->>OMS: Consume RESERVATION_EXPIRED -> Cancel/Expire unpaid order
    end
```

#### B. Outbox Relay, Read Projection & Fulfillment/Return Events

```mermaid
sequenceDiagram
    autonumber
    participant WMS as WMS / Return Service
    participant Kafka as Apache Kafka (Key: sku_id)
    participant IMS as IMS Consumers
    participant PG as Sharded PostgreSQL (sku_id)
    participant Relay as Outbox Relay
    participant OQS as Inventory Query Service
    participant Mongo as MongoDB Read Store

    WMS->>Kafka: Publish SHIPMENT_DISPATCHED / RETURN_INSPECT_COMPLETED
    Kafka->>IMS: Consume event (dedup by event_id)
    rect rgb(235, 245, 255)
        Note over IMS,PG: Local ACID TX on Shard(sku_id)
        IMS->>PG: Conditional UPDATE inventory_balances
        IMS->>PG: INSERT stock_ledger_entries (SHIP_DEDUCT / RESTOCK_RETURN)
        IMS->>PG: INSERT outbox_events (STOCK_DEDUCTED / STOCK_RESTORED)
        PG-->>IMS: COMMIT
    end

    PG->>Relay: Poll / stream unpublished outbox_events
    Relay->>Kafka: Publish to ims.inventory.events.v1 (Key: sku_id)
    Relay->>PG: Mark published_at = now()

    Kafka->>OQS: Consume ims.inventory.events.v1
    OQS->>Mongo: Upsert SKU availability doc (version/timestamp ordered)
```

## 5. Architecture Diagram (Mermaid)

```mermaid
flowchart TB
    OMS["OMS / Checkout"]
    WMS["Warehouse (WMS)"]
    RET["Return Service"]

    subgraph WriteDomain["IMS Write & State Domain (p99 < 80 ms)"]
        IMS["Inventory Management Service<br/>(SOFT_HOLD / FIRM_LOCK State Machine)"]
        Sweeper["Hold Expiry Sweeper<br/>(TTL Expiry & Stock Release)"]
        Redis["Redis<br/>(Idempotency Deduplication & Replay)"]
        PG[("Sharded PostgreSQL<br/>Shard Key: sku_id<br/>balances | reservations | resv_items<br/>stock_ledger_entries | outbox_events")]
        Relay["Outbox Relay<br/>(At-Least-Once Publisher)"]
    end

    Kafka{{"Apache Kafka (Partition Key: sku_id)<br/>ims.inventory.events.v1 | oms.inventory.commands.v1<br/>wms.stock.events.v1 | return.events.v1"}}

    subgraph ReadDomain["IMS Read Projection Domain (p99 < 30 ms)"]
        OQS["Inventory Query Service<br/>(Event Projector & Balance API)"]
        Mongo[("MongoDB Read Store<br/>Shard Key: { sku_id: 'hashed' }<br/>sku_availability_views")]
    end

    OMS -->|"POST /reservations<br/>POST /{id}/confirm<br/>POST /{id}/release"| IMS
    OMS -->|"GET /v1/inventory/balances"| OQS

    IMS <--> Redis
    IMS -->|"Local ACID TX"| PG
    Sweeper -->|"Local ACID TX"| PG
    PG --> Relay
    Relay --> Kafka

    OMS <-->|"oms.inventory.commands.v1<br/>ims.inventory.events.v1"| Kafka
    WMS -->|"wms.stock.events.v1"| Kafka
    RET -->|"return.events.v1"| Kafka
    Kafka --> IMS

    Kafka --> OQS
    OQS <--> Mongo
```

## 6. API Design & Payloads

### 6.1 Common Headers & Idempotency Contract

* **`Idempotency-Key`** (required on mutating `POST` calls): Unique client/caller key per logical write attempt.
  * Same `Idempotency-Key` + matching payload hash while `COMPLETED` $\rightarrow$ replays stored HTTP status and response body.
  * Same `Idempotency-Key` + matching payload hash while `IN_PROGRESS` $\rightarrow$ returns `409 Conflict` (`REQUEST_IN_PROGRESS`) for retry with backoff.
  * Same `Idempotency-Key` + mismatched payload hash $\rightarrow$ returns `409 Conflict` (`IDEMPOTENCY_PAYLOAD_MISMATCH`).
* **`X-Correlation-ID`** (required): Propagates request trace context across **OMS**, **IMS**, **WMS**, and **Return Service**.
* **`X-Caller-Service`** (recommended): Identifies calling service (e.g., `oms-order-service`).

### 6.2 Endpoints & Sample Payloads

#### A. Create Stock Reservation — `POST /v1/inventory/reservations`

* **Request Body:**

```json
{
  "reservation_request_id": "resv_req_ord_9001_attempt_1",
  "order_id": "ord_9001",
  "reservation_mode": "SOFT_HOLD",
  "ttl_seconds": 600,
  "items": [
    {
      "line_item_id": "li_1",
      "sku_id": "SKU-10482",
      "warehouse_id": "WH-BLR-01",
      "quantity": 2
    },
    {
      "line_item_id": "li_2",
      "sku_id": "SKU-88310",
      "warehouse_id": "WH-BLR-01",
      "quantity": 1
    }
  ]
}
```

* **Response Body (`201 Created`):**

```json
{
  "reservation_id": "rsv_7749201",
  "reservation_request_id": "resv_req_ord_9001_attempt_1",
  "order_id": "ord_9001",
  "reservation_mode": "SOFT_HOLD",
  "status": "ACTIVE",
  "expires_at": "2026-11-29T10:08:00Z",
  "items": [
    {
      "line_item_id": "li_1",
      "sku_id": "SKU-10482",
      "warehouse_id": "WH-BLR-01",
      "quantity": 2,
      "status": "ACTIVE"
    },
    {
      "line_item_id": "li_2",
      "sku_id": "SKU-88310",
      "warehouse_id": "WH-BLR-01",
      "quantity": 1,
      "status": "ACTIVE"
    }
  ],
  "created_at": "2026-11-29T09:58:00Z"
}
```

* **Failure Response (`409 Conflict` — Insufficient Stock):**

```json
{
  "error_code": "INSUFFICIENT_STOCK",
  "message": "Insufficient available stock to fulfill all requested items",
  "correlation_id": "corr_ord_9002_a1",
  "shortages": [
    {
      "line_item_id": "li_1",
      "sku_id": "SKU-10482",
      "warehouse_id": "WH-BLR-01",
      "requested_qty": 5,
      "available_qty": 2
    }
  ]
}
```

#### B. Confirm / Upgrade Reservation to Firm Lock — `POST /v1/inventory/reservations/{reservation_id}/confirm`

* **Request Body:**

```json
{
  "command_id": "cmd_pay_ok_ord_9001",
  "order_id": "ord_9001",
  "target_mode": "FIRM_LOCK",
  "reason": "PAYMENT_CAPTURED"
}
```

* **Response Body (`200 OK`):**

```json
{
  "reservation_id": "rsv_7749201",
  "order_id": "ord_9001",
  "reservation_mode": "FIRM_LOCK",
  "status": "CONFIRMED",
  "expires_at": null,
  "updated_at": "2026-11-29T10:00:15Z"
}
```

*(Returns `409 Conflict` with `"error_code": "RESERVATION_EXPIRED"` if the soft hold already expired.)*

#### C. Release Reservation — `POST /v1/inventory/reservations/{reservation_id}/release`

* **Request Body:**

```json
{
  "command_id": "cmd_rel_ord_9010",
  "order_id": "ord_9010",
  "reason": "ORDER_CANCELLED_PRE_SHIP"
}
```

* **Response Body (`200 OK`):**

```json
{
  "reservation_id": "rsv_7749310",
  "order_id": "ord_9010",
  "status": "RELEASED",
  "released_at": "2026-11-29T10:05:00Z"
}
```

#### D. Read Stock Balances — `GET /v1/inventory/balances?sku_ids=SKU-10482,SKU-88310&warehouse_ids=WH-BLR-01`

* **Response Body (`200 OK`):**

```json
{
  "as_of": "2026-11-29T10:06:00Z",
  "balances": [
    {
      "sku_id": "SKU-10482",
      "warehouse_id": "WH-BLR-01",
      "on_hand_qty": 120,
      "reserved_qty": 15,
      "available_qty": 105,
      "version": 842
    }
  ]
}
```

## 7. Choice of Database & State Stores per Component

| Component / Service | Selected Store(s) | Why This Fits |
| :--- | :--- | :--- |
| **IMS Write & State Machine (Balances, Holds, Ledger, Outbox)** | **Sharded PostgreSQL** (shard key: `sku_id`) + **Redis** (idempotency keys only) | PostgreSQL provides ACID transactions, atomic conditional updates (`WHERE on_hand_qty - reserved_qty >= qty`), row-level lock/deadlock protection, and co-located ledger + outbox writes per `sku_id` shard. Redis gives fast duplicate-request replay/locking without adding speculative hot-SKU caching complexity. |
| **IMS Expiry Sweeper & Outbox Relay** | **Sharded PostgreSQL** + **Apache Kafka** | Bounded batch scans on partial expiry indexes (`WHERE reservation_mode = 'SOFT_HOLD' AND status = 'ACTIVE' AND expires_at <= now()`) and unpublished outbox rows (`WHERE published_at IS NULL`) guarantee atomic state transitions and at-least-once event delivery. |
| **Inventory Query Service (High-QPS Reads)** | **MongoDB** (shard key: `{ sku_id: "hashed" }`) | Serves `25,000–40,000` read QPS at `p99 < 30 ms` using denormalized per-SKU warehouse balance documents projected asynchronously from `ims.inventory.events.v1`, keeping read spikes off transactional write shards. |

## 8. Database Details, Schemas, Sharding & Partitioning

### 8.1 Sharding & Partitioning Strategy

* **PostgreSQL Shard Key (`sku_id`):** Consistent hashing routes `inventory_balances`, `reservations`, `reservation_items`, `stock_ledger_entries`, and `outbox_events` for a SKU to the same shard for local ACID transactions. Multi-SKU requests across shards run per-shard transactions in sorted `(sku_id, warehouse_id)` order.
* **PostgreSQL Time Partitioning (`RANGE (created_at)`):** Applied per shard to `reservations`, `reservation_items`, `stock_ledger_entries`, and `outbox_events` (with pre-created intervals and a `DEFAULT` partition safety net). `inventory_balances` remains unpartitioned per shard with primary key `(sku_id, warehouse_id)`.
* **Ledger Immutability:** `UPDATE` and `DELETE` on `stock_ledger_entries` are revoked from the application role and blocked via a `BEFORE UPDATE OR DELETE` trigger; corrections are recorded as new append-only adjustment entries.
* **MongoDB Shard Key:** `{ sku_id: "hashed" }` across `sku_availability_views` documents for uniform chunk distribution and fast `sku_id` lookups.

### 8.2 PostgreSQL DDL Schemas

```sql
CREATE TABLE inventory_balances (
    sku_id          VARCHAR(64)  NOT NULL,
    warehouse_id    VARCHAR(64)  NOT NULL,
    on_hand_qty     BIGINT       NOT NULL DEFAULT 0 CHECK (on_hand_qty >= 0),
    reserved_qty    BIGINT       NOT NULL DEFAULT 0 CHECK (reserved_qty >= 0),
    version         BIGINT       NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (sku_id, warehouse_id),
    CONSTRAINT chk_reserved_lte_on_hand CHECK (reserved_qty <= on_hand_qty)
);

CREATE INDEX idx_inv_balances_warehouse_sku
    ON inventory_balances (warehouse_id, sku_id);

CREATE TABLE reservations (
    reservation_id          VARCHAR(64)  NOT NULL,
    reservation_request_id  VARCHAR(128) NOT NULL,
    idempotency_key         VARCHAR(128) NOT NULL,
    order_id                VARCHAR(64)  NOT NULL,
    primary_sku_id          VARCHAR(64)  NOT NULL,
    reservation_mode        VARCHAR(16)  NOT NULL CHECK (reservation_mode IN ('SOFT_HOLD', 'FIRM_LOCK')),
    status                  VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'CONFIRMED', 'EXPIRED', 'RELEASED', 'CONSUMED')),
    expires_at              TIMESTAMPTZ  NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (reservation_id, created_at),
    CONSTRAINT uq_reservations_idem_key_created UNIQUE (idempotency_key, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_reservations_soft_hold_expiry
    ON reservations (expires_at, reservation_id, created_at)
    WHERE reservation_mode = 'SOFT_HOLD' AND status = 'ACTIVE' AND expires_at IS NOT NULL;

CREATE INDEX idx_reservations_order_id
    ON reservations (order_id, created_at);

CREATE TABLE reservation_items (
    reservation_item_id  VARCHAR(64)  NOT NULL,
    reservation_id       VARCHAR(64)  NOT NULL,
    line_item_id         VARCHAR(64)  NOT NULL,
    sku_id               VARCHAR(64)  NOT NULL,
    warehouse_id         VARCHAR(64)  NOT NULL,
    quantity             BIGINT       NOT NULL CHECK (quantity > 0),
    item_status          VARCHAR(16)  NOT NULL CHECK (item_status IN ('ACTIVE', 'CONFIRMED', 'EXPIRED', 'RELEASED', 'SHIPPED')),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (reservation_item_id, created_at),
    CONSTRAINT uq_resv_item_natural UNIQUE (reservation_id, line_item_id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_resv_items_reservation_id
    ON reservation_items (reservation_id, created_at);

CREATE INDEX idx_resv_items_sku_wh
    ON reservation_items (sku_id, warehouse_id, created_at);

CREATE TABLE stock_ledger_entries (
    ledger_entry_id     VARCHAR(64)  NOT NULL,
    mutation_key        VARCHAR(128) NOT NULL,
    sku_id              VARCHAR(64)  NOT NULL,
    warehouse_id        VARCHAR(64)  NOT NULL,
    entry_type          VARCHAR(32)  NOT NULL CHECK (entry_type IN (
        'RESERVE_SOFT_HOLD',
        'RESERVE_FIRM_LOCK',
        'SOFT_HOLD_TO_FIRM_LOCK',
        'RELEASE_EXPIRED',
        'RELEASE_CANCELLED',
        'SHIP_DEDUCT',
        'INBOUND_PUTAWAY',
        'RESTOCK_RETURN',
        'RESTOCK_RTO',
        'CYCLE_COUNT_ADJUSTMENT'
    )),
    delta_on_hand       BIGINT       NOT NULL,
    delta_reserved      BIGINT       NOT NULL,
    after_on_hand_qty   BIGINT       NOT NULL CHECK (after_on_hand_qty >= 0),
    after_reserved_qty  BIGINT       NOT NULL CHECK (after_reserved_qty >= 0),
    reference_type      VARCHAR(32)  NOT NULL,
    reference_id        VARCHAR(64)  NOT NULL,
    correlation_id      VARCHAR(128) NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (ledger_entry_id, created_at),
    CONSTRAINT uq_ledger_mutation_key_created UNIQUE (mutation_key, created_at),
    CONSTRAINT chk_ledger_after_reserved_lte_on_hand CHECK (after_reserved_qty <= after_on_hand_qty)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_ledger_sku_wh_time
    ON stock_ledger_entries (sku_id, warehouse_id, created_at DESC);

CREATE INDEX idx_ledger_reference
    ON stock_ledger_entries (reference_type, reference_id, created_at);

CREATE TABLE outbox_events (
    event_id         UUID         NOT NULL,
    aggregate_type   VARCHAR(32)  NOT NULL,
    aggregate_id     VARCHAR(64)  NOT NULL,
    partition_key    VARCHAR(64)  NOT NULL,
    event_type       VARCHAR(64)  NOT NULL,
    correlation_id   VARCHAR(128) NOT NULL,
    payload          JSONB        NOT NULL,
    published_at     TIMESTAMPTZ  NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (event_id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_outbox_unpublished
    ON outbox_events (created_at, event_id)
    WHERE published_at IS NULL;
```

## 9. Kafka Details, Consumer Groups & Event Payloads

### 9.1 Topics & Partitioning

All topics use `sku_id` as the partition key to preserve causal ordering per SKU and align with PostgreSQL shard routing:

* **`ims.inventory.events.v1` (Outbound via Outbox Relay):** Emits `RESERVATION_CREATED`, `RESERVATION_REJECTED`, `RESERVATION_CONFIRMED`, `RESERVATION_EXPIRED`, `RESERVATION_RELEASED`, `STOCK_DEDUCTED`, and `STOCK_RESTORED` (including post-mutation balance snapshots). Consumed by **OMS**, **Inventory Query Service**, and analytics/audit consumers.
* **`oms.inventory.commands.v1` (Inbound from OMS):** Explicit commands (`CONFIRM_RESERVATION`, `RELEASE_RESERVATION`) consumed by `ims-command-consumer-group` so **IMS** transitions reservation states intentionally rather than coupling to every internal order event.
* **`wms.stock.events.v1` (Inbound from WMS):** Physical warehouse events (`SHIPMENT_DISPATCHED`, `PUTAWAY_COMPLETED`, `CYCLE_COUNT_ADJUSTED`) consumed by `ims-wms-consumer-group`.
* **`return.events.v1` (Inbound from Returns Service):** Post-inspection return/RTO events (`RETURN_INSPECT_COMPLETED`) consumed by `ims-return-consumer-group` to restock sellable items.

### 9.2 Retries, DLQs & Idempotency

* **Retries & DLQ:** Transient failures retry with bounded backoff; persistent or poison-pill messages route to retry/DLQ topics (`ims.inventory.dlq.v1`) with error metadata, alerting, and controlled replay tooling.
* **Idempotency:** Outbox relay publishes `event_id` with at-least-once delivery and marks `published_at`; consumers deduplicate by `event_id` / `command_id` / `mutation_key` and guard transitions with conditional SQL predicates (`WHERE status = 'ACTIVE'`, `on_hand_qty >= :qty`, etc.).

### 9.3 Sample Outbox / Kafka Event Payloads

#### `RESERVATION_CREATED` (`SOFT_HOLD`)

```json
{
  "event_id": "9f4c2b10-8a73-4c5e-9d12-3b7e8a112001",
  "event_type": "RESERVATION_CREATED",
  "occurred_at": "2026-11-29T09:58:00.120Z",
  "correlation_id": "corr_ord_9001_a1",
  "data": {
    "reservation_id": "rsv_7749201",
    "order_id": "ord_9001",
    "reservation_mode": "SOFT_HOLD",
    "status": "ACTIVE",
    "expires_at": "2026-11-29T10:08:00.120Z",
    "items": [
      {
        "line_item_id": "li_1",
        "sku_id": "SKU-10482",
        "warehouse_id": "WH-BLR-01",
        "quantity": 2,
        "after_on_hand_qty": 120,
        "after_reserved_qty": 17,
        "after_available_qty": 103
      }
    ]
  }
}
```

#### `RESERVATION_CONFIRMED` (`SOFT_HOLD` $\rightarrow$ `FIRM_LOCK`)

```json
{
  "event_id": "7c1d50b2-29a4-4e88-a3c1-19b5f2883003",
  "event_type": "RESERVATION_CONFIRMED",
  "occurred_at": "2026-11-29T10:00:15.890Z",
  "correlation_id": "corr_ord_9001_pay1",
  "data": {
    "reservation_id": "rsv_7749201",
    "order_id": "ord_9001",
    "previous_mode": "SOFT_HOLD",
    "current_mode": "FIRM_LOCK",
    "status": "CONFIRMED",
    "expires_at": null,
    "reason": "PAYMENT_CAPTURED"
  }
}
```

#### `RESERVATION_EXPIRED`

```json
{
  "event_id": "5e6b91c8-70d2-41f3-b82e-94a7c3114004",
  "event_type": "RESERVATION_EXPIRED",
  "occurred_at": "2026-11-29T10:15:01.050Z",
  "correlation_id": "corr_sweeper_20261129_1015",
  "data": {
    "reservation_id": "rsv_7749299",
    "order_id": "ord_9008",
    "released_items": [
      {
        "sku_id": "SKU-88310",
        "warehouse_id": "WH-BLR-01",
        "released_qty": 1,
        "after_on_hand_qty": 50,
        "after_reserved_qty": 4,
        "after_available_qty": 46
      }
    ],
    "reason": "SOFT_HOLD_TTL_ELAPSED"
  }
}
```

## 10. Operational Excellence (OpEx): Alerts, Monitoring & Reconciliation

### 10.1 Key Metrics & SLIs

* **Write Path & PostgreSQL Shards:** Reservation `p95`/`p99` latency, `5xx` error rate, outcome counts (`CREATED_SOFT_HOLD`, `CREATED_FIRM_LOCK`, `INSUFFICIENT_STOCK`, `CONFIRMED`, `EXPIRED`, `RELEASED`), shard CPU/connections/replication lag, row-lock wait duration, deadlock count, and `*_default` partition row counts.
* **Expiry Sweeper, Outbox & Kafka:** Oldest due un-swept `SOFT_HOLD` age, unpublished `outbox_events` count & oldest age, Kafka consumer lag per consumer group, DLQ message count, and late-payment-after-expiry refund triggers.
* **Read Path (Inventory Query Service & MongoDB):** Balance read `p95`/`p99` latency, MongoDB projection lag behind `ims.inventory.events.v1`, stale/duplicate event counts, and MongoDB read latency/cache metrics.

### 10.2 Critical Alerts

* **`ImsWriteLatencyHigh`:** Reservation write API `p99 > 80 ms` or `5xx > 0.5%` for 5m $\rightarrow$ Inspect PostgreSQL shard lock waits, connection pool saturation, or Redis latency.
* **`ImsReadLatencyOrLagHigh`:** Balance read `p99 > 30 ms` or MongoDB projection lag `> 2 s` (target `p99 < 500 ms`) $\rightarrow$ Inspect `ims-query-projection-group` lag, MongoDB shard health, and index hit ratios.
* **`HoldExpiryLagHigh`:** Oldest due `SOFT_HOLD` overdue by `> 30 s` (target `p99 < 10 s`) $\rightarrow$ Check Hold Expiry Sweeper worker health, batch throughput, and shard lock contention.
* **`OutboxRelayStalled`:** Unpublished `outbox_events` age `> 5 s` or relay stalled $\rightarrow$ Check outbox relay health and Kafka broker availability.
* **`KafkaDlqMessageAlert`:** Any message routed to `ims.inventory.dlq.v1` $\rightarrow$ Alert on-call to inspect schema/business error and run controlled replay after fix.
* **`PartitionDefaultNotEmpty`:** Any rows landing in a `*_default` partition $\rightarrow$ Provision upcoming time partitions immediately and inspect partition schedule job.

### 10.3 Periodic Reconciliation Jobs

1. **Ledger-to-Balance Audit (Hourly / Daily per Shard):** Reconciles cumulative or windowed `stock_ledger_entries` deltas against `inventory_balances.on_hand_qty` and `reserved_qty` per `(sku_id, warehouse_id)` and alerts on any discrepancy.
2. **Stuck / Orphan Reservation Scan (Every 5–15 Minutes):** Flags `ACTIVE` `SOFT_HOLD` reservations past `expires_at` + grace window that were not swept, or `CONFIRMED` holds stuck past fulfillment SLA.
3. **PostgreSQL $\leftrightarrow$ MongoDB Projection Reconciliation (Every 15–30 Minutes):** Compares PostgreSQL balance snapshots (`on_hand_qty`, `reserved_qty`, `version`) against MongoDB read documents and refreshes any drifted SKUs.
4. **OMS $\leftrightarrow$ IMS Cross-Check:** Periodically verifies order states in **OMS** (`CANCELLED` / `PAYMENT_EXPIRED`) against active holds in **IMS** to catch and reconcile any missed events.

## 11. Additional Considerations & Open Items

* **Multi-Shard Cross-SKU Partial Failure Policy:** Standardize whether multi-item requests spanning multiple `sku_id` shards auto-compensate committed shards on failure or return per-item allocation results to **OMS**.
* **Hot-SKU Contention Guardrail (Optional):** Keep hot-SKU caching out of the default path, while defining clear telemetry thresholds (e.g., row-lock wait / `p99` spikes on a specific SKU) to enable short-TTL Redis hints or per-SKU concurrency limits during flash sales.
* **Partition Retention & Archival Policy:** Define exact hot/warm/cold retention windows and automated partition detach/drop/archive schedules for `outbox_events`, `stock_ledger_entries`, `reservations`, and `reservation_items`.