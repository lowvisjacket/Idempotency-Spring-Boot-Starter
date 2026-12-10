package io.github.lowvisjacket.idempotency.web;

import io.github.lowvisjacket.idempotency.config.IdempotencyDefaults;
import io.github.lowvisjacket.idempotency.model.IdempotencyRecord;
import io.github.lowvisjacket.idempotency.model.Status;
import io.github.lowvisjacket.idempotency.store.IdempotencyStore;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Finishes what the interceptor started: after the controller has run, saves its response (or removes the claim)
 * and then lets the client have the response.
 *
 * <p>The filter cannot know which endpoints are {@code @Idempotent} (that is only known once Spring has chosen the
 * controller), so it wraps <em>every</em> response in a {@link CapturingResponse}. That costs nothing for a request
 * that never claimed a key, because the wrapper only holds bytes after the interceptor calls
 * {@link CapturingResponse#startCapturing()}.
 *
 * <p>What happens after {@code chain.doFilter}, in this order:
 * <ol>
 *   <li><b>No claim.</b> If the request has no {@link io.github.lowvisjacket.idempotency.config.IdempotencyDefaults#CLAIM_ATTRIBUTE}
 *       (or the attribute is not an {@code IdempotencyRecord}), this request claimed nothing: release the response
 *       and make no store calls at all.</li>
 *   <li><b>Async.</b> If {@code request.isAsyncStarted()}, the real answer comes later and cannot be saved by this
 *       filter. The startup check refuses async return types, so this is a handler it could not recognise; the
 *       record is deleted (a warning is logged) instead of staying {@code PENDING} and locking the key out for the
 *       whole TTL.</li>
 *   <li><b>Decide.</b> The record is <b>deleted</b> so the client can retry when the response should not be
 *       replayed, and <b>completed</b> otherwise:
 *     <ul>
 *       <li>status 500 or above: delete (a failure is retried, not replayed), unless {@code replayServerErrors}
 *           is set, in which case it is treated like any other status;</li>
 *       <li>status 408, 425 or 429 ({@link IdempotencyDefaults#RETRY_LATER_STATUSES}): always delete, so a
 *           caller told to try again later is not told the same thing for the whole TTL;</li>
 *       <li>status 401, 403 or 407 ({@link IdempotencyDefaults#REFUSAL_STATUSES}): delete, so a refused caller is
 *           judged afresh on retry, unless {@code replayRefusals} is set, in which case it is treated like any other
 *           status (for a handler that may refuse after doing its work);</li>
 *       <li>the body went over {@link io.github.lowvisjacket.idempotency.config.IdempotencyDefaults#MAX_RESPONSE_SIZE_BYTES}
 *           (the response is still sent in full), or is not valid UTF-8 (the record stores text): it cannot be
 *           saved. With {@code blockUnreplayable} (set by default through
 *           {@code idempotency.on-unreplayable-response=block}) complete a record with no body and
 *           {@code replayable=false}, so a retry gets {@code 409 response-not-replayable} instead of running the
 *           handler again; otherwise delete;</li>
 *       <li>anything else, including 3xx and 4xx: complete. Build a <em>new</em> record with status
 *           {@code COMPLETED}, the key, fingerprint and TTL of the claimed one, the response status, and the body as
 *           UTF-8 text ({@code null} when the body is empty). The claimed record itself is not changed.</li>
 *     </ul></li>
 *   <li><b>Store failures.</b> The response has been produced, so the client must still get it, and a store failure
 *       never turns it into an error. A {@code false} from {@code complete} (the claim expired or another request now
 *       owns it) is not an error and is never retried. A {@link RuntimeException} from {@code complete} means the
 *       handler ran but nothing records that, so the save is retried, since otherwise the claim would expire and a
 *       retry would run the handler again:
 *     <ul>
 *       <li>first inline, a few times within a few hundred milliseconds ({@link #INLINE_RETRY_PAUSES_MS}), which
 *           covers a short blip while the client waits;</li>
 *       <li>then, if a retry scheduler was given, in the background with exponential backoff until the in-progress
 *           lease would have ended, so the client is not held. A retry meanwhile gets {@code 409}, and the saved
 *           response once a save lands. If no attempt succeeds, the claim expires and an error is logged.</li>
 *     </ul>
 *       A {@link RuntimeException} from {@code delete} is logged and swallowed: the {@code PENDING} record then stays
 *       until its lease ends, which frees the key just as the delete would have.</li>
 *   <li><b>Release.</b> Only <em>after</em> the store call (so the record is final before the client can retry),
 *       and even if that call failed, send the held response to the client.</li>
 * </ol>
 *
 * <p><b>If the controller fails</b> ({@code chain.doFilter} throws anything): if the request claimed a key, delete
 * it (a failed store call here must not hide the original exception), drop the held body without sending it, and
 * rethrow the original exception unchanged.
 *
 * <p>Stateless apart from its settings, so one instance serves all requests and threads. Background save retries
 * run on the scheduler passed in, which the caller owns and shuts down.
 *
 * @see CapturingResponse
 * @see IdempotencyInterceptor
 */
public class ResponseCaptureFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ResponseCaptureFilter.class);

    private final IdempotencyStore store;
    private final int maxResponseBytes;
    /** True: a finished response that cannot be saved leaves a "finished, not replayable" record instead of none. */
    private final boolean blockUnreplayable;
    /** True: a 5xx response is saved and replayed like any other. */
    private final boolean replayServerErrors;
    /** True: a 401, 403 or 407 is saved and replayed like any other status. */
    private final boolean replayRefusals;
    /** Runs background save retries; null: only the inline retries are made. */
    private final ScheduledExecutorService retryScheduler;
    /** How long a claim stays PENDING; background retries stop once it would have ended. Null with no scheduler. */
    private final Duration inProgressLease;

    /** Pauses before each inline attempt to save a response; the client waits for all of them, so keep them short. */
    private static final long[] INLINE_RETRY_PAUSES_MS = {0, 50, 200};
    /** Delay before the first background attempt; it doubles after each failure, up to the maximum. */
    private static final long FIRST_BACKGROUND_RETRY_MS = 500;
    private static final long MAX_BACKGROUND_RETRY_MS = 2000;

    /**
     * Uses {@link io.github.lowvisjacket.idempotency.config.IdempotencyDefaults#MAX_RESPONSE_SIZE_BYTES}.
     *
     * @param store where claimed records are completed or deleted
     * @throws NullPointerException if {@code store} is null
     */
    public ResponseCaptureFilter(IdempotencyStore store) {
        this(store, IdempotencyDefaults.MAX_RESPONSE_SIZE_BYTES);
    }

    /**
     * Uses the same policies as the property defaults: a response that cannot be saved blocks its key
     * ({@code on-unreplayable-response=block}), and a 5xx releases it ({@code on-server-error=release}).
     *
     * @param store            where claimed records are completed or deleted
     * @param maxResponseBytes the most body bytes to hold per response (smaller values are handy in tests)
     * @throws NullPointerException     if {@code store} is null
     * @throws IllegalArgumentException if {@code maxResponseBytes} is negative
     */
    public ResponseCaptureFilter(IdempotencyStore store, int maxResponseBytes) {
        this(store, maxResponseBytes, true, false);
    }

    /**
     * Without background retries: a failed save is only retried inline.
     *
     * @param blockUnreplayable  keep a non-replayable record when the response is too large or not text, so a retry
     *                           is refused instead of running the handler again
     * @param replayServerErrors save and replay 5xx responses instead of releasing the key
     * @throws NullPointerException     if {@code store} is null
     * @throws IllegalArgumentException if {@code maxResponseBytes} is negative
     */
    public ResponseCaptureFilter(IdempotencyStore store, int maxResponseBytes, boolean blockUnreplayable,
                                 boolean replayServerErrors) {
        this(store, maxResponseBytes, blockUnreplayable, replayServerErrors, false, null, null);
    }

    /**
     * @param blockUnreplayable  keep a non-replayable record when the response is too large or not text, so a retry
     *                           is refused instead of running the handler again
     * @param replayServerErrors save and replay 5xx responses instead of releasing the key
     * @param replayRefusals     save and replay 401, 403 and 407 responses instead of releasing the key (408, 425
     *                           and 429 are always released)
     * @param retryScheduler     where a save that failed inline is retried in the background, or null for none; the
     *                           caller owns it and shuts it down
     * @param inProgressLease    how long a claim stays {@code PENDING}; background retries stop once it would have
     *                           ended. Required when {@code retryScheduler} is given
     * @throws NullPointerException     if {@code store} is null, or {@code retryScheduler} is given without a lease
     * @throws IllegalArgumentException if {@code maxResponseBytes} is negative or the lease is not positive
     */
    public ResponseCaptureFilter(IdempotencyStore store, int maxResponseBytes, boolean blockUnreplayable,
                                 boolean replayServerErrors, boolean replayRefusals,
                                 ScheduledExecutorService retryScheduler, Duration inProgressLease) {
        if (retryScheduler != null) {
            Objects.requireNonNull(inProgressLease, "inProgressLease");
            if (inProgressLease.isZero() || inProgressLease.isNegative()) {
                throw new IllegalArgumentException("inProgressLease must be longer than zero");
            }
        }
        this.retryScheduler = retryScheduler;
        this.inProgressLease = inProgressLease;
        this.blockUnreplayable = blockUnreplayable;
        this.replayServerErrors = replayServerErrors;
        this.replayRefusals = replayRefusals;
        this.store = Objects.requireNonNull(store, "store");
        if (maxResponseBytes < 0) {
            throw new IllegalArgumentException("maxResponseBytes must not be negative");
        }
        this.maxResponseBytes = maxResponseBytes;
    }

    /**
     * Runs the steps in the class description.
     *
     * @throws ServletException whatever the rest of the chain throws is rethrown as it is
     * @throws IOException      whatever the rest of the chain throws is rethrown as it is
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        CapturingResponse wrapper = new CapturingResponse(response, maxResponseBytes);

        try {
            try {
                chain.doFilter(request, wrapper);
            } finally {
                // The handler is done (or failed, or went async): stop extending the claim before it is settled.
                LeaseHeartbeat.stop(request);
            }
        } catch (IOException | ServletException | RuntimeException | Error e) {
            IdempotencyRecord claim = claimOf(request);
            if (claim == null) throw e;
            if (replayServerErrors) {
                IdempotencyRecord record = new IdempotencyRecord(
                        claim.getKey(),
                        claim.getFingerprint(),
                        null,
                       null,
                        500,
                        claim.getTtl()
                );
                record.setStatus(Status.COMPLETED);
                record.setReplayable(true);
                record.setOwner(claim.getOwner());
                try {
                    store.complete(record);
                } catch (Exception ex) {
                    log.warn(ex.getMessage(), ex);
                }
            } else {
                deleteQuietly(claim);
            }
            throw e;
        }

        IdempotencyRecord claim = claimOf(request);
        if (claim != null && request.isAsyncStarted()) {
            // A handler the startup check could not recognize (it is declared to return Object, or starts async by
            // itself) completes later, outside this filter, so the response can never be saved. Leaving the record
            // PENDING would lock the key out until its lease ends; release it instead and say so.
            log.warn("An @Idempotent handler started asynchronous processing, which is not supported; the idempotency "
                    + "key is released and this endpoint is not protected against retries");
            deleteQuietly(claim);
            wrapper.release();
            return;
        }
        if (claim == null) {
            wrapper.release();
            return;
        }

        try {
            settle(claim, wrapper);
        } finally {
            wrapper.release();
        }
    }

    /** Completes the claim when the response can be replayed, deletes it otherwise. Never throws for store errors. */
    private void settle(IdempotencyRecord claim, CapturingResponse wrapper) {
        int status = wrapper.getStatus();
        boolean released = IdempotencyDefaults.RETRY_LATER_STATUSES.contains(status)
                || (IdempotencyDefaults.REFUSAL_STATUSES.contains(status) && !replayRefusals)
                || (status >= 500 && !replayServerErrors);

        String contentType = wrapper.getContentType();
        String body = null;
        boolean replayable = !released && !wrapper.isOverflowed() && wrapper.isCapturing();
        if (replayable) {
            byte[] bytes = wrapper.getCapturedBody();
            if (bytes.length > 0) {
                body = decodeUtf8(bytes);
                replayable = body != null && replayableAs(contentType, bytes);
            }
        }

        try {
            if (!released && (replayable || blockUnreplayable)) {
                IdempotencyRecord done = new IdempotencyRecord(claim.getKey(), claim.getFingerprint(), contentType,
                        savedHeaders(wrapper), replayable ? body : null, status, claim.getTtl());
                done.setStatus(Status.COMPLETED);
                done.setOwner(claim.getOwner());
                done.setReplayable(replayable);
                if (!completeWithRetries(done)) {
                    retryInBackground(done);
                }
            } else {
                release(claim);
            }
        } catch (RuntimeException e) {
            log.warn("Could not settle idempotency record; it stays until its in-progress lease ends", e);
        }
    }

    /**
     * Tries to save {@code done}, pausing {@link #INLINE_RETRY_PAUSES_MS} before each attempt.
     *
     * @return true if the store answered (true: saved; false: the claim is gone, so retrying cannot help), false if
     *         every attempt threw or the thread was interrupted
     */
    private boolean completeWithRetries(IdempotencyRecord done) {
        RuntimeException last = null;
        for (long pause : INLINE_RETRY_PAUSES_MS) {
            if (pause > 0) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    // Usually a shutdown: stop waiting, and keep the flag so the caller can see it too.
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                store.complete(done);
                return true;
            } catch (RuntimeException e) {
                last = e;
            }
        }
        if (retryScheduler == null) {
            log.error("Could not save the response of a finished idempotent request; the claim stays until its "
                    + "in-progress lease ends, and a retry after that runs the handler again", last);
        } else {
            log.warn("Could not save the response of a finished idempotent request; retrying in the background", last);
        }
        return false;
    }

    /** Hands {@code done} to the retry scheduler, if there is one, to keep trying until the lease would have ended. */
    private void retryInBackground(IdempotencyRecord done) {
        if (retryScheduler == null) return;
        long deadline = System.nanoTime() + inProgressLease.toNanos();
        scheduleRetry(done, FIRST_BACKGROUND_RETRY_MS, deadline);
    }

    /**
     * Schedules one attempt to save {@code done} after {@code delayMs}. A failed attempt schedules the next one with
     * twice the delay (at most {@link #MAX_BACKGROUND_RETRY_MS}), unless that would start after {@code deadline}.
     * Runs on the scheduler's thread, so it must never throw.
     */
    private void scheduleRetry(IdempotencyRecord done, long delayMs, long deadline) {
        try {
            retryScheduler.schedule(() -> {
                try {
                    store.complete(done); // true or false: the store answered, so stop either way
                } catch (RuntimeException e) {
                    long next = Math.min(delayMs * 2, MAX_BACKGROUND_RETRY_MS);
                    if (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(next) - deadline < 0) {
                        scheduleRetry(done, next, deadline);
                    } else {
                        log.error("Gave up saving the response of a finished idempotent request; its claim expires "
                                + "with the in-progress lease, and a retry after that runs the handler again", e);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.error("Could not retry saving the response of a finished idempotent request (the application is "
                    + "shutting down); a retry after the in-progress lease runs the handler again", e);
        }
    }

    /**
     * The response headers to save with the record.
     *
     * <p>Steps:
     * <ol>
     *   <li>Make an empty {@code LinkedHashMap<String, List<String>>} (it keeps insertion order).</li>
     *   <li>Loop over {@link IdempotencyDefaults#REPLAYED_RESPONSE_HEADERS}, in that order. For each {@code name}:
     *     <ol type="a">
     *       <li>Call {@code response.getHeaders(name)}. It returns a {@code Collection<String>} with every value of
     *           that header, matches the name ignoring case (so a controller that wrote {@code location} is found),
     *           and returns an empty collection, never null, when the header is absent.</li>
     *       <li>If the collection is empty, skip to the next name.</li>
     *       <li>Otherwise {@code map.put(name, new ArrayList<>(values))}. Use {@code name} from the list, not
     *           anything from the response, so the stored spelling is always {@code Location}, {@code ETag}, ...
     *           Copy the values: the collection belongs to the response.</li>
     *     </ol></li>
     *   <li>Return the map. If nothing matched it is simply empty, never null.</li>
     * </ol>
     *
     * <p>Not your job here: filtering by status (the caller already decided this response is saved), touching
     * {@code Content-Type} (it has its own field), and changing or removing any header from the response (the client
     * must still receive all of them, including the ones not saved).
     *
     * @param response the response the controller wrote
     * @return name to values, in the order of the allow-list
     */
    private static Map<String, List<String>> savedHeaders(HttpServletResponse response) {
        LinkedHashMap<String, List<String>> linkedHashMap = new LinkedHashMap<>();
        for (String header : IdempotencyDefaults.REPLAYED_RESPONSE_HEADERS) {
            if (response.getHeaders(header).isEmpty()) continue;
            linkedHashMap.put(header, new ArrayList<>(response.getHeaders(header)));
        }
        return linkedHashMap;
    }

    /** Removes the claimed record, but only if this request still owns it. */
    private void release(IdempotencyRecord claim) {
        if (claim.getOwner() == null) {
            store.delete(claim.getKey());
        } else {
            store.delete(claim.getKey(), claim.getOwner());
        }
    }

    private void deleteQuietly(IdempotencyRecord claim) {
        try {
            release(claim);
        } catch (RuntimeException e) {
            log.warn("Could not delete idempotency record after a failed request", e);
        }
    }

    /** @return the claimed record, or null if this request claimed nothing (absent or wrong type) */
    private static IdempotencyRecord claimOf(HttpServletRequest request) {
        return request.getAttribute(IdempotencyDefaults.CLAIM_ATTRIBUTE) instanceof IdempotencyRecord record
                ? record : null;
    }

    /**
     * The body is saved as UTF-8 text and replayed as UTF-8 bytes together with the saved Content-Type. That is only
     * the same response if the Content-Type does not claim another charset. Plain ASCII is the same in every
     * charset, so only non-ASCII bytes need the check.
     *
     * @return true if replaying these bytes with this Content-Type gives the client what it first received
     */
    private static boolean replayableAs(String contentType, byte[] bytes) {
        boolean ascii = true;
        for (byte b : bytes) {
            if (b < 0) {
                ascii = false;
                break;
            }
        }
        return ascii || declaresUtf8OrNoCharset(contentType);
    }

    private static boolean declaresUtf8OrNoCharset(String contentType) {
        if (contentType == null) {
            return true;
        }
        try {
            Charset declared = MediaType.parseMediaType(contentType).getCharset();
            return declared == null || StandardCharsets.UTF_8.equals(declared);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** @return the text, or null if the bytes are not valid UTF-8 (strict: bad bytes are reported, not replaced) */
    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
