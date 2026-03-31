package com.carlock.flashsale.service;

import com.carlock.flashsale.entity.InventoryReservation;

import javax.ejb.Schedule;
import javax.ejb.Singleton;
import javax.ejb.Startup;
import javax.inject.Inject;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import java.util.Date;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

@Singleton
@Startup
public class ReservationCleanupService {

    private static final Logger LOG = Logger.getLogger(ReservationCleanupService.class.getName());

    @PersistenceContext(unitName = "flashSalePU")
    private EntityManager em;

    @Inject
    private InventoryService inventoryService;

    @Schedule(second = "0", minute = "*", hour = "*", persistent = false)
    public void cleanupExpiredReservations() {
        LOG.info("Reservation cleanup triggered at " + new Date());

        List<InventoryReservation> expired = em.createNamedQuery(
                "InventoryReservation.findExpired", InventoryReservation.class)
                .setParameter("now", new Date())
                .getResultList();

        if (expired.isEmpty()) {
            LOG.info("No expired reservations found.");
            return;
        }

        int restored = 0;
        int failed = 0;

        for (InventoryReservation reservation : expired) {
            try {
                inventoryService.restoreInventory(
                        reservation.getProductSku(),
                        reservation.getQuantityReserved());

                reservation.setStatus("EXPIRED");
                em.merge(reservation);
                restored++;

                LOG.info("Expired reservation " + reservation.getId()
                        + " for " + reservation.getProductSku()
                        + " (qty " + reservation.getQuantityReserved() + ")");
            } catch (Exception e) {
                failed++;
                LOG.log(Level.WARNING,
                        "Failed to expire reservation " + reservation.getId(), e);
            }
        }

        LOG.info("Reservation cleanup completed: " + restored + " expired, " + failed + " failed.");
    }
}
