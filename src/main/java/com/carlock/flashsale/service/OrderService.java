package com.carlock.flashsale.service;

import com.carlock.flashsale.entity.InventoryReservation;
import com.carlock.flashsale.entity.OrderLineItem;
import com.carlock.flashsale.entity.OrderStatus;
import com.carlock.flashsale.entity.Product;
import com.carlock.flashsale.entity.SaleOrder;

import javax.ejb.Stateless;
import javax.inject.Inject;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

@Stateless
public class OrderService {

    private static final Logger LOG = Logger.getLogger(OrderService.class.getName());

    /** Default product category sent to the external pricing/tax API. */
    private static final String DEFAULT_CATEGORY = "ELECTRONICS";
    /** Default shipping state for tax calculation. */
    private static final String DEFAULT_STATE = "NY";

    @PersistenceContext(unitName = "flashSalePU")
    private EntityManager em;

    @Inject
    private InventoryService inventoryService;

    @Inject
    private DiscountService discountService;

    @Inject
    private ExternalPricingClient pricingClient;

    public SaleOrder createOrder(
        String customerId,
        String sku,
        String variantCode,
        int quantity,
        String idempotencyKey
    ) {
        LOG.info("Creating order: customer=" + customerId + ", sku=" + sku
                + ", qty=" + quantity + ", idempotencyKey=" + idempotencyKey);

        Product product = inventoryService.getProductBySku(sku);

        if (product == null) {
            LOG.warning("Product not found: " + sku);
            return null;
        }

        SaleOrder order = new SaleOrder();
        order.setOrderReference("ORD-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase());
        order.setCustomerId(customerId);
        order.setStatus(OrderStatus.PENDING);

        if (!inventoryService.deductInventory(sku, quantity)) {
            LOG.warning("Could not deduct inventory for " + sku);
            return null;
        }

        // Create a HELD reservation so cleanup can restore stock if checkout fails
        InventoryReservation reservation = new InventoryReservation();
        reservation.setOrderReference(order.getOrderReference());
        reservation.setProductSku(sku);
        reservation.setQuantityReserved(quantity);
        reservation.setStatus("HELD");
        reservation.setReservedAt(new Date());
        Calendar expiry = Calendar.getInstance();
        expiry.add(Calendar.MINUTE, 10);
        reservation.setExpiresAt(expiry.getTime());
        em.persist(reservation);

        order.setStatus(OrderStatus.INVENTORY_RESERVED);

        try {
            BigDecimal unitPrice = discountService.calculateEffectivePrice(product, customerId);
            BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(quantity));

            BigDecimal taxRate = pricingClient.fetchTaxRate(DEFAULT_CATEGORY, DEFAULT_STATE);
            BigDecimal taxAmount = lineTotal.multiply(taxRate).setScale(2, RoundingMode.HALF_UP);
            BigDecimal totalWithTax = lineTotal.add(taxAmount);

            LOG.info("Tax for order: subtotal=" + lineTotal + ", taxRate=" + taxRate
                    + ", tax=" + taxAmount + ", total=" + totalWithTax);

            order.setStatus(OrderStatus.CONFIRMED);
            order.setTotalAmount(totalWithTax);
            order.setDiscountApplied(
                    product.getBasePrice().subtract(unitPrice).multiply(BigDecimal.valueOf(quantity)));
            order.setCreatedAt(new Date());
            order.setIdempotencyKey(idempotencyKey);

            OrderLineItem item = new OrderLineItem();
            item.setOrder(order);
            item.setProductSku(sku);
            item.setVariantCode(variantCode);
            item.setQuantity(quantity);
            item.setUnitPrice(unitPrice);
            item.setLineTotal(lineTotal);
            order.getLineItems().add(item);

            // Confirm the reservation so cleanup won't expire it
            reservation.setStatus("CONFIRMED");
            em.merge(reservation);

            em.persist(order);

            LOG.info("Order created: " + order.getOrderReference());
            return order;
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Order failed after inventory deduction, restoring stock for " + sku, e);
            inventoryService.restoreInventory(sku, quantity);
            reservation.setStatus("EXPIRED");
            em.merge(reservation);
            return null;
        }
    }

    public SaleOrder findByReference(String orderReference) {
        List<SaleOrder> results = em.createNamedQuery("SaleOrder.findByOrderRef", SaleOrder.class)
                .setParameter("orderReference", orderReference)
                .getResultList();
        return results.isEmpty() ? null : results.get(0);
    }
}
