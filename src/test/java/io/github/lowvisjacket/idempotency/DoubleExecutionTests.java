package io.github.lowvisjacket.idempotency;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The rule that matters to a client: <b>for one key, the handler runs at most once, however the client retries.</b>
 *
 * <p>Each test sends a first request, does one "bad thing", sends the retry with the same key and the same body, and
 * asserts that the handler ran once. Today every one of these runs the handler twice, either because of a bug or
 * because of a documented limitation, so the whole class is tagged {@code known-bug}: a normal {@code ./mvnw test}
 * skips it, and {@code ./mvnw test -Pknown-bugs} runs only it. When a case is fixed, its test starts passing; move it
 * out of this class then.
 */
@Tag("known-bug")
@SpringBootTest(properties = "idempotency.in-progress-lease=2s")
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class})
class DoubleExecutionTests {

    static final Duration LEASE = Duration.ofSeconds(2);
    private static final String HEADER = "Idempotency-Key";
    private static final String BODY = "{\"amount\":100,\"currency\":\"EUR\"}";

    @Autowired MockMvc mvc;
    @Autowired DoubleExecutionApi api;
    @Autowired StringRedisTemplate redis;

    @BeforeEach
    void reset() {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
        api.reset();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static MockHttpServletRequestBuilder payment(String path, String key) {
        return post(path).header(HEADER, key).contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    private MvcResult send(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn();
    }

    private void assertRanOnce() {
        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
    }

    /**
     * Bug. The caller has no servlet principal, so it is identified by its {@code Authorization} header; a client
     * that refreshes its token between retries lands in a different scope and runs the handler again. (A change of
     * the scheme's case alone is the same caller; {@link CallerIdentityTests} covers that.) The library cannot fix
     * this safely by decoding the token, since it has not verified it. Fix: the application sets the servlet
     * principal or supplies a {@code CallerScope} that returns a stable user id.
     */
    @Test
    void aRefreshedAuthTokenDoesNotRunTheHandlerAgain() throws Exception {
        String key = newKey();

        assertEquals(201, send(payment("/pay", key).header("Authorization", "Bearer user-v1")).getResponse().getStatus());
        send(payment("/pay", key).header("Authorization", "Bearer user-v2"));

        assertRanOnce();
    }

    /**
     * Documented limitation ("When a response is not saved"). The handler did its work and then threw; the key is
     * released, so the retry runs it again, and {@code idempotency.on-server-error=replay} does not cover thrown
     * exceptions. Fix: let the replay policy also save a 500 for an exception, or offer a "block" policy for it.
     */
    @Test
    void aHandlerThatThrowsAfterDoingItsWorkDoesNotRunAgain() {
        String key = newKey();

        assertThrows(ServletException.class, () -> mvc.perform(payment("/pay/explode", key)));
        assertThrows(ServletException.class, () -> mvc.perform(payment("/pay/explode", key)));

        assertRanOnce();
    }

    /**
     * Documented limitation, with no setting to change it. 401, 403, 407, 408, 425 and 429 are never saved, so a
     * handler that did work and then returned one of them runs again on the retry. Fix: a policy (like
     * {@code on-unreplayable-response=block}) for these statuses, or only skip saving when the handler did not run.
     */
    @ParameterizedTest(name = "status {0}")
    @ValueSource(ints = {429, 401, 403, 407, 408, 425})
    void aRefusalStatusReturnedAfterDoingTheWorkDoesNotRunAgain(int status) throws Exception {
        String key = newKey();

        assertEquals(status, send(payment("/pay/status/" + status, key)).getResponse().getStatus());
        send(payment("/pay/status/" + status, key));

        assertRanOnce();
    }

    /**
     * Documented limitation ("If the in-progress lease ends while the first request is still running"). While the
     * lease holds, a retry gets 409; once it has passed, a retry claims the key and runs the handler a second time.
     * Fix: renew the lease while the handler runs (a heartbeat), so it only expires when the process is gone.
     */
    @Test
    void aHandlerThatOutlivesTheLeaseDoesNotRunAgain() throws Exception {
        String key = newKey();
        api.slowMillis = LEASE.toMillis() + 1000;

        CompletableFuture<MvcResult> first = CompletableFuture.supplyAsync(() -> sendUnchecked(payment("/pay/slow", key)));
        assertTrue(api.slowStarted.await(10, TimeUnit.SECONDS), "the first request never reached the handler");
        long started = System.nanoTime();

        TimeUnit.MILLISECONDS.sleep(500);
        assertEquals(409, send(payment("/pay/slow", key)).getResponse().getStatus(),
                "while the lease holds, a retry must be refused as in progress");

        long untilLeasePassed = LEASE.toMillis() + 500 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (untilLeasePassed > 0) TimeUnit.MILLISECONDS.sleep(untilLeasePassed);
        CompletableFuture<MvcResult> second = CompletableFuture.supplyAsync(() -> sendUnchecked(payment("/pay/slow", key)));

        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);
        assertRanOnce();
    }

    private MvcResult sendUnchecked(MockHttpServletRequestBuilder request) {
        try {
            return send(request);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
