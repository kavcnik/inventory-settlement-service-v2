# Forensic Audit — Flash Sale Inventory Service

## Flaw 1: Race Condition in Inventory Deduction (Overselling)

**Symptom:** During `StressTest.java` execution, 50 concurrent buyers attempt to purchase a product with only 10 units in stock. Far more than 10 orders succeed (HTTP 201), meaning the system **oversells** inventory.

**Root Cause:** `InventoryService.deductInventory()` (lines 19–43) uses a classic **read-check-write** pattern without any atomic guard. Multiple threads read the same `quantityOnHand` value before any of them write the decremented value back. The `@Version` optimistic lock on `Product` exists but there is no retry loop — when an `OptimisticLockException` occurs, it simply propagates as a server error rather than retrying the deduction, and under high concurrency many threads slip through before any version conflict is detected.

**Impact:** **Lost revenue and fulfillment failures.** The business ships more orders than it has physical stock. Customers receive order confirmations that cannot be fulfilled, leading to cancellations, refund costs, and reputational damage.

---

## Flaw 2: N+1 (Cartesian Product) Query Explosion on Catalog Load

**Symptom:** `GET /api/products` causes a massive spike in database queries. With 10 products, 50 variants, and 150 price tiers, the connection pool is exhausted under moderate traffic.

**Root Cause:** `Product.java` declares both `variants` and `reviews` with `FetchType.EAGER` (lines 39, 42). `ProductVariant.java` also declares `priceTiers` as `FetchType.EAGER` (line 34). When Hibernate loads a `Product`, it issues separate SELECT statements for each collection. Worse, having **two EAGER bag/set collections** on `Product` can produce a Cartesian product join, multiplying the result set. The named query `Product.findAll` has no `JOIN FETCH`, so Hibernate falls back to individual lazy-init selects per collection per entity — resulting in `1 + N + N + (N × M)` queries (products + variants + reviews + price tiers).

**Impact:** **Database connection pool exhaustion** under normal catalog browsing traffic. The endpoint effectively DDoS-es its own database, causing latency spikes across all endpoints sharing the same connection pool.

---

## Flaw 3: Idempotency Key Stored but Never Enforced

**Symptom:** In `StressTest.java` Test 2 (Idempotency), sending 5 identical `POST /api/orders` requests with the same `Idempotency-Key` header creates **5 separate orders** instead of 1.

**Root Cause:** `OrderResource.java` (line 24) reads the `Idempotency-Key` header and passes it to `OrderService.createOrder()`, which stores it in `SaleOrder.idempotencyKey` (line 84) — but **nobody ever checks** whether an order with that key already exists. There is no Redis lookup, no database lookup, and no unique constraint on `idempotency_key` in the schema.

**Impact:** **Duplicate charges and double inventory deductions.** Customers who retry a slow request (or whose browser auto-retries) are charged multiple times. Inventory is deducted multiple times for what the customer intended as a single purchase.

---

## Flaw 4: Timezone Bug in Tuesday Discount Logic (DST-Unaware)

**Symptom:** Users in the Eastern Time Zone (New York) report that Tuesday flash-sale discounts are applied prematurely on Monday evenings, or missed entirely on Tuesday mornings.

**Root Cause:** `DiscountService.isTuesdayInEastern()` (line 108) calls `Calendar.getInstance()` **without specifying a timezone**. This defaults to the JVM's system timezone. When the application server runs in UTC (as is standard for cloud deployments), the day-of-week calculation is wrong for Eastern Time users. For example, at 10 PM Monday Eastern (which is 2 AM Tuesday UTC), the UTC-based check returns `TUESDAY`, applying the discount a day early. During DST transitions, the offset shifts between UTC-5 and UTC-4, compounding the error.

**Impact:** **Incorrect pricing / lost revenue.** Discounts are given when they shouldn't be (Monday evening UTC = Tuesday in UTC but not in ET), or withheld when they should apply (Tuesday morning ET = still Monday in some timezones). This directly affects revenue and erodes customer trust.

---

## Flaw 5: No Circuit Breaker or Timeout on External Pricing API

**Symptom:** When the external pricing mock service is slow or down, order creation hangs for 30+ seconds per request. Under load, this exhausts the EJB thread pool, causing **cascading failure** across all endpoints — even `GET /api/health` becomes unresponsive.

**Root Cause:** `ExternalPricingClient.fetchTaxRate()` (lines 73–101) creates a JAX-RS `Client` with **no connection or read timeout** configured (line 55). There is no circuit breaker — even after 50 consecutive failures, every new order still attempts the external call. The fallback method `getDefaultTaxRate()` (line 108) exists but is **never called**. When the external service returns HTTP 500, a `RuntimeException` is thrown (line 94), which rolls back the entire JTA transaction — meaning inventory was already deducted but the order is not created, leaving inventory in a phantom-deducted state.

**Impact:** **Thread pool exhaustion and cascading failure.** A single slow external dependency brings down the entire application. Additionally, the lack of fallback means orders fail completely when a reasonable default tax rate could be used, causing direct revenue loss during external service outages.

---

## Flaw 6: Cartesian Product from Multiple EAGER Collections

**Symptom:** Query results for products contain duplicate rows. JSON responses from `GET /api/products` may show the same variant or review repeated multiple times.

**Root Cause:** `Product.java` has two `@OneToMany(fetch = FetchType.EAGER)` collections — `variants` (List) and `reviews` (Set). When Hibernate joins both collections in a single query, it produces a **Cartesian product**: if a product has 5 variants and 4 reviews, the SQL result has 20 rows for that product. While `reviews` is a `Set` (which deduplicates), `variants` is a `List` which will contain duplicates from the Cartesian join. This inflates response payloads and causes incorrect data rendering on the frontend.

**Impact:** **Data integrity issues in API responses.** Clients receive inflated, duplicate data. If business logic iterates over variants (e.g., to calculate total available stock), duplicates cause incorrect calculations.

---

## Flaw 7: Reservation Cleanup Not Implemented (Inventory Leak)

**Symptom:** Over time, inventory that was reserved for abandoned checkouts is never returned to the available pool. Products appear out-of-stock even when no orders were completed.

**Root Cause:** `ReservationCleanupService.cleanupExpiredReservations()` (lines 54–74) is a skeleton — the `@Schedule` method fires every 60 seconds but only logs "NO-OP — not yet implemented". Expired `InventoryReservation` records in `HELD` status are never transitioned to `EXPIRED`, and their `quantityReserved` is never restored to `Product.quantityOnHand`.

**Impact:** **Phantom stock depletion.** Available inventory shrinks over time as abandoned reservations permanently lock stock. During flash sales with limited inventory, this means legitimate customers are turned away even though the reserved stock was never actually purchased.

---

## Flaw 8: Order State Machine Skipped

**Symptom:** All orders are immediately set to `CONFIRMED` status, regardless of whether inventory reservation or payment processing is complete.

**Root Cause:** `OrderService.createOrder()` (line 79) sets `order.setStatus(OrderStatus.CONFIRMED)` directly, bypassing the `PENDING` and `INVENTORY_RESERVED` intermediate states defined in `OrderStatus.java`. There is no state machine governing transitions.

**Impact:** **No audit trail and no recovery path.** If the transaction fails partway through (e.g., after inventory deduction but before persistence), there is no intermediate state to identify and recover from. Customer support cannot distinguish between orders that are genuinely confirmed vs. orders that are in-progress. Automated reconciliation systems cannot detect stuck orders.
