package io.github.lowvisjacket.idempotency;

import io.github.lowvisjacket.idempotency.model.IdempotencyRecord;
import io.github.lowvisjacket.idempotency.store.IdempotencyStore;
import io.github.lowvisjacket.idempotency.store.RedisIdempotencyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The store fails while the response is saved. The handler has run and the client has its answer, so the save must
 * be retried until it lands; otherwise the claim expires with the lease and the next retry runs the handler again.
 * Until the save lands a retry gets {@code 409} (the claim is still {@code PENDING}); afterwards it gets the saved
 * response. Either way the handler runs once.
 */
@SpringBootTest(properties = {
        "idempotency.in-progress-lease=5s",
        "idempotency.circuit-breaker.enabled=false"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class, StoreOutageWhileSavingTests.FlakyStoreConfiguration.class})
class StoreOutageWhileSavingTests {

    private static final Duration LEASE = Duration.ofSeconds(5);
    /** Long enough that only a retry after the response was sent can save the record. */
    private static final Duration OUTAGE = Duration.ofMillis(1500);
    private static final String BODY = "{\"amount\":100,\"currency\":\"EUR\"}";

    @Autowired MockMvc mvc;
    @Autowired DoubleExecutionApi api;
    @Autowired FlakyStore store;
    @Autowired StringRedisTemplate redis;

    @BeforeEach
    void reset() {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
        api.reset();
        store.failNextComplete.set(false);
        store.failCompleteUntilNanos = 0;
    }

    private static MockHttpServletRequestBuilder payment(String key) {
        return post("/pay").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    /** One failed attempt: the inline retry saves the record before the client is answered. */
    @Test
    void aSaveThatFailsOnceIsRetriedAndTheRetryGetsTheSavedResponse() throws Exception {
        String key = UUID.randomUUID().toString();
        store.failNextComplete.set(true);

        assertEquals(201, mvc.perform(payment(key)).andReturn().getResponse().getStatus());
        MvcResult retry = mvc.perform(payment(key)).andReturn();

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertEquals(201, retry.getResponse().getStatus());
        assertEquals("paid-1", retry.getResponse().getContentAsString());
        assertEquals("true", retry.getResponse().getHeader("Idempotency-Replayed"));
    }

    /** An outage longer than the inline retries but shorter than the lease: a background retry saves the record. */
    @Test
    void aSaveThatFailsDuringAShortOutageIsRetriedUntilItLands() throws Exception {
        String key = UUID.randomUUID().toString();
        store.failCompleteUntilNanos = System.nanoTime() + OUTAGE.toNanos();

        MvcResult first = mvc.perform(payment(key)).andReturn();
        assertEquals(201, first.getResponse().getStatus(), "the first client still gets its answer");
        assertEquals("paid-1", first.getResponse().getContentAsString());

        MvcResult duringOutage = mvc.perform(payment(key)).andReturn();
        assertEquals(409, duringOutage.getResponse().getStatus(), "while the save is pending, a retry is in progress");

        // Retry like a client would until the answer is no longer "in progress"; stop a little after the lease.
        long deadline = System.nanoTime() + LEASE.plusSeconds(1).toNanos();
        MvcResult retry = duringOutage;
        while (retry.getResponse().getStatus() == 409 && System.nanoTime() - deadline < 0) {
            TimeUnit.MILLISECONDS.sleep(200);
            retry = mvc.perform(payment(key)).andReturn();
        }

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertEquals(201, retry.getResponse().getStatus());
        assertEquals("paid-1", retry.getResponse().getContentAsString(), "the retry gets the first answer back");
        assertEquals("true", retry.getResponse().getHeader("Idempotency-Replayed"));
    }

    /** The real Redis store, which can be told to fail the next {@code complete}, or every one for a while. */
    static class FlakyStore implements IdempotencyStore {

        final AtomicBoolean failNextComplete = new AtomicBoolean();
        /** Every {@code complete} fails until this {@link System#nanoTime()} (0: no outage). */
        volatile long failCompleteUntilNanos;
        private final IdempotencyStore delegate;

        FlakyStore(IdempotencyStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean claim(IdempotencyRecord record) {
            return delegate.claim(record);
        }

        @Override
        public Optional<IdempotencyRecord> find(String key) {
            return delegate.find(key);
        }

        @Override
        public boolean complete(IdempotencyRecord record) {
            if (failNextComplete.getAndSet(false)) {
                throw new IllegalStateException("injected: Redis went away while saving the response");
            }
            long until = failCompleteUntilNanos;
            if (until != 0 && System.nanoTime() - until < 0) {
                throw new IllegalStateException("injected: Redis is down while saving the response");
            }
            return delegate.complete(record);
        }

        @Override
        public boolean delete(String key) {
            return delegate.delete(key);
        }

        @Override
        public boolean delete(String key, String owner) {
            return delegate.delete(key, owner);
        }

        @Override
        public boolean extend(String key, String owner, Duration lease) {
            return delegate.extend(key, owner, lease);
        }

        @Override
        public boolean exists(String key) {
            return delegate.exists(key);
        }

        @Override
        public Optional<Duration> getRemainingTtl(String key) {
            return delegate.getRemainingTtl(key);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyStoreConfiguration {
        /** Defining an {@link IdempotencyStore} makes the library's own Redis store back off. */
        @Bean
        FlakyStore flakyStore(StringRedisTemplate redis) {
            return new FlakyStore(new RedisIdempotencyStore(redis));
        }
    }
}
