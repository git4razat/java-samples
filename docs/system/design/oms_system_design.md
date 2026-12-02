# Order Management System (OMS) — System Design

## 1. Problem Statement

Modern commerce platforms process high volumes of concurrent order creations, multi-leg fulfillment updates, payment authorizations and captures, and customer order-tracking lookups. Tightly coupling synchronous order creation to slow warehouse dispatches, direct payment gateway calls, or cross-service database joins causes tail-latency spikes, duplicate orders on client retries, overselling, and brittle read performance during traffic surges.

This system designs a high-concurrency, decoupled **Order Management System (OMS)** focused on core order orchestration, fulfillment coordination, read projections, notifications, return-service event integration, and observability—while deferring full omnichannel extensions (such as BOPIS, Ship-from-Store, BORIS, and split-tender payments) to future phases:

* **Sub-250 ms `p99` write latency** on order creation (`POST /v1/orders`).
* **Sub-50 ms `p99` read latency** on order history, order details, and per-shipment tracking (`Order Query Service`).
* **Strict idempotency**, **clear service ownership boundaries**, **transactional outbox event relay**, **async fulfillment/notifications**, and **explicit handling of four payment flows** (`PREPAID_CARD`, `PREPAID_UPI`, `ASYNC_ONLINE`, `COD`).

## 2. Requirements

### 2.1 Functional Requirements

* **Idempotent Order Creation & Cancellation:** Support `Idempotency-Key` on write endpoints so client or API gateway retries never create duplicate orders or double-release/double-reserve inventory.
* **Downstream Orchestration on Order Creation:**
  * Validate or create payment intent state with the **Payment Service** without re-running external gateway authorizations on the critical write path.
  * Plan fulfillment legs, fulfillment nodes (`warehouse_id`), carriers, and delivery promises (`promised_delivery_at`) via the **Routing & Promise Service**.
  * Reserve stock via the **Inventory Service** using **soft holds** (`SOFT_HOLD` with TTL) for `PENDING_PAYMENT` orders and **firm locks** (`FIRM_LOCK`) for prepaid/COD orders.
* **Four Payment Lifecycle Modes:**
  1. `PREPAID_CARD` (Auth-Capture): Pre-authorized before or at order creation (`AUTHORIZED`); captured when shipment(s) ship or fulfill (supporting split/partial capture across multiple shipments).
  2. `PREPAID_UPI` (Captured): Already `CAPTURED` prior to order creation; verified on creation and eligible for refunds on cancellation.
  3. `ASYNC_ONLINE`: Created in `PENDING_PAYMENT` with a soft inventory hold and **deferred warehouse dispatch** (`ShipmentDispatched` is not emitted until payment confirms via Kafka). Expires automatically if unpaid past TTL.
  4. `COD`: Created in `ALLOCATED` (`COD_PENDING`) with firm inventory reservation; settled upon delivery/collection.
* **Multi-Shipment Order & Per-Shipment Tracking:** Support orders split across multiple shipments (`shp_<order_id>_1`, `shp_<order_id>_2`), each with independent status, carrier, tracking number/AWB, promised ETA, and tracking timeline.
* **Order Query & History APIs (Dedicated Read Service):** Serve customer order history lists (`GET /v1/orders`), single order details (`GET /v1/orders/{order_id}`), and per-shipment tracking (`GET /v1/orders/{order_id}/tracking`).
* **Customer Alerts & Notifications (Dedicated Notification Service):** Asynchronously send order, payment, shipment, delivery, and cancellation alerts across channels (`EMAIL`, `SMS`, `PUSH`, `WHATSAPP`) with deduplication and rate/cooldown controls.
* **Return Service Integration Boundary:** Keep return workflows, physical inspection, restock, and refund orchestration in a separate **Return Service**, while allowing **Order Service**, **Order Query Service**, and **Notification Service** to react to return events as needed.

### 2.2 Non-Functional Requirements

* **Latency SLAs:**
  * Order write path (`POST /v1/orders`, `POST /v1/orders/{order_id}/cancel`): **`p99 < 250 ms`**.
  * Order Query Service read path (`GET /v1/orders`, `GET /v1/orders/{order_id}`, `GET /v1/orders/{order_id}/tracking`): **`p99 < 50 ms`**.
* **High Availability & Fault Isolation:** Isolate write shards, read projections, and notification delivery so downstream slowdowns (e.g., carrier webhooks or SMS/email provider throttling) or read spikes do not degrade order writes.
* **At-Least-Once Eventing & Idempotent Consumers:** Guarantee reliable event publication from PostgreSQL via the **Transactional Outbox** pattern and enforce consumer deduplication + monotonic ordering (`order_version` / `occurred_at`).
* **Security & PII Hygiene:** Authenticate/authorize callers, enforce customer ownership on order reads, and mask sensitive payment tokens, card/UPI details, and full street addresses in logs/traces.

## 3. Capacity Estimates

Assumptions for a high-concurrency commerce platform at peak sale traffic:

* **Peak Order Write Throughput:** `20,000` orders/sec (`~150M–300M` orders/day with diurnal/flash-sale peaks; sizing shards for `20,000` sustained peak write TPS with headroom).
* **Read-to-Write Ratio:** `5x–7.5x` API read traffic relative to order writes, yielding **`100,000–150,000` read QPS** at peak across order history lists, order lookups, and per-shipment tracking refreshes.
* **Average Order Footprint:** `~2.5` line items per order, `~1.5` shipments per order, and `~6` tracking milestone events per shipment over its lifecycle.
* **Data Growth (Order Service PostgreSQL):**
  * Using `~1.5 KB` average combined row footprint across `orders`, `order_line_items`, `shipments`, `shipment_items`, and `outbox_events` (before pruning/archiving):
  * `20,000` orders/sec $\times$ `1.5 KB` $\approx$ `30 MB/sec` raw write data (`~2.59 TB/day` at full `20k/s` sustained all day, or `~450–750 GB/day` under realistic peak/off-peak curves).
  * Across `16–32` PostgreSQL shards (partitioned by `order_id` hash/range), each shard handles `~625–1,250` peak order writes/sec and stores a bounded active window while archiving older completed orders to cold object storage.
* **Data Growth (Order Query Service MongoDB):**
  * `customer_order_summaries` (`~0.6 KB`/doc) and `order_tracking_views` (`~2.5 KB`/doc with shipment arrays & tracking events) receive async Kafka upserts at `~20,000–50,000` event mutations/sec during bursts while serving `100,000–150,000` read QPS.
* **Idempotency & Cache Memory (Redis):**
  * At `20,000` orders/sec during multi-hour sale windows (`~100M–300M` active keys/day with a `24-hour` TTL) and `~400 bytes` per idempotency record (`IN_PROGRESS` / `COMPLETED` JSON), `100M` keys $\approx$ `~40 GB` RAM (excluding overhead), requiring a clustered Redis setup with strict TTLs and bounded memory.

## 4. Overall High-Level Flow

### 4.1 Order Creation Flow (`POST /v1/orders`)

1. **Idempotency Check:** Client/checkout sends `Idempotency-Key`. **Order Service** checks the Redis idempotency store (`idem:order:{key}`). If `COMPLETED` with matching request hash, it immediately returns the cached response. If `IN_PROGRESS`, it returns `409 Conflict` / retry signal. Otherwise it acquires an `IN_PROGRESS` lock (`SET NX`).
2. **Payment Intent Validation:** Order Service calls **Payment Service** (`POST /v1/payments/intents/validate-or-create`) to verify `AUTHORIZED` (`PREPAID_CARD`), `CAPTURED` (`PREPAID_UPI`), `PENDING` (`ASYNC_ONLINE`), or `COD_PENDING` (`COD`). If invalid, Order Service releases any hold and fails the request.
3. **Fulfillment Routing & Promise:** Order Service calls **Routing & Promise Service** (`POST /v1/routing/plan`) with shipping address/pincode and line items to obtain fulfillment legs (`warehouse_id`, `carrier_code`, `promised_delivery_at`).
4. **Inventory Reservation:** Order Service calls **Inventory Service** (`POST /v1/inventory/reservations`) using `SOFT_HOLD` (with TTL) for `PENDING_PAYMENT` orders or `FIRM_LOCK` for `ALLOCATED` orders.
5. **Atomic Shard Commit + Outbox Write:** In a single local transaction on the target PostgreSQL shard (selected by `order_id`), Order Service inserts `orders`, `order_line_items`, `shipments`, `shipment_items`, and `outbox_events` (`OrderCreated` and, if not `PENDING_PAYMENT`, `ShipmentDispatched`).
6. **Idempotency Completion & Response:** Order Service marks the Redis idempotency key `COMPLETED` with the response payload and returns `201 Created` (`< 250 ms` `p99`).

### 4.2 Deferred Dispatch & Payment Confirmation (`ASYNC_ONLINE` / `PENDING_PAYMENT`)

* When `payment_status == PENDING`, Order Service persists `order_status = PENDING_PAYMENT`, places a `SOFT_HOLD` in Inventory Service, emits `OrderCreated`, and **does not** emit `ShipmentDispatched`.
* When **Payment Service** publishes `PaymentCaptured` to `payment.intent.events.v1`, **Order Service** consumes it, verifies the order is still `PENDING_PAYMENT` and the hold is valid, promotes the reservation (`ConfirmReservation` on `oms.inventory.commands.v1`), transitions `order_status` to `ALLOCATED`, and commits `OrderConfirmed` + `ShipmentDispatched` in `outbox_events`.
* If payment times out or fails before confirmation, Order Service cancels the order (`CANCELLED`), emits `ReleaseReservation` (`oms.inventory.commands.v1`) and `OrderCancelled` (`oms.order.events.v1`), and notifies the customer.

### 4.3 Async Read Projections, Warehouse Fulfillment & Notifications

* **Outbox Relay (CDC / Polling):** Relays `outbox_events` to Kafka partitioned by `order_id`.
* **Warehouse / Carrier Loop:** Consumes `oms.shipment.dispatch.v1` to pick/pack/ship and publishes `PACKED`, `SHIPPED` (with `tracking_number` and `carrier_code`), `DELIVERED`, or `RTO_*` updates to `wms.shipment.updates.v1`. **Order Service** updates `shipments` and `orders` and emits `oms.shipment.events.v1`.
* **Order Query Service:** Consumes `oms.order.events.v1` and `oms.shipment.events.v1` to update MongoDB (`order_tracking_views` and `customer_order_summaries`), serving `GET /v1/orders`, `GET /v1/orders/{order_id}`, and `GET /v1/orders/{order_id}/tracking` at `< 50 ms` `p99`.
* **Notification Service:** Consumes `oms.order.events.v1`, `oms.shipment.events.v1`, and `payment.intent.events.v1` to deduplicate by `event_id`, enforce per-customer/channel cooldowns, and send alerts via SMS, email, push, or WhatsApp.

### 4.4 Scope of Returns in OMS

* **Service Ownership Boundary:** Post-delivery returns, physical item inspection, inventory restocking, and refund orchestration live in a separate **Return Service** rather than inside the core **Order Service** write path.
* **How OMS Leverages the Event Backbone Later:**
  * **Return Service** consumes OMS order and shipment events (`oms.order.events.v1`, `oms.shipment.events.v1`) to understand delivered items and eligibility, and coordinates directly with **Inventory Service** and **Payment Service** after inspection.
  * **Order Service** taps relevant return lifecycle events (e.g., `return.events.v1` keyed by `order_id`) only to update order-level status (`PARTIALLY_RETURNED`, `RETURNED`) and returned item quantities in its PostgreSQL shard.
  * **Order Query Service** and **Notification Service** consume return events as well so order read views reflect return/refund progress and customers receive status alerts.

### 4.5 End-to-End Sequence Diagrams (Mermaid)

#### A. Synchronous Order Creation (`POST /v1/orders` — `p99 < 250 ms`)

```mermaid
sequenceDiagram
    autonumber
    actor Client as Client / Checkout
    participant GW as API Gateway
    participant OS as Order Service
    participant Redis as Redis (Idempotency)
    participant Pay as Payment Service
    participant Route as Routing & Promise
    participant Inv as Inventory Service
    participant PG as Sharded PostgreSQL (order_id)

    Client->>GW: POST /v1/orders (Idempotency-Key)
    GW->>OS: Forward Order Request
    OS->>Redis: SET NX idem:order:{key} = IN_PROGRESS (TTL 30s)
    alt Key already COMPLETED
        Redis-->>OS: Cached 201 Response
        OS-->>Client: 201 Created (Cached)
    else Key is IN_PROGRESS
        Redis-->>OS: Conflict
        OS-->>Client: 409 Conflict (Retry)
    end

    OS->>Pay: POST /v1/payments/intents/validate-or-create
    Pay-->>OS: 200 OK (AUTHORIZED / CAPTURED / PENDING / COD_PENDING)

    OS->>Route: POST /v1/routing/plan (pincode, items)
    Route-->>OS: 200 OK (legs: warehouse_id, carrier, promised_delivery_at)

    OS->>Inv: POST /v1/inventory/reservations (FIRM_LOCK or SOFT_HOLD)
    Inv-->>OS: 200 OK (reservation_id, RESERVED)

    rect rgb(235, 245, 255)
        Note over OS,PG: Single Local ACID Transaction on Shard(order_id)
        OS->>PG: INSERT orders, order_line_items, shipments, shipment_items
        OS->>PG: INSERT outbox_events (OrderCreated + ShipmentDispatched if ALLOCATED)
        PG-->>OS: COMMIT
    end

    OS->>Redis: SET idem:order:{key} = COMPLETED + response (TTL 24h)
    OS-->>Client: 201 Created (order_id, order_status, shipments)
```

#### B. Asynchronous Fulfillment, Read Projections & Alerts

```mermaid
sequenceDiagram
    autonumber
    participant PG as Sharded PostgreSQL
    participant Relay as Outbox Relay (CDC/Poll)
    participant Kafka as Apache Kafka (Key: order_id)
    participant WMS as Warehouse / Carrier
    participant OS as Order Service
    participant OQS as Order Query Service
    participant Mongo as MongoDB (Read Store)
    participant Notif as Notification Service

    PG->>Relay: Read committed outbox_events
    Relay->>Kafka: Publish OrderCreated / ShipmentDispatched (Key: order_id)

    par Query Projection Update
        Kafka->>OQS: Consume oms.order.events.v1
        OQS->>Mongo: Upsert order_tracking_views & customer_order_summaries
    and Customer Alert
        Kafka->>Notif: Consume oms.order.events.v1
        Notif->>Notif: Dedup by event_id + check cooldowns
        Notif-->>Notif: Dispatch SMS / Email / Push / WhatsApp
    and Warehouse Dispatch (Only when ALLOCATED)
        Kafka->>WMS: Consume oms.shipment.dispatch.v1
        WMS-->>Kafka: Publish wms.shipment.updates.v1 (SHIPPED, tracking_number)
    end

    Kafka->>OS: Consume wms.shipment.updates.v1
    OS->>PG: TX: Update shipment + order_status + INSERT outbox (ShipmentShipped)
    Relay->>Kafka: Publish oms.shipment.events.v1 (ShipmentShipped)
    Kafka->>OQS: Append per-shipment tracking_events in MongoDB
    Kafka->>Notif: Send SHIPMENT_SHIPPED alert with tracking link
```

## 5. Component Diagram (Mermaid)

```mermaid
flowchart TB
    Client["Clients (Web / Mobile)"]
    GW["API Gateway / BFF"]

    subgraph WriteDomain["Write & Orchestration Domain (p99 < 250 ms)"]
        OS["Order Service<br/>(State Machine & Outbox Producer)"]
        Redis["Redis Cluster<br/>(Idempotency Keys 24h TTL & Cooldowns)"]
        PG[("Sharded PostgreSQL<br/>Shard Key: order_id<br/>orders | line_items | shipments | outbox")]
        Relay["Outbox Relay<br/>(CDC / Polling)"]
    end

    subgraph SyncDeps["Synchronous Downstream Services"]
        Route["Routing & Promise Service<br/>(/v1/routing/plan)"]
        Inv["Inventory Service<br/>(/v1/inventory/reservations)"]
        Pay["Payment Service<br/>(/v1/payments/intents/validate-or-create)"]
    end

    Kafka{{"Apache Kafka (Partition Key: order_id)<br/>oms.order.events.v1 | oms.shipment.events.v1<br/>oms.shipment.dispatch.v1 | oms.inventory.commands.v1<br/>payment.intent.events.v1 | wms.shipment.updates.v1"}}

    subgraph ReadAndAlerts["Decoupled Read & Alert Services"]
        OQS["Order Query Service<br/>(p99 < 50 ms Reads & Tracking)"]
        Mongo[("MongoDB Read Store<br/>customer_order_summaries (customer_id)<br/>order_tracking_views (order_id)")]
        Notif["Notification Service<br/>(SMS / Email / Push / WhatsApp<br/>Event Dedup & Retries)"]
    end

    WMS["Warehouse (WMS) &<br/>Carrier Adapter"]

    Client -->|"POST /v1/orders<br/>POST /v1/orders/{id}/cancel"| GW
    Client -->|"GET /v1/orders<br/>GET /v1/orders/{id}/tracking"| GW

    GW --> OS
    GW --> OQS

    OS <--> Redis
    OS --> Pay
    OS --> Route
    OS --> Inv
    OS -->|"Single Local ACID TX"| PG

    PG --> Relay
    Relay --> Kafka

    Kafka --> OQS
    OQS <--> Mongo

    Kafka --> Notif
    Notif <--> Redis

    Kafka <--> WMS
    Kafka --> OS
    Kafka --> Inv
    Kafka <--> Pay
```

## 6. API Design & Payloads

### 6.1 Client / Edge APIs

#### A. Create Order — `POST /v1/orders`

* **Headers:** `Idempotency-Key: <unique-key>`, `X-Request-Id: <trace-corr-id>`, `Authorization: Bearer <token>`
* **Request Body:**

```json
{
  "customer_id": "cust_10482",
  "channel": "WEB",
  "currency": "INR",
  "payment": {
    "payment_method": "PREPAID_CARD",
    "payment_intent_id": "pi_998877",
    "auth_reference": "auth_554433",
    "amount": 68999.00
  },
  "shipping_address": {
    "recipient_name": "Ananya Rao",
    "phone": "+919800000000",
    "line1": "12 MG Road",
    "city": "Bengaluru",
    "state": "Karnataka",
    "pincode": "560001",
    "country": "IN"
  },
  "delivery_speed": "STANDARD",
  "items": [
    {
      "line_item_id": "li_1",
      "sku_id": "sku_laptop_14",
      "quantity": 1,
      "unit_price": 67500.00
    },
    {
      "line_item_id": "li_2",
      "sku_id": "sku_sleeve_14",
      "quantity": 1,
      "unit_price": 1499.00
    }
  ]
}
```

* **Response Body (`201 Created`):**

```json
{
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_status": "ALLOCATED",
  "payment_method": "PREPAID_CARD",
  "payment_status": "AUTHORIZED",
  "total_amount": 68999.00,
  "currency": "INR",
  "shipments": [
    {
      "shipment_id": "shp_9001_1",
      "warehouse_id": "wh_blr_north",
      "carrier_code": "BLUEDART",
      "shipment_status": "CREATED",
      "promised_delivery_at": "2026-11-29T20:00:00Z"
    },
    {
      "shipment_id": "shp_9001_2",
      "warehouse_id": "wh_blr_south",
      "carrier_code": "DELHIVERY",
      "shipment_status": "CREATED",
      "promised_delivery_at": "2026-11-29T18:00:00Z"
    }
  ],
  "created_at": "2026-11-27T10:15:00Z"
}
```

#### B. Cancel Order — `POST /v1/orders/{order_id}/cancel`

* **Headers:** `Idempotency-Key: <unique-key>`, `X-Request-Id: <trace-corr-id>`
* **Request Body:**

```json
{
  "reason_code": "CUSTOMER_REQUESTED",
  "notes": "Ordered wrong accessory size"
}
```

* **Response Body (`200 OK`):**

```json
{
  "order_id": "ord_9001",
  "order_status": "CANCELLED",
  "payment_status": "REFUND_PENDING",
  "cancelled_at": "2026-11-27T10:20:00Z"
}
```

#### C. List Customer Orders — `GET /v1/orders?customer_id=cust_10482&limit=20&cursor=...` (Order Query Service)

* **Response Body (`200 OK`):**

```json
{
  "items": [
    {
      "order_id": "ord_9001",
      "order_status": "PARTIALLY_SHIPPED",
      "payment_status": "PARTIALLY_CAPTURED",
      "total_amount": 68999.00,
      "currency": "INR",
      "shipment_count": 2,
      "items_preview": [
        { "sku_id": "sku_laptop_14", "quantity": 1 }
      ],
      "created_at": "2026-11-27T10:15:00Z",
      "updated_at": "2026-11-27T14:30:00Z"
    }
  ],
  "next_cursor": "eyJjcmVhdGVkX2F0IjoiMjAyNi0xMS0yN1QxMDoxNTowMFoiLCJvcmRlcl9pZCI6Im9yZF85MDAxIn0="
}
```

#### D. Get Order Details — `GET /v1/orders/{order_id}` (Order Query Service)

* **Response Body (`200 OK`):**

```json
{
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_status": "PARTIALLY_SHIPPED",
  "payment_method": "PREPAID_CARD",
  "payment_status": "PARTIALLY_CAPTURED",
  "total_amount": 68999.00,
  "currency": "INR",
  "shipping_address": {
    "pincode": "560001",
    "city": "Bengaluru",
    "state": "Karnataka",
    "country": "IN"
  },
  "line_items": [
    {
      "line_item_id": "li_1",
      "sku_id": "sku_laptop_14",
      "quantity": 1,
      "unit_price": 67500.00,
      "item_status": "FULFILLED"
    },
    {
      "line_item_id": "li_2",
      "sku_id": "sku_sleeve_14",
      "quantity": 1,
      "unit_price": 1499.00,
      "item_status": "ALLOCATED"
    }
  ],
  "shipments": [
    {
      "shipment_id": "shp_9001_1",
      "warehouse_id": "wh_blr_north",
      "carrier_code": "BLUEDART",
      "tracking_number": "BD123456789",
      "shipment_status": "SHIPPED",
      "promised_delivery_at": "2026-11-29T20:00:00Z"
    }
  ],
  "updated_at": "2026-11-27T14:30:00Z"
}
```

#### E. Get Per-Shipment Tracking — `GET /v1/orders/{order_id}/tracking` (Order Query Service)

* **Response Body (`200 OK`):**

```json
{
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_status": "PARTIALLY_SHIPPED",
  "shipments": [
    {
      "shipment_id": "shp_9001_1",
      "warehouse_id": "wh_blr_north",
      "carrier_code": "BLUEDART",
      "tracking_number": "BD123456789",
      "shipment_status": "SHIPPED",
      "promised_delivery_at": "2026-11-29T20:00:00Z",
      "tracking_events": [
        {
          "status": "CREATED",
          "timestamp": "2026-11-27T10:15:01Z",
          "location": "wh_blr_north"
        },
        {
          "status": "SHIPPED",
          "timestamp": "2026-11-27T14:30:00Z",
          "location": "Bengaluru Hub"
        }
      ]
    },
    {
      "shipment_id": "shp_9001_2",
      "warehouse_id": "wh_blr_south",
      "carrier_code": "DELHIVERY",
      "tracking_number": null,
      "shipment_status": "CREATED",
      "promised_delivery_at": "2026-11-29T18:00:00Z",
      "tracking_events": [
        {
          "status": "CREATED",
          "timestamp": "2026-11-27T10:15:01Z",
          "location": "wh_blr_south"
        }
      ]
    }
  ]
}
```

### 6.2 Downstream Synchronous Contracts (Called by Order Service)

#### A. Routing & Promise Service — `POST /v1/routing/plan`

* **Request Body:**

```json
{
  "request_id": "req_882101",
  "customer_id": "cust_10482",
  "channel": "WEB",
  "shipping_address": {
    "pincode": "560001",
    "city": "Bengaluru",
    "state": "Karnataka",
    "country": "IN"
  },
  "delivery_speed": "STANDARD",
  "items": [
    {
      "line_item_id": "li_1",
      "sku_id": "sku_laptop_14",
      "quantity": 1
    },
    {
      "line_item_id": "li_2",
      "sku_id": "sku_sleeve_14",
      "quantity": 1
    }
  ]
}
```

* **Response Body (`200 OK`):**

```json
{
  "plan_id": "rplan_55019",
  "routing_status": "FULL_PLAN",
  "legs": [
    {
      "leg_id": "leg_1",
      "warehouse_id": "wh_blr_north",
      "fulfillment_type": "WAREHOUSE",
      "carrier_code": "BLUEDART",
      "service_level": "SURFACE_STANDARD",
      "promised_delivery_at": "2026-11-29T20:00:00Z",
      "items": [
        { "line_item_id": "li_1", "sku_id": "sku_laptop_14", "quantity": 1 }
      ]
    },
    {
      "leg_id": "leg_2",
      "warehouse_id": "wh_blr_south",
      "fulfillment_type": "WAREHOUSE",
      "carrier_code": "DELHIVERY",
      "service_level": "SURFACE_STANDARD",
      "promised_delivery_at": "2026-11-29T18:00:00Z",
      "items": [
        { "line_item_id": "li_2", "sku_id": "sku_sleeve_14", "quantity": 1 }
      ]
    }
  ],
  "unrouted_items": []
}
```

#### B. Inventory Service — `POST /v1/inventory/reservations`

* **Request Body:**

```json
{
  "reservation_request_id": "res_req_99001",
  "order_reference": "ord_9001",
  "customer_id": "cust_10482",
  "reservation_mode": "FIRM_LOCK",
  "ttl_seconds": 900,
  "allocations": [
    {
      "leg_id": "leg_1",
      "warehouse_id": "wh_blr_north",
      "line_item_id": "li_1",
      "sku_id": "sku_laptop_14",
      "quantity": 1
    },
    {
      "leg_id": "leg_2",
      "warehouse_id": "wh_blr_south",
      "line_item_id": "li_2",
      "sku_id": "sku_sleeve_14",
      "quantity": 1
    }
  ]
}
```

* **Response Body (`200 OK`):**

```json
{
  "reservation_id": "res_77412",
  "reservation_status": "RESERVED",
  "expires_at": "2026-11-27T10:30:00Z",
  "results": [
    {
      "leg_id": "leg_1",
      "line_item_id": "li_1",
      "sku_id": "sku_laptop_14",
      "warehouse_id": "wh_blr_north",
      "reserved_quantity": 1,
      "status": "RESERVED"
    },
    {
      "leg_id": "leg_2",
      "line_item_id": "li_2",
      "sku_id": "sku_sleeve_14",
      "warehouse_id": "wh_blr_south",
      "reserved_quantity": 1,
      "status": "RESERVED"
    }
  ]
}
```

#### C. Payment Service — `POST /v1/payments/intents/validate-or-create`

* **Request Body:**

```json
{
  "request_id": "pay_chk_33102",
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "payment_method": "PREPAID_CARD",
  "payment_intent_id": "pi_998877",
  "auth_reference": "auth_554433",
  "amount": 68999.00,
  "currency": "INR"
}
```

* **Response Body (`200 OK`):**

```json
{
  "payment_intent_id": "pi_998877",
  "payment_method": "PREPAID_CARD",
  "payment_status": "AUTHORIZED",
  "auth_reference": "auth_554433",
  "authorized_amount": 68999.00,
  "captured_amount": 0.00,
  "currency": "INR",
  "auth_expires_at": "2026-12-04T10:15:00Z",
  "valid": true
}
```

## 7. Choice of Database & State Stores per Component

| Component / Service | Selected Store(s) | Why This Fits |
| :--- | :--- | :--- |
| **Order Service (Writes & State Machine)** | **Sharded PostgreSQL** + **Redis** (for Idempotency Keys) | ACID transactions co-located by `order_id` allow updating `orders`, `order_line_items`, `shipments`, `shipment_items`, and `outbox_events` atomically in one local transaction. Redis provides sub-10ms `Idempotency-Key` locking (`SET NX`) and response caching with automatic `24h` TTL expiry. |
| **Order Query Service (Reads & Tracking)** | **MongoDB** (with **Redis** optional only if hot-key bursts or MongoDB `p99` require extra offload) | Order details and per-shipment tracking assemble order headers, line items, and shipment timelines into a single document lookup without joins, while `customer_order_summaries` supports fast cursor-paginated user order history. Keeping Redis optional avoids dual-store invalidation complexity and RAM pressure from cold history. |
| **Notification Service (Alerts & Dedup)** | **Alert Delivery Store** (NoSQL/SQL store for delivery logs & `event_id` dedup) + **Redis** (short-TTL rate/cooldown counters) | Isolates SMS/email/push/WhatsApp retry state, provider audit logs, and idempotency (`event_id`) from both order write shards and read-API `p99 < 50 ms` SLAs. |

## 8. Database Details, Schemas & Partitioning / Sharding

### 8.1 Order Service — Redis Idempotency Store

* **Key Pattern:** `idem:order:{idempotency_key}`
* **TTL:** `86400` seconds (`24 hours`); lock state (`IN_PROGRESS`) uses a short lock TTL (e.g., `30s`) with `SET NX` to prevent deadlocks on worker crash.
* **Stored Value:**

```json
{
  "status": "COMPLETED",
  "request_hash": "sha256_of_payload",
  "http_status": 201,
  "order_id": "ord_9001",
  "response_body": {
    "order_id": "ord_9001",
    "order_status": "ALLOCATED"
  },
  "created_at": "2026-11-27T10:15:00Z"
}
```

### 8.2 Order Service — Sharded PostgreSQL (Shard Key: `order_id`)

All tables below are sharded by `order_id` (consistent hash or deterministic bucket routing) so all rows for an order live on the same shard and commit in a single local transaction.

#### `orders`

| Column | Type | Constraints / Notes |
| :--- | :--- | :--- |
| `order_id` | `VARCHAR(64)` | `PRIMARY KEY` (Shard Key) |
| `idempotency_key` | `VARCHAR(128)` | `UNIQUE` / `INDEX` for audit & lookup |
| `customer_id` | `VARCHAR(64)` | `INDEX` |
| `order_status` | `VARCHAR(32)` | `PENDING_PAYMENT`, `ALLOCATED`, `PARTIALLY_ALLOCATED`, `PARTIALLY_SHIPPED`, `SHIPPED`, `PARTIALLY_DELIVERED`, `COMPLETED`, `PARTIALLY_RETURNED`, `RETURNED`, `CANCELLED` |
| `payment_method` | `VARCHAR(24)` | `PREPAID_CARD`, `PREPAID_UPI`, `ASYNC_ONLINE`, `COD` |
| `payment_status` | `VARCHAR(32)` | `PENDING`, `AUTHORIZED`, `PARTIALLY_CAPTURED`, `CAPTURED`, `COD_PENDING`, `COD_COLLECTED`, `REFUND_PENDING`, `REFUNDED`, `FAILED` |
| `payment_intent_id` | `VARCHAR(64)` | External payment intent reference |
| `auth_reference` | `VARCHAR(128)` | Nullable auth token |
| `currency` | `CHAR(3)` | ISO currency code (`INR`, etc.) |
| `total_amount` | `DECIMAL(14,2)` | Order total |
| `shipping_address_json` | `JSONB` | Address & pincode snapshot |
| `version` | `INT` | `NOT NULL DEFAULT 1` (Optimistic concurrency version) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL` |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL` |

#### `order_line_items`

| Column | Type | Constraints / Notes |
| :--- | :--- | :--- |
| `line_item_id` | `VARCHAR(64)` | `PRIMARY KEY` |
| `order_id` | `VARCHAR(64)` | `NOT NULL`, `INDEX` (Shard Key) |
| `sku_id` | `VARCHAR(64)` | `NOT NULL` |
| `quantity` | `INT` | `NOT NULL` |
| `unit_price` | `DECIMAL(14,2)` | `NOT NULL` |
| `item_status` | `VARCHAR(32)` | `PENDING_ALLOCATION`, `ALLOCATED`, `BACKORDERED`, `FULFILLED`, `RETURNED`, `CANCELLED` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL` |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL` |

#### `shipments`

| Column | Type | Constraints / Notes |
| :--- | :--- | :--- |
| `shipment_id` | `VARCHAR(64)` | `PRIMARY KEY` |
| `order_id` | `VARCHAR(64)` | `NOT NULL`, `INDEX` (Shard Key) |
| `warehouse_id` | `VARCHAR(64)` | `NOT NULL` |
| `carrier_code` | `VARCHAR(32)` | Carrier identifier |
| `tracking_number` | `VARCHAR(128)` | Nullable AWB / tracking ID |
| `shipment_status` | `VARCHAR(32)` | `CREATED`, `PACKING`, `PACKED`, `SHIPPED`, `IN_TRANSIT`, `DELIVERED`, `CANCELLED`, `RTO_RETURNED` |
| `promised_delivery_at` | `TIMESTAMPTZ` | Promised delivery timestamp |
| `cod_amount` | `DECIMAL(14,2)` | `NOT NULL DEFAULT 0.00` |
| `shipped_at` | `TIMESTAMPTZ` | Nullable |
| `delivered_at` | `TIMESTAMPTZ` | Nullable |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL` |

#### `shipment_items`

| Column | Type | Constraints / Notes |
| :--- | :--- | :--- |
| `shipment_id` | `VARCHAR(64)` | `NOT NULL` |
| `line_item_id` | `VARCHAR(64)` | `NOT NULL` |
| `order_id` | `VARCHAR(64)` | `NOT NULL` (Shard Key) |
| `quantity` | `INT` | `NOT NULL` |
| *Composite PK* | `(shipment_id, line_item_id)` | |

#### `outbox_events`

| Column | Type | Constraints / Notes |
| :--- | :--- | :--- |
| `event_id` | `VARCHAR(64)` | `PRIMARY KEY` |
| `aggregate_type` | `VARCHAR(32)` | `ORDER` or `SHIPMENT` |
| `aggregate_id` | `VARCHAR(64)` | `order_id` or `shipment_id` |
| `order_id` | `VARCHAR(64)` | `NOT NULL`, `INDEX` (Shard Key / Kafka partition key) |
| `event_type` | `VARCHAR(64)` | `OrderCreated`, `OrderConfirmed`, `OrderCancelled`, `ShipmentDispatched`, `ShipmentShipped`, etc. |
| `topic_name` | `VARCHAR(128)` | Target Kafka topic |
| `payload_json` | `JSONB` | Event envelope & payload |
| `status` | `VARCHAR(24)` | `PENDING`, `PUBLISHED` |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL` (Supports time-range partition pruning/retention) |

### 8.3 Order Query Service — MongoDB Collections

1. **`customer_order_summaries` (Sharded / Partitioned by `customer_id`):**
   * **Shard/Partition Key:** `customer_id`
   * **Compound Index:** `{ customer_id: 1, created_at: -1, order_id: -1 }`
   * **Purpose:** Fast paginated order history for a logged-in customer (`GET /v1/orders`).
2. **`order_tracking_views` (Keyed / Sharded by `order_id`):**
   * **Shard/Lookup Key:** `order_id`
   * **Purpose:** Single-document fetch for order details (`GET /v1/orders/{order_id}`) and per-shipment tracking (`GET /v1/orders/{order_id}/tracking`) with embedded `shipments[]`, `tracking_events[]`, and optional return summaries.
3. **`processed_events` (Deduplication Tracking):**
   * **Key / Index:** Unique index on `event_id` (with TTL index on `processed_at` to bound storage).

### 8.4 Notification Service — Delivery & Deduplication Store

* **`notification_deliveries`:**
  * Partition/lookup by `order_id` or `notification_id`, with secondary index on `(customer_id, created_at)`.
  * Unique constraint/index on `event_id` (and channel/template scope if fan-out per event is used) to prevent duplicate customer notifications on Kafka replays.
  * Tracks `channel`, `template_code`, `delivery_status` (`QUEUED`, `SENT`, `DELIVERED`, `FAILED`, `SKIPPED_DUPLICATE`), `attempt_count`, `provider_message_id`, `last_error`, `created_at`, and `updated_at`.

## 9. Kafka Topics, Partitioning & Event Payloads

### 9.1 Topic Standards & Ordering

* **Naming:** `<domain>.<aggregate>.<event-or-command>.v1`
* **Partition Key:** `order_id` on order/shipment/inventory/payment topics so all state transitions for a single order remain ordered per partition.
* **Delivery Semantics:** At-least-once via Transactional Outbox + idempotent consumers (`event_id` dedup + `order_version` / `occurred_at` monotonicity checks). Dead-letter topics (`<topic>.dlq.v1`) capture unprocessable messages after retries.

### 9.2 Topic Catalog

* `oms.order.events.v1` (Produced by **Order Service**; consumed by **Order Query Service**, **Notification Service**, **Return Service**, Analytics)
* `oms.shipment.events.v1` (Produced by **Order Service**; consumed by **Order Query Service**, **Notification Service**, **Payment Service**, **Return Service**)
* `oms.shipment.dispatch.v1` (Produced by **Order Service** only when dispatch-eligible; consumed by **Warehouse / WMS**)
* `oms.inventory.commands.v1` (Produced by **Order Service**; consumed by **Inventory Service** for `ConfirmReservation`, `ReleaseReservation`, `RestoreStockOnRto`)
* `payment.intent.events.v1` (Produced by **Payment Service**; consumed by **Order Service**, **Notification Service**)
* `wms.shipment.updates.v1` (Produced by **Warehouse / Carrier Adapter**; consumed by **Order Service**)
* `return.events.v1` *(External Return Service Integration)* (Produced by **Return Service**; consumed by **Order Service** for order-status updates, **Order Query Service** for read projections, and **Notification Service** for customer alerts)

### 9.3 Sample Event Payloads

#### `oms.order.events.v1` (`OrderCreated`)

```json
{
  "event_id": "evt_781029",
  "event_type": "OrderCreated",
  "schema_version": 1,
  "occurred_at": "2026-11-27T10:15:00Z",
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_version": 1,
  "data": {
    "order_status": "ALLOCATED",
    "payment_method": "PREPAID_CARD",
    "payment_status": "AUTHORIZED",
    "payment_intent_id": "pi_998877",
    "currency": "INR",
    "total_amount": 68999.00,
    "line_items": [
      { "line_item_id": "li_1", "sku_id": "sku_laptop_14", "quantity": 1, "unit_price": 67500.00, "item_status": "ALLOCATED" },
      { "line_item_id": "li_2", "sku_id": "sku_sleeve_14", "quantity": 1, "unit_price": 1499.00, "item_status": "ALLOCATED" }
    ],
    "shipments": [
      {
        "shipment_id": "shp_9001_1",
        "warehouse_id": "wh_blr_north",
        "shipment_status": "CREATED",
        "promised_delivery_at": "2026-11-29T20:00:00Z",
        "cod_amount": 0.00
      }
    ]
  }
}
```

#### `oms.shipment.dispatch.v1` (`ShipmentDispatched`)

```json
{
  "event_id": "evt_781035",
  "event_type": "ShipmentDispatched",
  "schema_version": 1,
  "occurred_at": "2026-11-27T10:15:01Z",
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_version": 1,
  "data": {
    "shipment_id": "shp_9001_1",
    "warehouse_id": "wh_blr_north",
    "shipment_status": "CREATED",
    "promised_delivery_at": "2026-11-29T20:00:00Z",
    "shipping_address": { "pincode": "560001", "city": "Bengaluru" },
    "items": [
      { "line_item_id": "li_1", "sku_id": "sku_laptop_14", "quantity": 1 }
    ]
  }
}
```

#### `oms.shipment.events.v1` (`ShipmentShipped`)

```json
{
  "event_id": "evt_781190",
  "event_type": "ShipmentShipped",
  "schema_version": 1,
  "occurred_at": "2026-11-27T14:30:00Z",
  "order_id": "ord_9001",
  "customer_id": "cust_10482",
  "order_version": 2,
  "data": {
    "shipment_id": "shp_9001_1",
    "warehouse_id": "wh_blr_north",
    "carrier_code": "BLUEDART",
    "tracking_number": "BD123456789",
    "shipment_status": "SHIPPED",
    "shipped_at": "2026-11-27T14:30:00Z",
    "location": "Bengaluru Hub",
    "capture_eligible_amount": 67500.00,
    "payment_intent_id": "pi_998877"
  }
}
```

#### `payment.intent.events.v1` (`PaymentCaptured`)

```json
{
  "event_id": "evt_pay_55012",
  "event_type": "PaymentCaptured",
  "schema_version": 1,
  "occurred_at": "2026-11-27T10:19:40Z",
  "order_id": "ord_9002",
  "customer_id": "cust_10482",
  "data": {
    "payment_intent_id": "pi_998880",
    "payment_method": "ASYNC_ONLINE",
    "payment_status": "CAPTURED",
    "capture_reference": "cap_77123",
    "amount": 12400.00,
    "currency": "INR"
  }
}
```

## 10. Observability (Metrics, Alerts & Tracing)

### 10.1 Key Metrics

* **Order Service (Write `p99 < 250 ms`):**
  * `oms_order_create_duration_seconds` (`p50`, `p95`, `p99` by `payment_method`, `result_status`) and `oms_order_create_requests_total`.
  * `oms_downstream_call_duration_seconds` and `oms_downstream_errors_total` (`routing_promise`, `inventory`, `payment`).
  * `oms_idempotency_hits_total` (`COMPLETED_REPLAY`, `IN_PROGRESS_CONFLICT`, `PAYLOAD_MISMATCH`) and `oms_optimistic_lock_conflicts_total`.
  * `oms_outbox_pending_count`, `oms_outbox_relay_lag_seconds`, `oms_pending_payment_active_count`, `oms_pending_payment_expired_total`.
* **Order Query Service (Read `p99 < 50 ms`):**
  * `oqs_read_duration_seconds` (`p50`, `p95`, `p99` by route: `list_orders`, `get_order`, `get_tracking`) and `oqs_read_requests_total`.
  * `oqs_mongo_op_duration_seconds`, `oqs_projection_lag_seconds`, `oqs_stale_events_dropped_total`, `oqs_duplicate_events_skipped_total`.
* **Notification Service:**
  * `notif_dispatched_total`, `notif_delivery_duration_seconds` (by `channel`, `template_code`, `delivery_status`), `notif_duplicates_skipped_total`, `notif_provider_errors_total`, `notif_retry_queue_depth`.
* **Infrastructure & Kafka:**
  * PostgreSQL shard connection pool utilization, lock waits, replication lag, and shard request distribution.
  * MongoDB WiredTiger cache hit ratio, read/write queue depth, and shard latency.
  * Redis memory utilization, evictions (`evicted_keys_total`), and command latency.
  * Kafka `kafka_consumergroup_lag` per consumer group/topic and `dlq_messages_produced_total`.

### 10.2 Critical Alerts

* **`OrderWriteLatencyHigh`:** `POST /v1/orders` `p99 > 250 ms` for 5m $\rightarrow$ Inspect downstream span durations (`routing`, `inventory`, `payment`) and PostgreSQL shard pool/lock contention.
* **`OrderReadLatencyHigh`:** Order Query Service `p99 > 50 ms` for 5m $\rightarrow$ Check MongoDB read queue/WiredTiger cache pressure, index usage, or hot-key load.
* **`OutboxRelayStalled`:** `oms_outbox_relay_lag_seconds > 30s` or pending outbox backlog growing for 3m $\rightarrow$ Check CDC/outbox relay health and Kafka broker availability.
* **`KafkaConsumerLagCritical`:** Lag on `oms.shipment.dispatch.v1`, `oms.order.events.v1`, or `oms.shipment.events.v1` breaches SLA threshold for 5m $\rightarrow$ Scale consumers, check DB/downstream slowness, and inspect DLQ rates.
* **`DeadLetterQueueSpike`:** Any message routed to `*.dlq.v1` in 5m $\rightarrow$ Triage poison payload, schema version, or downstream bug before replay.
* **`PendingPaymentExpirySpike`:** Spike in `oms_pending_payment_expired_total` $\rightarrow$ Check payment gateway callbacks and `payment.intent.events.v1` consumer health.
* **`NotificationDeliveryDrop`:** Delivery success drops or provider 5xx/rate-limit errors spike for 10m $\rightarrow$ Check SMS/email/push/WhatsApp provider health and retry queue depth.
* **`IdempotencyStoreDegraded`:** Redis latency spikes, key evictions rise, or lock errors occur $\rightarrow$ Check Redis cluster memory/health and verify retry safety.

### 10.3 Distributed Tracing & Logging

* Propagate OpenTelemetry `traceparent` across HTTP requests and Kafka headers, correlating every log line with `trace_id`, `span_id`, `order_id`, `shipment_id`, `customer_id`, `payment_intent_id`, `idempotency_key`, and `event_id` while redacting sensitive payment/PII fields.

## 11. Gaps & Operational Edge Cases to Close Before Production

1. **Shard Directory / Routing Metadata:** Document how `Order Service` maps any `order_id` to its exact PostgreSQL shard (e.g., deterministic hash ring or `order_id` prefix/shard map) so `POST /v1/orders/{order_id}/cancel` and `wms.shipment.updates.v1` consumers hit the right shard without scatter-gather.
2. **Partial Shipment & Partial Capture / Refund Math:** Clarify how `total_amount`, `authorized_amount`, `captured_amount`, and `cod_amount` behave when a multi-shipment order has one shipment shipped (`CAPTURED` / `PARTIALLY_CAPTURED`), one cancelled (`CANCELLED`), or one returned (`RTO_RETURNED`).
3. **Out-of-Order Carrier / WMS Events:** Define explicit state-transition guards in `Order Service` (e.g., ignoring a stale `PACKED` event if `SHIPPED` was already recorded) alongside consumer-level `order_version` / `occurred_at` checks in `Order Query Service`.
4. **Cold Data Archival & Re-Projection / Backfill:** Define retention/archival policy for old `outbox_events` and historical `orders` in PostgreSQL, plus a replay/backfill runbook from PostgreSQL/Kafka to rebuild `Order Query Service` MongoDB collections if a projection ever drifts.
5. **Authentication, Authorization & Rate Limiting:** Specify caller auth (mTLS/JWT/service-to-service scopes), customer ownership enforcement on read/cancel APIs, and per-customer/per-IP rate limits at the API Gateway.