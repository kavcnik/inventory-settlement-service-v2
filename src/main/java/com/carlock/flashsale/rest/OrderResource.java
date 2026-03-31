package com.carlock.flashsale.rest;

import com.carlock.flashsale.entity.SaleOrder;
import com.carlock.flashsale.rest.dto.CreateOrderRequest;
import com.carlock.flashsale.service.OrderService;
import com.carlock.flashsale.service.RedisProvider;
import redis.clients.jedis.Jedis;

import javax.inject.Inject;
import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.logging.Logger;

@Path("/orders")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class OrderResource {

    private static final Logger LOG = Logger.getLogger(OrderResource.class.getName());
    private static final String IDEMPOTENCY_PREFIX = "idempotency:";
    private static final int IDEMPOTENCY_TTL_SECONDS = 3600; // 1 hour

    @Inject
    private OrderService orderService;

    @Inject
    private RedisProvider redisProvider;

    @POST
    public Response createOrder(
            CreateOrderRequest request,
            @HeaderParam("Idempotency-Key") String idempotencyKey
    ) {
        if (request == null || request.getCustomerId() == null || request.getSku() == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\": \"Missing required fields: customerId, sku\"}")
                    .build();
        }

        if (request.getQuantity() <= 0) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\": \"Quantity must be positive\"}")
                    .build();
        }

        // Idempotency check via Redis
        if (idempotencyKey != null && !idempotencyKey.isEmpty()) {
            String redisKey = IDEMPOTENCY_PREFIX + idempotencyKey;

            try (Jedis jedis = redisProvider.getPool().getResource()) {
                // SET NX EX — atomically set only if key does not exist, with TTL
                String result = jedis.set(redisKey, "PROCESSING", "NX", "EX", IDEMPOTENCY_TTL_SECONDS);

                if (result == null) {
                    // Key already exists — duplicate request
                    String existing = jedis.get(redisKey);
                    if ("PROCESSING".equals(existing)) {
                        return Response.status(Response.Status.CONFLICT)
                                .entity("{\"error\": \"Duplicate request: order is currently being processed.\"}")
                                .build();
                    }
                    // Already completed — return the stored order reference
                    return Response.status(Response.Status.CONFLICT)
                            .entity("{\"error\": \"Duplicate request: order already created.\", \"orderReference\": \"" + existing + "\"}")
                            .build();
                }
            } catch (Exception e) {
                LOG.warning("Redis unavailable for idempotency check, proceeding without: " + e.getMessage());
            }
        }

        SaleOrder order = orderService.createOrder(
                request.getCustomerId(),
                request.getSku(),
                request.getVariantCode(),
                request.getQuantity(),
                idempotencyKey
        );

        if (order == null) {
            // Clean up idempotency key on failure so retries can work
            if (idempotencyKey != null && !idempotencyKey.isEmpty()) {
                try (Jedis jedis = redisProvider.getPool().getResource()) {
                    jedis.del(IDEMPOTENCY_PREFIX + idempotencyKey);
                } catch (Exception e) {
                    LOG.warning("Failed to clean up idempotency key: " + e.getMessage());
                }
            }
            return Response.status(Response.Status.CONFLICT)
                    .entity("{\"error\": \"Order could not be created. Inventory may be insufficient.\"}")
                    .build();
        }

        // Update Redis with the completed order reference
        if (idempotencyKey != null && !idempotencyKey.isEmpty()) {
            try (Jedis jedis = redisProvider.getPool().getResource()) {
                jedis.setex(IDEMPOTENCY_PREFIX + idempotencyKey, IDEMPOTENCY_TTL_SECONDS,
                        order.getOrderReference());
            } catch (Exception e) {
                LOG.warning("Failed to update idempotency key with order reference: " + e.getMessage());
            }
        }

        return Response.status(Response.Status.CREATED).entity(order).build();
    }

    @GET
    @Path("/{orderReference}")
    public Response getOrder(@PathParam("orderReference") String orderReference) {
        SaleOrder order = orderService.findByReference(orderReference);

        if (order == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity("{\"error\": \"Order not found\"}")
                    .build();
        }

        return Response.ok(order).build();
    }
}
