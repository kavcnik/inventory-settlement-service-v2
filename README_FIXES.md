# Fix Documentation — Flash Sale Inventory Service

## 1. Atomic Inventory Settlement (Requirement 4.1)

### Strategy: Redis Distributed Lock + Database Atomic UPDATE

**Why Redis distributed lock?**
The constraint prohibits `synchronized` and `ReentrantLock` because those are JVM-local — they don't work across multiple WildFly nodes in a clustered deployment. Redis provides a distributed mutex using the `SET key value NX EX timeout` atomic command, which is safe across all application server instances.

**How it works:**
1. Before any inventory operation, the service acquires a Redis lock keyed by `inventory:lock:{SKU}`.
2. The lock has a 5-second TTL to prevent deadlocks if the holding thread crashes.
3. The lock value is a random UUID — release uses a Lua script that only deletes the key if the value matches, preventing one thread from accidentally releasing another's lock.
4. Once the lock is held, the actual deduction is a single JPQL `UPDATE ... WHERE quantityOnHand >= :qty` — this is atomic at the database level and returns 0 rows if stock is insufficient.
5. The lock is released in a `finally` block.

**Why both Redis lock AND atomic UPDATE?**
Defense in depth. The Redis lock serializes concurrent requests, and the database `WHERE` clause is the ultimate guard against overselling — even if the Redis lock fails (e.g., Redis goes down), the database constraint prevents negative stock.

**Trade-off:** Lock contention on a single SKU means requests are serialized. For a flash sale on one product, this is desirable — it prevents overselling. The retry loop (50 attempts × 100ms) gives threads up to 5 seconds to acquire the lock before giving up.

---

## 2. Distributed Idempotency (Requirement 4.3)

### Strategy: Redis SET NX EX (Claim Check Pattern)

**Why Redis?**
The constraint prohibits adding a unique constraint to the database. Redis `SET NX EX` provides an atomic "claim" operation — only the first request with a given key succeeds, all others are rejected.

**How it works:**
1. When a `POST /api/orders` arrives with an `Idempotency-Key` header, the resource class attempts `SET idempotency:{key} "PROCESSING" NX EX 3600`.
2. If the SET returns `null`, the key already exists — the request is a duplicate and gets HTTP 409.
3. If the SET returns `"OK"`, this is the first request — it proceeds to create the order.
4. After successful order creation, the Redis value is updated from `"PROCESSING"` to the order reference, so subsequent duplicate requests can report which order was created.
5. If order creation fails (e.g., insufficient stock), the idempotency key is deleted from Redis so the client can retry.
6. Keys expire after 1 hour (TTL), so Redis memory is bounded.

**Trade-off:** If Redis is unavailable, the idempotency check is skipped and the request proceeds without deduplication. This is a deliberate availability-over-consistency choice — it's better to occasionally allow a duplicate than to reject all orders when Redis is down.

---

## 3. JPA Query Optimization (Requirement 4.2)

### Strategy: Multiple JOIN FETCH Queries (3 total, avoids Cartesian product)

Changed all `@OneToMany` and `@ManyToOne` relationships from `FetchType.EAGER` to `FetchType.LAZY`. The catalog endpoint now uses 3 explicit queries:

1. `SELECT DISTINCT p FROM Product p LEFT JOIN FETCH p.variants` — loads all products with their variants
2. `SELECT DISTINCT p FROM Product p LEFT JOIN FETCH p.reviews` — loads reviews (Hibernate L1 cache attaches them to the already-loaded Product instances)
3. `SELECT DISTINCT v FROM ProductVariant v LEFT JOIN FETCH v.priceTiers WHERE v.product IN :products` — loads price tiers for all variants

This keeps the total query count fixed at 3, regardless of data volume. A single `JOIN FETCH` with all three collections would produce a massive Cartesian product.

---

## 4. Timezone Fix (Requirement 4.4)

Changed `Calendar.getInstance()` to `Calendar.getInstance(TimeZone.getTimeZone("America/New_York"))`. This ensures the Tuesday check uses the Eastern timezone regardless of the server's system timezone, and correctly handles DST transitions.

---

## 5. Circuit Breaker (Requirement 4.5)

### Strategy: Manual State Machine with Atomic Counters

Implemented a `CircuitBreaker` class using `AtomicInteger` (failure count) and `AtomicLong` (timestamp) for thread-safe state management without explicit locks.

**State transitions:**
- **CLOSED → OPEN:** After 5 consecutive failures, the circuit opens for 30 seconds.
- **OPEN → HALF_OPEN:** After 30 seconds, one probe request is allowed through.
- **HALF_OPEN → CLOSED:** If the probe succeeds, the circuit closes and resets the failure counter.
- **HALF_OPEN → OPEN:** If the probe fails, the circuit reopens for another 30 seconds.

When the circuit is OPEN, `fetchTaxRate()` immediately returns `getDefaultTaxRate()` (hardcoded per-state rates) without calling the external API. The JAX-RS client now has a 2-second connect/read timeout to prevent thread starvation.

---

## 6. Reservation Cleanup (Bonus)

Completed the `ReservationCleanupService` skeleton. Every 60 seconds it queries for `HELD` reservations past their `expires_at`, restores the reserved quantity via the now-atomic `restoreInventory()`, and marks the reservation as `EXPIRED`. Each reservation is processed independently — a failure on one does not block others.
