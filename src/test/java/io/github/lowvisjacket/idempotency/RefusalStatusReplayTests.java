package io.github.lowvisjacket.idempotency;

import org.junit.jupiter.api.BeforeEach;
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

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * {@code idempotency.on-refusal-status=replay}: a handler that did its work and then answered 401, 403 or 407 runs
 * once, and the retry gets that answer back. 408, 425 and 429 mean "try again later", so they are released even
 * with this setting, and the retry runs the handler again.
 *
 * <p>The default ({@code release}) releases all six; {@code ResponseCaptureFilterTests} covers that.
 */
@SpringBootTest(properties = {
        "idempotency.on-refusal-status=replay",
        "idempotency.in-progress-lease=2s",
        "idempotency.circuit-breaker.enabled=false"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, DoubleExecutionApi.class})
class RefusalStatusReplayTests {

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

    private static MockHttpServletRequestBuilder payment(int status, String key) {
        return post("/pay/status/" + status).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    @ParameterizedTest(name = "status {0}")
    @ValueSource(ints = {401, 403, 407})
    void aRefusalAfterDoingTheWorkRunsOnceAndIsReplayed(int status) throws Exception {
        String key = UUID.randomUUID().toString();

        MvcResult first = mvc.perform(payment(status, key)).andReturn();
        MvcResult retry = mvc.perform(payment(status, key)).andReturn();

        assertEquals(1, api.runs.get(), "runs: the handler must run at most once for one idempotency key");
        assertEquals(status, first.getResponse().getStatus());
        assertEquals(status, retry.getResponse().getStatus());
        assertEquals("status-" + status + "-1", retry.getResponse().getContentAsString());
        assertEquals("true", retry.getResponse().getHeader("Idempotency-Replayed"));
    }

    @ParameterizedTest(name = "status {0}")
    @ValueSource(ints = {408, 425, 429})
    void tryAgainLaterIsReleasedEvenWithReplaySoTheRetryRunsAgain(int status) throws Exception {
        String key = UUID.randomUUID().toString();

        mvc.perform(payment(status, key)).andReturn();
        MvcResult retry = mvc.perform(payment(status, key)).andReturn();

        assertEquals(2, api.runs.get(), "runs: 'try again later' is never saved, so the retry is judged afresh");
        assertEquals("status-" + status + "-2", retry.getResponse().getContentAsString());
        assertNull(retry.getResponse().getHeader("Idempotency-Replayed"));
    }
}
