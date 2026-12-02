# High-Scale Flash Sale System Design

## 1. Problem Statement
Flash sales generate extreme, short-lived traffic spikes (`100,000+` QPS) competing for scarce inventory (`1,000`–`10,000` units per SKU) over a matter of seconds or minutes. Naive database-backed locking or unthrottled application calls cause row lock contention, connection pool exhaustion, cascading timeouts, duplicate claims, or overselling.

The goal is to build a **low-latency (`p99 < 200ms`), high-concurrency, eventual-consistent flash sale platform** that:
- Protects downstream services and databases via edge traffic shaping (**API Gateway** + **Waiting Room**).
- Guarantees **strict atomic inventory reservation** with zero overselling and at most one claim per user per SKU.
- Supports **10-minute reservation holds**, checkout order creation, payment webhook confirmation, automatic expiry release, and durable reconciliation.

---

## 2. Requirements

### 2.1 Functional Requirements
1. **Waiting Room & Admission Control:**
    - Users enter a sale-level Waiting Room during peak bursts and receive a short-lived admission / claim credential (`x-claim-token`) once admitted.
    - The active **Buy** action is enabled only after admission.
2. **Atomic Claim & 10-Minute Hold:**
    - Authenticated, admitted users submit `POST /v1/sales/{saleId}/claims` for a single SKU.
    - Reserve `qty` (typically `1`) atomically, enforce **1 claim per `userId` per `{saleId:skuId}`**, and place a **10-minute hold** (`expEpoch = nowEpoch + 600s`).
    - Support idempotent retries via `Idempotency-Key`.
3. **Checkout & Order Creation (`PENDING_PAYMENT`):**
    - Users with an active, unexpired `RESERVED` hold can initiate checkout (`POST /v1/reservations/{reservationId}/checkout`) to create an order in `PENDING_PAYMENT` state and obtain a payment session/link (e.g., Payfast).
    - Creating a pending order does **not** extend or pause the 10-minute hold deadline.
4. **Payment Confirmation vs. Hold Expiry:**
    - **Payment succeeds before expiry:** Mark reservation and order `CONFIRMED`, remove hold from expiry index, and **do not** increment available stock.
    - **Hold expires before payment (10 minutes elapsed):** Release hold atomically, return stock to available pool (`INCRBY`), mark unpaid `PENDING_PAYMENT` order `EXPIRED`, and emit expiry events.
    - **Late payment after expiry:** Do not confirm expired stock; record payment and route to automated refund/reconciliation.
5. **Durable Ledger, Events & Notifications:**
    - Persist durable reservation, order, and payment records in a relational database (RDBMS), emit domain events reliably via Kafka (using Transactional Outbox where mutating RDBMS state), and send user notifications.

### 2.2 Non-Functional Requirements
- **Latency:** `p99 < 200ms` for `/claims` under `100K` QPS burst load; `< 1ms` fast short-circuit path for known sold-out SKUs.
- **Consistency & Correctness:** Zero overselling (`confirmed + active_reserved + available_stock <= total_stock`); idempotent operations across client retries, webhook retries, and Kafka at-least-once delivery.
- **Availability & Fault Tolerance:** Graceful degradation during shard failover, broker lag, or webhook delays; fast-fail (`503`) rather than thread/connection pileups.
- **Observability & Auditability:** End-to-end correlation via `saleId`, `reservationId`, `orderId`, and `paymentId`; full audit trail and post-sale reconciliation in RDBMS.

---

## 3. SKU Scenarios & Scaling Implications

| Scenario | Characteristics | Key Bottlenecks & Design Response |
| :--- | :--- | :--- |
| **Single SKU Sale** | One flagship item (e.g., `1,000` units of `nove-x`) with `100K` QPS aimed at a single `{saleId:skuId}` slot. | **Extreme single-key/slot contention:** Waiting Room paces admission, **Fast Sold-Out Short-Circuiting** drops `99.9%+` of losing requests in memory (`< 1ms`), and a single-threaded Redis shard executes `reserve.lua` linearly without lock thrashing. |
| **Multi-SKU Sale** | Catalog of tens/hundreds of SKUs in `sale_101` with uneven demand across items. | **Per-SKU isolation:** Co-locate keys per `{saleId:skuId}` rather than per `saleId` so a hot SKU does not block unrelated SKUs on other Redis Cluster shards; sold-out caching is keyed per `{saleId:skuId}`. |
| **Hero SKU + Tail SKUs** | One viral "Hero SKU" draws `70–80%` of traffic while remaining SKUs draw `20–30%`. | **Hot-shard protection & capacity isolation:** Pin Hero SKU on a dedicated/well-sized shard if needed, keep idempotency keys (`idem:claim:...`) un-tagged so they spread across shards, and isolate worker pools/consumers so Hero SKU burst events do not starve tail SKUs. |

---

## 4. Capacity Estimates (Back-of-the-Envelope)

Assumptions for a peak flash sale burst:
- **Peak burst traffic:** `100,000` QPS at the edge/API Gateway for a `2–5` minute peak window.
- **Admitted `/claims` rate:** `25,000–50,000` QPS hitting `flash-service` (with Waiting Room smoothing/pacing entry).
- **Inventory per hot SKU:** `1,000–10,000` units (`~10–50` active holds/sec while stock lasts, followed by rapid `SOLD_OUT` state).
- **Hold duration:** `600` seconds (`10` minutes).

### Rough Resource Sizing
1. **Redis Memory (per hot SKU with up to `50,000` historical holds/buyers):**
    - `stock` (String): `~64 B`
    - `buyers` (Set, `50,000` IDs × `~24 B`): `~1.2 MB`
    - `holds` (Hash, `50,000` entries × `~80 B`): `~4.0 MB`
    - `expiry` (ZSET, `50,000` members × `~48 B`): `~2.4 MB`
    - **Total per hot SKU slot:** `~8–15 MB` including Redis overhead; even `1,000` SKUs is only a few GBs, **provided post-sale memory hygiene cleans up completed sales**.
    - **Idempotency keys (`idem:claim:...`):** Suppose `30,000` claims/min × `15 min` TTL = `450,000` keys × `~350 B` ≈ `~160 MB` across the cluster.
2. **Kafka Throughput:**
    - Peak `ClaimReserved` / `ClaimRejected` events: up to `25,000–50,000` msgs/sec during initial burst (can sample/aggregate rejections if needed, while keeping every `ClaimReserved` event durable).
    - Order, payment, and expiry events: orders of magnitude lower (`hundreds` to `low thousands` msgs/sec), bounded by stock/claims.
3. **RDBMS (Postgres) Write Load:**
    - Asynchronous `ClaimReserved` consumer batches/upserts `reservations` (`~1,000–5,000` writes/sec max during active reservations, and `0` once sold out until expirations/checkouts occur).
    - Checkout (`orders` + `outbox_events`) and payment (`payments` + `outbox_events`) run as small, indexed ACID transactions.

---

## 5. End-to-End Flow & Component Diagram

### Edge Responsibilities (API Gateway + Waiting Room)
To keep `flash-service` focused on atomic reservation state and `< 200ms` latency, **API Gateway** (paired with **Waiting Room**) handles cross-cutting edge concerns:
- **Bot identification & WAF/device checks:** Blocks automated scrapers, abnormal request cadence, and suspicious fingerprints before hitting backend services.
- **Rate limiting:** Enforces per-IP, per-user, and per-route token-bucket/sliding-window limits at the gateway.
- **Authentication & admission claim token validation:** Verifies JWT/session identity and validates `x-claim-token` (signature, expiry, `saleId` binding, single-use/admission status), returning `401`/`403` at the edge if invalid or mismatched.

### Component Architecture Diagram

```mermaid
flowchart LR
    Client["Client App\n(Web / Mobile)"]
    WR["Waiting Room\n(Queue & Admission Pacer)"]
    APIGW["API Gateway\n(Auth, Bot ID, Rate Limit,\nx-claim-token Validation)"]
    FS["Flash Service\n(Idempotency Cache,\nFast Sold-Out Flag,\nLua Orchestrator)"]
    Redis[("Redis Cluster\nCo-located {saleId:skuId}\n+ Idempotency Keys")]
    Kafka[("Kafka Cluster\nClaims, Expiry, Orders,\nPayments, Notifications")]
    LedgerC["Reservation Ledger\nConsumer"]
    ExpW["Expiry Worker\n(ZRANGEBYSCORE Sweep)"]
    OrderS["Order Service\n(Checkout & State Machine)"]
    PayS["Payment Service\n(Payfast Webhook Handler)"]
    Outbox["Outbox Relay / CDC\n(Debezium / Poller)"]
    PG[("RDBMS - Postgres\ninventory, reservations,\norders, payments, outbox_events")]
    Notif["Notification / Analytics\nConsumers"]

    Client -->|"1. Enter / Poll Admission"| WR
    WR -.->|"Issue x-claim-token"| Client
    Client -->|"2. POST /claims\n(Auth + x-claim-token + Idempotency-Key)"| APIGW
    APIGW -->|"401/403/429 Blocked"| Client
    APIGW -->|"3. Forward Validated Claim"| FS

    FS <-->|"4. Idempotency GET/SET NX\n& Atomic Lua (reserve.lua)"| Redis
    FS -->|"5. Publish ClaimReserved /\nClaimRejected"| Kafka

    Kafka -->|"6. Consume ClaimReserved"| LedgerC
    LedgerC -->|"Upsert reservations"| PG

    ExpW <-->|"7. Sweep Due Holds &\nRun release_hold.lua"| Redis
    ExpW -->|"Publish ReservationExpired"| Kafka

    Client -->|"8. POST /reservations/{id}/checkout"| APIGW
    APIGW --> OrderS
    OrderS <-->|"Verify RESERVED & expEpoch"| Redis
    OrderS -->|"ACID Tx: INSERT orders\n+ INSERT outbox_events"| PG

    PayS -.->|"Payfast Webhook (PAY-3390)"| APIGW
    APIGW --> PayS
    PayS -->|"ACID Tx: INSERT payments\n+ outbox_events"| PG
    PayS -->|"Publish PaymentSucceeded"| Kafka

    Kafka -->|"9. Consume PaymentSucceeded\n& ReservationExpired"| OrderS
    OrderS <-->|"confirm_hold.lua /\nrelease_hold.lua"| Redis
    OrderS -->|"ACID Tx: Update orders/reservations\n+ INSERT outbox_events"| PG

    PG -->|"10. Tail / Poll outbox_events"| Outbox
    Outbox -->|"Publish to Kafka Topics"| Kafka
    Kafka -->|"11. Consume Events"| Notif
```

### End-to-End Stage Walkthrough
1. **Stage 1 — Admission & Gateway Filtering:** User enters Waiting Room, gets `x-claim-token`, and calls `/claims`. API Gateway runs bot checks, rate limits, auth, and `x-claim-token` checks before forwarding to `flash-service`.
2. **Stage 2 — Atomic Claim & 10-Min Hold:** `flash-service` checks local sold-out boolean (`< 1ms` if sold out), checks Redis idempotency key (`idem:claim:...`), executes `reserve.lua` on `{saleId:skuId}`, caches the response, and emits `ClaimReserved` (or `ClaimRejected`) to Kafka.
3. **Stage 3 — Checkout & `PENDING_PAYMENT` Order:** User calls `/reservations/{reservationId}/checkout`. `order-service` checks that the hold is `RESERVED` and `nowEpoch < expEpoch`, then inserts `ORD-5012` (`PENDING_PAYMENT`) and an `OrderCreated` outbox row in one Postgres transaction.
4. **Stage 4A — Payment Succeeded Before Expiry:** Payfast sends webhook (`PAY-3390`). `payment-service` records payment idempotently and emits `PaymentSucceeded`. `order-service` runs `confirm_hold.lua` (marks hold `CONFIRMED`, removes from `expiry` ZSET, **does not** increment `stock`), updates `orders` & `reservations` to `CONFIRMED`, and emits `OrderConfirmed` via outbox.
5. **Stage 4B — 10-Minute Expiry:** Expiry Worker sweeps due items from `expiry` ZSET (`score <= nowEpoch`), runs `release_hold.lua` (marks `EXPIRED`, removes from `expiry` ZSET, increments `stock`), and emits `ReservationExpired`. `order-service` marks any unpaid `PENDING_PAYMENT` order `EXPIRED` and emits `OrderExpired` via outbox.

---

## 6. API Contracts

### 6.1 Claim a Reservation
- **Endpoint:** `POST /v1/sales/{saleId}/claims`
- **Headers:**
    - `Authorization: Bearer <jwt>`
    - `x-claim-token: <signed-admission-token>`
    - `Idempotency-Key: <client-uuid>`
- **Request Body:**
  ```json
  {
    "skuId": "nove-x",
    "qty": 1
  }
  ```
- **Responses:**
    - `201 Created` (or replayed `201` on idempotent retry):
      ```json
      {
        "reservationId": "RSV-NOVEX-7781",
        "saleId": "sale_101",
        "skuId": "nove-x",
        "qty": 1,
        "status": "RESERVED",
        "expiresAt": "2026-11-26T12:10:00Z"
      }
      ```
    - `401 Unauthorized` / `403 Forbidden`: Invalid/expired/mismatched auth or `x-claim-token` (typically rejected at API Gateway).
    - `409 Conflict`: `{"code": "SOLD_OUT", "message": "SKU is sold out"}` or `{"code": "ALREADY_CLAIMED", "message": "Claim limit reached for this SKU"}`.
    - `422 Unprocessable Entity`: `Idempotency-Key` reused with different payload parameters.
    - `429 Too Many Requests`: Rate limit or waiting room pacing limit exceeded.

### 6.2 Checkout Reservation -> Create Pending Order
- **Endpoint:** `POST /v1/reservations/{reservationId}/checkout`
- **Headers:**
    - `Authorization: Bearer <jwt>`
    - `Idempotency-Key: <client-uuid>`
- **Responses:**
    - `201 Created` (or `200 OK` if order already created for `reservationId`):
      ```json
      {
        "orderId": "ORD-5012",
        "reservationId": "RSV-NOVEX-7781",
        "status": "PENDING_PAYMENT",
        "amount": 1299.00,
        "currency": "USD",
        "expiresAt": "2026-11-26T12:10:00Z",
        "paymentUrl": "[https://pay.example.com/session/sess_9812](https://pay.example.com/session/sess_9812)"
      }
      ```
    - `403 Forbidden`: `reservationId` belongs to another user.
    - `404 Not Found` / `410 Gone`: Reservation does not exist or is no longer `RESERVED` / already past `expiresAt`.

### 6.3 Payment Gateway Webhook
- **Endpoint:** `POST /v1/webhooks/payments/payfast`
- **Headers:** `X-Payfast-Signature: <hmac-signature>`
- **Request Body:**
  ```json
  {
    "eventId": "evt_88412",
    "gatewayPaymentId": "PAY-3390",
    "orderId": "ORD-5012",
    "reservationId": "RSV-NOVEX-7781",
    "status": "SUCCEEDED",
    "paidAt": "2026-11-26T12:04:15Z"
  }
  ```
- **Responses:** `200 OK` / `202 Accepted` once signature is verified and event is durably accepted (idempotent on `gatewayPaymentId` / `eventId`).

---

## 7. Redis Data Layout, Fast Short-Circuiting & Lua Scripts

### 7.1 Co-Located Keys per `{saleId:skuId}`
Wrapping `{saleId:skuId}` in curly braces ensures all four keys hash to the **same Redis Cluster hash slot**, avoiding `CROSSSLOT` errors in Lua scripts:

| Redis Key | Type | Purpose & Format |
| :--- | :--- | :--- |
| `fs:{saleId:skuId}:stock` | `String` | Integer available units (e.g., `"1000"` -> `"0"`). |
| `fs:{saleId:skuId}:buyers` | `Set` | User IDs (`userId`) that already claimed this SKU. |
| `fs:{saleId:skuId}:holds` | `Hash` | Field `reservationId` -> `"STATUS\|userId\|qty\|expEpoch"` (e.g., `"RESERVED\|usr_42\|1\|1795608600"`). |
| `fs:{saleId:skuId}:expiry` | `Sorted Set` | Score `expEpoch` (Unix epoch seconds), member `reservationId`. Enables `ZRANGEBYSCORE` sweeps for due expirations. |

*(Why both `holds` and `expiry`? `holds` gives `O(1)` lookup/update by `reservationId`, while `expiry` indexes by `expEpoch` so the Expiry Worker finds due expirations without scanning the entire `holds` hash.)*

### 7.2 Fast Sold-Out Short-Circuiting & Idempotency Cache
- **Fast Sold-Out Short-Circuiting:** Each `flash-service` pod keeps an in-memory map (`soldOutUntilEpoch[saleId:skuId]`). When `reserve.lua` returns `SOLD_OUT`, the pod sets a short TTL (`200ms–500ms`) so subsequent requests for that SKU fail in `< 1ms` without calling Redis. The short TTL (and optional cache invalidation when `release_hold.lua` returns stock) allows pods to recover automatically if holds expire and return inventory.
- **Idempotency Cache (`idem:claim:{saleId}:{userId}:{idempotencyKey}`):** Stored in Redis (un-tagged so keys spread across shards) with a `15–30 min` TTL. Stores `IN_PROGRESS` during execution (`SET ... NX EX 900`) and `COMPLETED` (`httpStatus`, `requestHash`, response `body`) once done so retries replay exact responses without re-running `reserve.lua`.

### 7.3 Atomic Lua Scripts

#### `reserve.lua`
- **KEYS:** `[1] stock`, `[2] buyers`, `[3] holds`, `[4] expiry`
- **ARGV:** `userId`, `qty`, `reservationId`, `nowEpoch`, `expEpoch`
- **Logic:**
    1. If `SISMEMBER KEYS[2] userId == 1` -> return `{"ALREADY_CLAIMED", "0"}`.
    2. Read `stock = tonumber(GET KEYS[1] or "0")`. If `stock < tonumber(qty)` -> return `{"SOLD_OUT", tostring(stock)}`.
    3. `DECRBY KEYS[1] qty`
    4. `SADD KEYS[2] userId`
    5. `HSET KEYS[3] reservationId ("RESERVED|" .. userId .. "|" .. qty .. "|" .. expEpoch)`
    6. `ZADD KEYS[4] expEpoch reservationId`
    7. Return `{"RESERVED", tostring(stock - tonumber(qty))}`.

#### `confirm_hold.lua`
- **KEYS:** `[1] stock`, `[2] buyers`, `[3] holds`, `[4] expiry`
- **ARGV:** `reservationId`, `nowEpoch`
- **Logic:**
    1. `val = HGET KEYS[3] reservationId`. If not `val` -> return `{"NOT_FOUND"}`.
    2. Parse `status, userId, qty, expEpoch`.
    3. If `status == "CONFIRMED"` -> return `{"ALREADY_CONFIRMED"}` (idempotent; **never** increment `stock`).
    4. If `status ~= "RESERVED"` -> return `{"NOT_RESERVED", status}` (already `EXPIRED` or `CANCELLED`).
    5. If `tonumber(expEpoch) <= tonumber(nowEpoch)` -> return `{"EXPIRED_DEADLINE"}`.
    6. `HSET KEYS[3] reservationId ("CONFIRMED|" .. userId .. "|" .. qty .. "|" .. expEpoch)`
    7. `ZREM KEYS[4] reservationId`
    8. Return `{"CONFIRMED"}` (**stock is intentionally untouched**).

#### `release_hold.lua`
- **KEYS:** `[1] stock`, `[2] buyers`, `[3] holds`, `[4] expiry`
- **ARGV:** `reservationId`, `nowEpoch`, `forceRelease` (`"0"` for expiry sweep, `"1"` for explicit cancel)
- **Logic:**
    1. `val = HGET KEYS[3] reservationId`. If not `val` -> return `{"NOT_FOUND"}`.
    2. Parse `status, userId, qty, expEpoch`.
    3. If `status == "EXPIRED"` or `status == "CANCELLED"` -> return `{"ALREADY_RELEASED", status}` (idempotent).
    4. If `status ~= "RESERVED"` -> return `{"NOT_RESERVED", status}` (never release a `CONFIRMED` hold).
    5. If `forceRelease == "0"` and `tonumber(expEpoch) > tonumber(nowEpoch)` -> return `{"NOT_DUE_YET"}`.
    6. `HSET KEYS[3] reservationId ("EXPIRED|" .. userId .. "|" .. qty .. "|" .. expEpoch)` (or `"CANCELLED|..."`).
    7. `ZREM KEYS[4] reservationId`
    8. `INCRBY KEYS[1] tonumber(qty)`
    9. Return `{"RELEASED", qty}`.

---

## 8. Kafka Topics, Ordering & Idempotency

| Topic | Producer | Partition Key | Ordering Guarantee | Primary Consumers |
| :--- | :--- | :--- | :--- | :--- |
| `flash-sale.claims` | `flash-service` | `{saleId:skuId}` | Ordered per SKU slot; payload includes `reservationId`, `userId`, `status`. | Reservation Ledger Consumer (`reservations` table), Analytics |
| `flash-sale.reservations.expired` | Expiry Worker | `reservationId` | Serialized per reservation. | `order-service` (expires unpaid `PENDING_PAYMENT` order), Analytics |
| `flash-sale.orders` | `order-service` (Outbox) | `orderId` | Ordered per order (`OrderCreated` -> `OrderConfirmed`/`OrderExpired`). | Notification Service, Order Read/Projection Service, Analytics |
| `flash-sale.payments` | `payment-service` (Outbox) | `orderId` | Ordered per order stream for `order-service`. | `order-service` (triggers `confirm_hold.lua` & order confirmation), Ledger |
| `flash-sale.notifications` | `order-service` (Outbox) | `userId` | Supports per-user ordering/throttling of alerts. | Push / SMS / Email Workers |

- **Delivery & Idempotency:** Producers use `acks=all` + idempotent producer settings; consumers commit offsets *after* DB/downstream processing and enforce idempotency via unique keys (`reservation_id`, `order_id`, `gateway_payment_id` / `event_id`) and state transition guards.
- **Retries & DLQ:** Retry transient failures with exponential backoff + jitter; send malformed or persistently failing records to `<topic>.dlq` with correlation IDs and alerts.

---

## 9. Database Model & Transactional Outbox Pattern

### 9.1 Core Relational Tables (Postgres)
1. **`flash_sale_inventory`**:
    - PK: `(sale_id, sku_id)`
    - Columns: `sale_id`, `sku_id`, `total_stock`, `updated_at`
2. **`reservations`**:
    - PK: `reservation_id`, Unique: `(sale_id, sku_id, buyer_id)` (when 1 claim per SKU is enforced)
    - Columns: `reservation_id`, `sale_id`, `sku_id`, `buyer_id`, `qty`, `status` (`RESERVED`, `CONFIRMED`, `EXPIRED`, `CANCELLED`), `expires_at`, `created_at`, `updated_at`
    - Populated asynchronously by the Reservation Ledger Consumer consuming `flash-sale.claims`, and updated on confirmation/expiry.
3. **`orders`**:
    - PK: `order_id`, Unique: `reservation_id`
    - Columns: `order_id`, `reservation_id`, `buyer_id`, `sale_id`, `sku_id`, `amount`, `currency`, `status` (`PENDING_PAYMENT`, `CONFIRMED`, `EXPIRED`, `CANCELLED`), `created_at`, `updated_at`
4. **`payments`**:
    - PK: `payment_id`, Unique: `gateway_payment_id`
    - Columns: `payment_id`, `order_id`, `reservation_id`, `gateway_payment_id`, `event_id`, `amount`, `status` (`SUCCEEDED`, `FAILED`, `REFUND_PENDING`, `REFUNDED`), `paid_at`, `created_at`
5. **`outbox_events`**:
    - PK: `event_id`
    - Columns: `event_id`, `aggregate_type` (`ORDER`, `PAYMENT`), `aggregate_id`, `event_type` (`OrderCreated`, `OrderConfirmed`, `OrderExpired`, `PaymentSucceeded`), `topic`, `partition_key`, `payload` (JSONB), `published_at`, `created_at`

### 9.2 Transactional Outbox Write Flow
When mutating RDBMS state (such as creating `ORD-5012` in `orders` or recording `PAY-3390` in `payments`), the service executes **one ACID database transaction**:
1. Insert/update the domain row (`orders` or `payments`).
2. Insert the corresponding event row into `outbox_events` (`published_at = NULL`).
3. Commit the transaction.

An **Outbox Relay / CDC connector** (e.g., Debezium reading WAL or a polling worker with `FOR UPDATE SKIP LOCKED`) publishes unpublished rows to Kafka and marks `published_at` (or archives/purges old published rows during DB hygiene). This eliminates dual-write inconsistency between Postgres commits and Kafka event publication.

---

## 10. Fault Tolerance, Race Conditions & Resiliency

### Race Conditions
- **Payment webhook arrives right around `12:10:00` expiry:** Whichever Lua script (`confirm_hold.lua` vs. `release_hold.lua`) runs first on `{saleId:skuId}` transitions `status` out of `RESERVED`. The second sees a non-`RESERVED` state and is a no-op on `stock`. If the hold already expired, `order-service` does not confirm the order and triggers a refund flow for the late payment.
- **Duplicate webhooks or expiry sweeps:** Enforced via `UNIQUE(gateway_payment_id)` in `payments`, `UNIQUE(reservation_id)` in `orders`, and idempotent status checks in `confirm_hold.lua` and `release_hold.lua`.
- **Concurrent checkout retries:** Protected by `UNIQUE(reservation_id)` on `orders` inside the checkout ACID transaction.
- **Stale `expiry` ZSET entries:** `release_hold.lua` re-checks `status == "RESERVED"` and `expEpoch <= nowEpoch` from `holds` before releasing stock.

### Node / Dependency Failures & Memory Hygiene
- **Redis shard primary crash / failover:** Replica promotion restores slot availability; `flash-service` fails fast (`503`) on transient election blips to preserve `p99 < 200ms`. Because Redis replication is asynchronous, any last-millisecond un-replicated writes are reconciled against durable Postgres state (`flash_sale_inventory`, `reservations`, `orders`, `payments`), deriving stock conservatively without exceeding `total_stock`.
- **Kafka or Outbox Relay delay:** Hot-path `/claims` remains unaffected (`p99 < 200ms`); events buffer in Kafka or `outbox_events` and catch up once recovered.
- **Post-sale memory hygiene:** Once a sale concludes and holds reach terminal states, delete/archive `fs:{saleId:skuId}:*` keys and purge published `outbox_events` past retention so memory and storage stay bounded.

---

## 11. Additional Production Essentials
- **Clock Discipline & Time Source:** Standardize nodes on NTP/chrony (`UTC` epochs) and pass `nowEpoch` explicitly into Lua scripts from application time (or server-side consistent epoch) so expiry deadlines (`12:10:00`) are unambiguous.
- **Data Reconciliation Invariant:** Continuously/periodically verify `confirmed_units + active_reserved_units + available_stock <= total_stock` per SKU, alerting on any discrepancy or late-payment refund backlog.
- **Key Observability Metrics:** Track edge rate-limit/bot drops, Waiting Room admission lag, `flash-service` `/claims` `p99` latency, local sold-out short-circuit hit ratio, Redis replication lag/failovers, `outbox_events` unpublished lag, and `*.dlq` depth.