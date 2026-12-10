package io.github.lowvisjacket.idempotency;

import io.github.lowvisjacket.idempotency.annotation.Idempotent;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test controller for the "at most once per key" rule. Every handler increments {@link #runs} before it does anything
 * else, so {@code runs} counts how often the work actually started, whatever the handler does afterwards.
 */
@RestController
public class DoubleExecutionApi {

    /** How often any handler of this controller started. */
    final AtomicInteger runs = new AtomicInteger();

    /** Counted down when the slow handler has started (and incremented {@link #runs}). */
    volatile CountDownLatch slowStarted = new CountDownLatch(1);

    /** How long the slow handler sleeps after it has started. */
    volatile long slowMillis = 0;

    void reset() {
        runs.set(0);
        slowStarted = new CountDownLatch(1);
        slowMillis = 0;
    }

    @Idempotent
    @PostMapping("/pay")
    public ResponseEntity<String> pay(@RequestBody String body) {
        int n = runs.incrementAndGet();
        return ResponseEntity.status(201).body("paid-" + n);
    }

    @Idempotent
    @PostMapping("/pay/explode")
    public ResponseEntity<String> explode(@RequestBody String body) {
        runs.incrementAndGet();
        throw new IllegalStateException("charged the card, then failed");
    }

    @Idempotent
    @PostMapping("/pay/server-error")
    public ResponseEntity<String> serverError(@RequestBody String body) {
        int n = runs.incrementAndGet();
        return ResponseEntity.status(500).body("failed-" + n);
    }

    @Idempotent
    @PostMapping("/pay/status/{code}")
    public ResponseEntity<String> status(@PathVariable int code, @RequestBody String body) {
        int n = runs.incrementAndGet();
        return ResponseEntity.status(code).body("status-" + code + "-" + n);
    }

    @Idempotent
    @PostMapping("/pay/large")
    public ResponseEntity<String> large(@RequestBody String body) {
        int n = runs.incrementAndGet();
        return ResponseEntity.status(201).body("receipt-" + n + "-" + "x".repeat(1000));
    }

    @Idempotent
    @PostMapping("/pay/slow")
    public ResponseEntity<String> slow(@RequestBody String body) throws InterruptedException {
        int n = runs.incrementAndGet();
        slowStarted.countDown();
        TimeUnit.MILLISECONDS.sleep(slowMillis);
        return ResponseEntity.status(201).body("paid-slowly-" + n);
    }
}
