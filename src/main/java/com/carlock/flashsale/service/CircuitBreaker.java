package com.carlock.flashsale.service;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Manual circuit breaker implementation using Java concurrency primitives.
 *
 * States:
 *   CLOSED   — requests flow through normally; failures are counted
 *   OPEN     — requests are rejected immediately; fallback is used
 *   HALF_OPEN — one probe request is allowed through to test recovery
 *
 * Transitions:
 *   CLOSED → OPEN       when consecutive failures reach the threshold
 *   OPEN → HALF_OPEN    when the cooldown period expires
 *   HALF_OPEN → CLOSED  when the probe request succeeds
 *   HALF_OPEN → OPEN    when the probe request fails
 */
public class CircuitBreaker {

    private static final Logger LOG = Logger.getLogger(CircuitBreaker.class.getName());

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long cooldownMillis;

    private volatile State state = State.CLOSED;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong openedAt = new AtomicLong(0);
    private final AtomicBoolean halfOpenProbeInFlight = new AtomicBoolean(false);

    public CircuitBreaker(int failureThreshold, long cooldownMillis) {
        this.failureThreshold = failureThreshold;
        this.cooldownMillis = cooldownMillis;
    }

    /**
     * Returns the current effective state, taking into account
     * whether the cooldown has elapsed for an OPEN circuit.
     */
    public State getState() {
        if (state == State.OPEN) {
            long elapsed = System.currentTimeMillis() - openedAt.get();
            if (elapsed >= cooldownMillis) {
                return State.HALF_OPEN;
            }
        }
        return state;
    }

    /**
     * Checks whether a request should be allowed through.
     * In HALF_OPEN state, only one probe request is permitted.
     */
    public boolean allowRequest() {
        State current = getState();
        if (current == State.CLOSED) {
            return true;
        }
        if (current == State.HALF_OPEN) {
            // Only allow one probe request through at a time
            return halfOpenProbeInFlight.compareAndSet(false, true);
        }
        // OPEN — reject
        return false;
    }

    /**
     * Record a successful call. Resets the failure count and
     * closes the circuit.
     */
    public void recordSuccess() {
        consecutiveFailures.set(0);
        halfOpenProbeInFlight.set(false);
        if (state != State.CLOSED) {
            LOG.info("Circuit breaker transitioning to CLOSED after successful probe.");
            state = State.CLOSED;
        }
    }

    /**
     * Record a failed call. Increments the failure counter and
     * opens the circuit if the threshold is reached.
     */
    public void recordFailure() {
        halfOpenProbeInFlight.set(false);
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= failureThreshold && state != State.OPEN) {
            LOG.warning("Circuit breaker OPEN after " + failures + " consecutive failures.");
            state = State.OPEN;
            openedAt.set(System.currentTimeMillis());
        }
    }
}
