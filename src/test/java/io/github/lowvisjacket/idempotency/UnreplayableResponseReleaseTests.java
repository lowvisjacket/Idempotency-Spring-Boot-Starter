package io.github.lowvisjacket.idempotency;

import org.junit.jupiter.api.BeforeEach;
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
 * The opt-out {@code idempotency.on-unreplayable-response=release}: a response too large to save releases the key,
 * so the retry runs the handler again and gets a fresh, complete answer. This is the behaviour before 0.2.0, kept
 * for applications where running twice is harmless.
 */
@SpringBootTest(properties = {
        "idempotency.on-unreplayable-response=release",
        "idempotency.max-response-body-bytes=200",
        "idempotency.in-progress-lease=2s",
        "idempotency.circuit-breaker.enabled=false"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class})
class UnreplayableResponseReleaseTests {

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

    private static MockHttpServletRequestBuilder payment(String key) {
        return post("/pay/large").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    @Test
    void aResponseLargerThanTheCapReleasesTheKeySoTheRetryRunsAgain() throws Exception {
        String key = UUID.randomUUID().toString();

        MvcResult first = mvc.perform(payment(key)).andReturn();
        MvcResult retry = mvc.perform(payment(key)).andReturn();

        assertEquals(2, api.runs.get(), "runs: with release, the retry runs the handler again");
        assertEquals(201, first.getResponse().getStatus());
        assertEquals(201, retry.getResponse().getStatus());
        assertTrue(retry.getResponse().getContentAsString().startsWith("receipt-2-"), "the retry gets a fresh answer");
        assertNull(retry.getResponse().getHeader("Idempotency-Replayed"));
    }
}
