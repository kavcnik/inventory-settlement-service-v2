package com.carlock.flashsale.service;

import com.carlock.flashsale.entity.Product;
import com.carlock.flashsale.entity.ProductVariant;
import redis.clients.jedis.Jedis;

import javax.ejb.Stateless;
import javax.inject.Inject;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

@Stateless
public class InventoryService {

    private static final Logger LOG = Logger.getLogger(InventoryService.class.getName());

    private static final String LOCK_PREFIX = "inventory:lock:";
    private static final int LOCK_TIMEOUT_SECONDS = 5;
    private static final int LOCK_RETRY_ATTEMPTS = 50;
    private static final long LOCK_RETRY_DELAY_MS = 100;

    @PersistenceContext(unitName = "flashSalePU")
    private EntityManager em;

    @Inject
    private RedisProvider redisProvider;

    /**
     * Atomically deducts inventory using a Redis distributed lock
     * combined with a database-level atomic UPDATE.
     */
    public boolean deductInventory(String sku, int quantity) {
        String lockKey = LOCK_PREFIX + sku;
        String lockValue = UUID.randomUUID().toString();

        boolean locked = false;
        try {
            locked = acquireLock(lockKey, lockValue);
            if (!locked) {
                LOG.warning("Could not acquire inventory lock for SKU: " + sku);
                return false;
            }

            // Atomic UPDATE at the database level — only succeeds if enough stock
            int updatedRows = em.createQuery(
                    "UPDATE Product p SET p.quantityOnHand = p.quantityOnHand - :qty " +
                    "WHERE p.sku = :sku AND p.quantityOnHand >= :qty")
                    .setParameter("qty", quantity)
                    .setParameter("sku", sku)
                    .executeUpdate();

            if (updatedRows == 0) {
                LOG.info("Insufficient stock for " + sku + " (need " + quantity + ")");
                return false;
            }

            LOG.info("Deducted " + quantity + " from " + sku);
            return true;
        } finally {
            if (locked) {
                releaseLock(lockKey, lockValue);
            }
        }
    }

    /**
     * Atomically restores inventory using the same locking pattern.
     */
    public void restoreInventory(String sku, int quantity) {
        String lockKey = LOCK_PREFIX + sku;
        String lockValue = UUID.randomUUID().toString();

        boolean locked = false;
        try {
            locked = acquireLock(lockKey, lockValue);
            if (!locked) {
                LOG.severe("Could not acquire lock to restore inventory for: " + sku);
                return;
            }

            em.createQuery(
                    "UPDATE Product p SET p.quantityOnHand = p.quantityOnHand + :qty " +
                    "WHERE p.sku = :sku")
                    .setParameter("qty", quantity)
                    .setParameter("sku", sku)
                    .executeUpdate();

            LOG.info("Restored " + quantity + " units to " + sku);
        } finally {
            if (locked) {
                releaseLock(lockKey, lockValue);
            }
        }
    }

    /**
     * Returns all products with their variants, price tiers, and reviews.
     * Uses 3 queries to avoid Cartesian product:
     *   1. Products + Variants (JOIN FETCH)
     *   2. Products + Reviews (JOIN FETCH)
     *   3. Variants + PriceTiers (JOIN FETCH)
     */
    public List<Product> getAllProducts() {
        List<Product> products = em.createNamedQuery("Product.findAllWithVariants", Product.class)
                .getResultList();

        if (products.isEmpty()) {
            return products;
        }

        em.createNamedQuery("Product.findAllWithReviews", Product.class)
                .getResultList();

        em.createQuery(
                "SELECT DISTINCT v FROM ProductVariant v LEFT JOIN FETCH v.priceTiers WHERE v.product IN :products",
                ProductVariant.class)
                .setParameter("products", products)
                .getResultList();

        return products;
    }

    public Product getProductBySku(String sku) {
        List<Product> results = em.createNamedQuery("Product.findBySku", Product.class)
                .setParameter("sku", sku)
                .getResultList();
        return results.isEmpty() ? null : results.get(0);
    }

    private boolean acquireLock(String key, String value) {
        for (int i = 0; i < LOCK_RETRY_ATTEMPTS; i++) {
            try (Jedis jedis = redisProvider.getPool().getResource()) {
                String result = jedis.set(key, value, "NX", "EX", LOCK_TIMEOUT_SECONDS);
                if ("OK".equals(result)) {
                    return true;
                }
            } catch (Exception e) {
                LOG.warning("Redis lock attempt failed: " + e.getMessage());
            }
            try {
                Thread.sleep(LOCK_RETRY_DELAY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private void releaseLock(String key, String value) {
        // Lua script ensures we only delete our own lock
        String luaScript = "if redis.call('get', KEYS[1]) == ARGV[1] then " +
                "return redis.call('del', KEYS[1]) else return 0 end";
        try (Jedis jedis = redisProvider.getPool().getResource()) {
            jedis.eval(luaScript, Collections.singletonList(key), Collections.singletonList(value));
        } catch (Exception e) {
            LOG.warning("Failed to release Redis lock: " + e.getMessage());
        }
    }
}
