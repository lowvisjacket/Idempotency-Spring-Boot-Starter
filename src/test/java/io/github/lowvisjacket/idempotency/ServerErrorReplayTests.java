package io.github.lowvisjacket.idempotency;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The README's fix for "the handler failed after doing its work": {@code idempotency.on-server-error=replay}. With it
 * set, the handler must run once for one key and the retry must get the first 500 back.
 */
@SpringBootTest(properties = {
        "idempotency.on-server-error=replay",
        "idempotency.in-progress-lease=2s",
        "idempotency.circuit-breaker.enabled=false"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class})
class ServerErrorReplayTests {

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

    private static MockHttpServletRequestBuilder payment(String path, String key) {
        return post(path).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    /**
     * Known bug: the README says this setting saves 5xx responses, but a handler that <em>throws</em> (case 3 of
     * {@link DoubleExecutionTests}) never produces a response the filter can save, so the key is still released and
     * the retry runs the handler again. Fix: treat an escaped exception as a 500 under this policy, or say in the
     * README that the setting only covers 5xx responses the handler returns.
     */
    @Tag("known-bug")
    @Test
    void aHandlerThatThrowsRunsOnceAndTheRetryGetsTheSaved500() throws Exception {
        String key = UUID.randomUUID().toString();

        assertThrows(ServletException.class, () -> mvc.perform(payment("/pay/explode", key)));
        MvcResult retry = null;
        try {
            retry = mvc.perform(payment("/pay/explode", key)).andReturn();
        } catch (ServletException e) {
            // The handler ran again and threw again: the assertion below reports it.
        }

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertNotNull(retry);
        assertEquals(500, retry.getResponse().getStatus());
        assertEquals("true", retry.getResponse().getHeader("Idempotency-Replayed"));
    }

    /** The case the setting does cover: a 5xx the handler returns is saved and replayed. */
    @Test
    void aReturned500RunsOnceAndIsReplayed() throws Exception {
        String key = UUID.randomUUID().toString();

        MvcResult first = mvc.perform(payment("/pay/server-error", key)).andReturn();
        MvcResult retry = mvc.perform(payment("/pay/server-error", key)).andReturn();

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertEquals(500, first.getResponse().getStatus());
        assertEquals(500, retry.getResponse().getStatus());
        assertEquals("failed-1", retry.getResponse().getContentAsString());
        assertEquals("true", retry.getResponse().getHeader("Idempotency-Replayed"));
    }
}
