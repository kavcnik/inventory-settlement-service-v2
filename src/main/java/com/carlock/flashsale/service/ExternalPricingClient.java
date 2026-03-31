package com.carlock.flashsale.service;

import javax.ejb.Stateless;
import javax.ws.rs.client.Client;
import javax.ws.rs.client.ClientBuilder;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.math.BigDecimal;
import java.util.logging.Level;
import java.util.logging.Logger;

@Stateless
public class ExternalPricingClient {
    private static final Logger LOG = Logger.getLogger(ExternalPricingClient.class.getName());

    private static final String PRICING_SERVICE_URL =
            System.getProperty("pricing.service.url", "http://pricing-service.internal:8080/api/v1/tax-rate");

    /** 5 consecutive failures → OPEN for 30 seconds */
    private static final CircuitBreaker circuitBreaker = new CircuitBreaker(5, 30_000L);

    public BigDecimal fetchTaxRate(String productCategory, String shippingState) {
        if (!circuitBreaker.allowRequest()) {
            LOG.info("Circuit breaker OPEN — returning fallback tax rate for state " + shippingState);
            return getDefaultTaxRate(shippingState);
        }

        String url = PRICING_SERVICE_URL + "?category=" + productCategory
                + "&state=" + shippingState;

        LOG.info("Fetching tax rate from external service: " + url);

        // JAX-RS 2.0 does not have connectTimeout/readTimeout on ClientBuilder.
        // Use RESTEasy/container-specific properties for timeouts.
        Client httpClient = ClientBuilder.newBuilder()
                .property("javax.ws.rs.client.connect.timeout", 2000)
                .property("javax.ws.rs.client.read.timeout", 2000)
                .build();

        try {
            Response response = httpClient.target(url)
                    .request(MediaType.APPLICATION_JSON)
                    .get();

            if (response.getStatus() == 200) {
                String body = response.readEntity(String.class);
                String rateStr = body.replaceAll(".*\"taxRate\"\\s*:\\s*", "")
                        .replaceAll("[^0-9.].*", "");
                BigDecimal rate = new BigDecimal(rateStr);
                circuitBreaker.recordSuccess();
                return rate;
            } else {
                LOG.warning("External pricing service returned HTTP " + response.getStatus());
                circuitBreaker.recordFailure();
                return getDefaultTaxRate(shippingState);
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Failed to fetch tax rate, using fallback", e);
            circuitBreaker.recordFailure();
            return getDefaultTaxRate(shippingState);
        } finally {
            httpClient.close();
        }
    }

    public BigDecimal getDefaultTaxRate(String shippingState) {
        switch (shippingState) {
            case "CA": return new BigDecimal("0.0725");
            case "TX": return new BigDecimal("0.0625");
            case "NY": return new BigDecimal("0.0800");
            case "FL": return new BigDecimal("0.0600");
            default:   return new BigDecimal("0.0825");
        }
    }
}
