package io.github.lowvisjacket.idempotency;

import io.github.lowvisjacket.idempotency.annotation.Idempotent;
import io.github.lowvisjacket.idempotency.exception.RedisException;
import io.github.lowvisjacket.idempotency.fingerprint.Fingerprint;
import io.github.lowvisjacket.idempotency.fingerprint.RequestWrapper;
import io.github.lowvisjacket.idempotency.model.IdempotencyRecord;
import io.github.lowvisjacket.idempotency.model.Status;
import io.github.lowvisjacket.idempotency.store.CircuitBreakerIdempotencyStore;
import io.github.lowvisjacket.idempotency.web.CallerScope;
import io.github.lowvisjacket.idempotency.web.IdempotencyInterceptor;
import io.github.lowvisjacket.idempotency.web.ProblemResponseWriter;
import io.github.lowvisjacket.idempotency.web.ResponseCaptureFilter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The in-progress lease heartbeat (#13): while a handler runs, the interceptor extends its claim every third of the
 * lease, so a handler that outlives the lease keeps it. The heartbeat must stop when the request ends, however it
 * ends, and must stop on its own once the claim is gone; a failed beat must not stop it.
 *
 * <p>The lease here is 300 ms, so a beat comes every 100 ms.
 */
class LeaseHeartbeatTests {

    private static final Duration LEASE = Duration.ofMillis(300);

    @RestController
    static class Api {
        @Idempotent
        @PostMapping("/pay")
        String pay() {
            return "ok";
        }
    }

    private final IdempotencyInterceptorTests.FakeStore store = new IdempotencyInterceptorTests.FakeStore();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ResponseCaptureFilter filter = new ResponseCaptureFilter(store);

    @AfterEach
    void stopScheduler() {
        scheduler.shutdownNow();
    }

    private IdempotencyInterceptor interceptor(ScheduledExecutorService heartbeats) {
        return new IdempotencyInterceptor(store, new Fingerprint(), new ProblemResponseWriter(JsonMapper.builder().build()),
                new CallerScope(), 65536, LEASE, heartbeats);
    }

    private static HttpServletRequest payment() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay");
        request.addHeader("Idempotency-Key", "k1");
        request.setContent("{\"amount\":5}".getBytes(StandardCharsets.UTF_8));
        return new RequestWrapper(request);
    }

    private static HandlerMethod handler() throws NoSuchMethodException {
        return new HandlerMethod(new Api(), Api.class.getDeclaredMethod("pay"));
    }

    /** A chain that does what Spring MVC would: the interceptor claims, then the "handler" runs for {@code runMs}. */
    private static FilterChain handlerRunningFor(IdempotencyInterceptor interceptor, long runMs) {
        return (request, response) -> {
            try {
                assertTrue(interceptor.preHandle((HttpServletRequest) request, (HttpServletResponse) response, handler()));
                TimeUnit.MILLISECONDS.sleep(runMs);
            } catch (ServletException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            response.getOutputStream().write("done".getBytes(StandardCharsets.UTF_8));
        };
    }

    private int extensionsAfterWaiting(long ms) throws InterruptedException {
        TimeUnit.MILLISECONDS.sleep(ms);
        return store.extensions.get();
    }

    @Test
    void theLeaseIsExtendedWhileTheHandlerRuns() throws Exception {
        filter.doFilter(payment(), new MockHttpServletResponse(), handlerRunningFor(interceptor(scheduler), 550));

        assertTrue(store.extensions.get() >= 3, "a handler running for ~5 beats was extended only "
                + store.extensions.get() + " times");
        assertEquals(Status.COMPLETED, store.data.values().iterator().next().getStatus());
    }

    @Test
    void theHeartbeatStopsWhenTheRequestEnds() throws Exception {
        filter.doFilter(payment(), new MockHttpServletResponse(), handlerRunningFor(interceptor(scheduler), 250));
        int atTheEnd = store.extensions.get();

        assertEquals(atTheEnd, extensionsAfterWaiting(400), "no beat may come after the request has ended");
    }

    @Test
    void theHeartbeatStopsWhenTheHandlerThrows() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(scheduler);
        FilterChain failing = (request, response) -> {
            handlerRunningFor(interceptor, 250).doFilter(request, response);
            throw new IllegalStateException("charged the card, then failed");
        };

        assertThrows(IllegalStateException.class, () -> filter.doFilter(payment(), new MockHttpServletResponse(), failing));
        int atTheEnd = store.extensions.get();

        assertTrue(atTheEnd >= 1, "the handler ran for more than one beat");
        assertEquals(atTheEnd, extensionsAfterWaiting(400), "no beat may come after the request has failed");
    }

    @Test
    void theInterceptorStopsTheHeartbeatWhenThereIsNoFilter() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(scheduler);
        HttpServletRequest request = payment();
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, handler()));
        assertTrue(extensionsAfterWaiting(250) >= 1);
        interceptor.afterCompletion(request, response, handler(), null);
        int atTheEnd = store.extensions.get();

        assertEquals(atTheEnd, extensionsAfterWaiting(400));
    }

    @Test
    void aClaimThatIsGoneStopsTheHeartbeatOnItsOwn() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(scheduler);
        HttpServletRequest request = payment();
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), handler()));
        store.data.clear(); // expired, or taken over: extend now answers false

        assertEquals(1, extensionsAfterWaiting(450), "after the first false, there is nothing left to extend");
        interceptor.afterCompletion(request, new MockHttpServletResponse(), handler(), null);
    }

    @Test
    void aBeatThatFailsDoesNotStopTheHeartbeat() throws Exception {
        store.extendFailure = new RedisException("connection refused to 10.0.0.5:6379");

        filter.doFilter(payment(), new MockHttpServletResponse(), handlerRunningFor(interceptor(scheduler), 550));

        assertTrue(store.extensions.get() >= 3, "a failed beat must be retried at the next one, but there were only "
                + store.extensions.get());
    }

    @Test
    void withoutASchedulerThereIsNoHeartbeat() throws Exception {
        filter.doFilter(payment(), new MockHttpServletResponse(), handlerRunningFor(interceptor(null), 350));

        assertEquals(0, store.extensions.get());
    }

    @Test
    void theCircuitBreakerPassesExtendThroughToTheStore() {
        IdempotencyRecord claim = new IdempotencyRecord("k", "fp", null, null, 0, LEASE);
        claim.setOwner("owner-1");
        assertTrue(store.claim(claim));
        CircuitBreakerIdempotencyStore guarded = new CircuitBreakerIdempotencyStore(store, CircuitBreaker.ofDefaults("t"));

        assertTrue(guarded.extend("k", "owner-1", LEASE), "the default 'not supported' would stop every heartbeat");
        assertEquals(1, store.extensions.get());
    }
}
