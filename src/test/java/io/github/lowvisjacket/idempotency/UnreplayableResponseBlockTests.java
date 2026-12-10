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
 * A response too large to save, with the default {@code idempotency.on-unreplayable-response=block}: the handler
 * must run once for one key and the retry must be refused with {@code 409 response-not-replayable}. The property is
 * deliberately not set here, so this also pins down the default. {@link UnreplayableResponseReleaseTests} covers the
 * {@code release} opt-out.
 */
@SpringBootTest(properties = {
        "idempotency.max-response-body-bytes=200",
        "idempotency.in-progress-lease=2s",
        "idempotency.circuit-breaker.enabled=false"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class})
class UnreplayableResponseBlockTests {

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
    void aResponseLargerThanTheCapRunsOnceAndTheRetryIsRefused() throws Exception {
        String key = UUID.randomUUID().toString();

        MvcResult first = mvc.perform(payment(key)).andReturn();
        MvcResult retry = mvc.perform(payment(key)).andReturn();

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertEquals(201, first.getResponse().getStatus());
        assertTrue(first.getResponse().getContentAsString().length() > 200, "the first client still gets everything");
        assertEquals(409, retry.getResponse().getStatus());
        assertTrue(retry.getResponse().getContentAsString().contains("\"urn:idempotency:response-not-replayable\""),
                retry.getResponse().getContentAsString());
    }
}
