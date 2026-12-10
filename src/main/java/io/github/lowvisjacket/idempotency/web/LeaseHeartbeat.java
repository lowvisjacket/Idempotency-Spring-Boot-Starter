package io.github.lowvisjacket.idempotency.web;

import io.github.lowvisjacket.idempotency.store.IdempotencyStore;
import jakarta.servlet.ServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a {@code PENDING} claim alive while its handler runs, by extending its expiry every third of the in-progress
 * lease ({@link IdempotencyStore#extend}). Without it, a handler that runs longer than the lease loses its claim, and a
 * retry after that claims the key and runs the handler a second time while the first is still running. A process that
 * crashes stops beating, so its key still frees itself after one lease.
 *
 * <p>The interceptor starts a heartbeat when it wins a claim and keeps it on the request under {@link #ATTRIBUTE}; the
 * response filter (and, as a fallback, the interceptor's {@code afterCompletion}) stops it when the request ends.
 * Stopping is idempotent.
 *
 * <p>A beat that finds the claim gone, taken over or completed ({@code extend} returns false) stops the heartbeat. A
 * beat that fails (the store threw) is logged and the next beat tries again; it never throws, because an exception
 * would silently cancel every later beat.
 */
final class LeaseHeartbeat implements Runnable {

    /** Request attribute holding the running heartbeat. */
    static final String ATTRIBUTE = "io.github.lowvisjacket.idempotency.HEARTBEAT";

    private static final Logger log = LoggerFactory.getLogger(LeaseHeartbeat.class);

    private final IdempotencyStore store;
    private final String key;
    private final String owner;
    private final Duration lease;
    private volatile ScheduledFuture<?> future;

    private LeaseHeartbeat(IdempotencyStore store, String key, String owner, Duration lease) {
        this.store = store;
        this.key = key;
        this.owner = owner;
        this.lease = lease;
    }

    /**
     * Starts beating for the claim on {@code key} and keeps the heartbeat on the request. Does nothing without a
     * scheduler; a scheduler that refuses the task (the application is stopping) is logged, and the request goes on
     * without a heartbeat.
     */
    static void start(ScheduledExecutorService scheduler, IdempotencyStore store, ServletRequest request,
                      String key, String owner, Duration lease) {
        if (scheduler == null) return;
        LeaseHeartbeat heartbeat = new LeaseHeartbeat(store, key, owner, lease);
        long periodMs = Math.max(1, lease.toMillis() / 3);
        try {
            heartbeat.future = scheduler.scheduleAtFixedRate(heartbeat, periodMs, periodMs, TimeUnit.MILLISECONDS);
            request.setAttribute(ATTRIBUTE, heartbeat);
        } catch (RejectedExecutionException e) {
            log.warn("Could not start the in-progress lease heartbeat (the application is stopping); a handler that "
                    + "outlives the lease can run twice", e);
        }
    }

    /** Stops the request's heartbeat, if it has one. Safe to call more than once. */
    static void stop(ServletRequest request) {
        if (request.getAttribute(ATTRIBUTE) instanceof LeaseHeartbeat heartbeat) {
            heartbeat.cancel();
            request.removeAttribute(ATTRIBUTE);
        }
    }

    /** No more beats; one already running is allowed to finish (it cannot harm a completed record). */
    private void cancel() {
        ScheduledFuture<?> f = future;
        if (f != null) f.cancel(false);
    }

    @Override
    public void run() {
        try {
            if (!store.extend(key, owner, lease)) {
                cancel();
            }
        } catch (RuntimeException e) {
            log.warn("Could not extend the in-progress lease; trying again at the next beat", e);
        }
    }
}
