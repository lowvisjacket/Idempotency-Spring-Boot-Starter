package io.github.lowvisjacket.idempotency;

import io.github.lowvisjacket.idempotency.annotation.Idempotent;
import io.github.lowvisjacket.idempotency.fingerprint.Fingerprint;
import io.github.lowvisjacket.idempotency.fingerprint.RequestWrapper;
import io.github.lowvisjacket.idempotency.web.CallerScope;
import io.github.lowvisjacket.idempotency.web.IdempotencyInterceptor;
import io.github.lowvisjacket.idempotency.web.ProblemResponseWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F11 to F14: who a request belongs to. Everything beyond the servlet principal used to be invisible, so users
 * authenticated by header, tenants and applications sharing one Redis, and anonymous callers all shared records.
 */
class CallerIdentityTests {

    @RestController
    static class Api {
        @Idempotent
        @PostMapping("/pay")
        String pay() {
            return "ok";
        }
    }

    private final IdempotencyInterceptorTests.FakeStore store = new IdempotencyInterceptorTests.FakeStore();

    private IdempotencyInterceptor interceptor(CallerScope scope) {
        return new IdempotencyInterceptor(store, new Fingerprint(), new ProblemResponseWriter(JsonMapper.builder().build()), scope);
    }

    private MockHttpServletRequest post(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay");
        request.addHeader("Idempotency-Key", "k1");
        request.setContent("{\"amount\":5}".getBytes(StandardCharsets.UTF_8));
        if (authorization != null) request.addHeader("Authorization", authorization);
        return request;
    }

    private boolean run(IdempotencyInterceptor interceptor, MockHttpServletRequest request, MockHttpServletResponse response) throws Exception {
        HandlerMethod handler = new HandlerMethod(new Api(), Api.class.getDeclaredMethod("pay"));
        return interceptor.preHandle(new RequestWrapper(request), response, handler);
    }

    @Test
    void F11_twoUsersAuthenticatedByAnAuthorizationHeaderDoNotShareRecords() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope());

        assertTrue(run(interceptor, post("Bearer token-of-alice"), new MockHttpServletResponse()));
        MockHttpServletResponse bob = new MockHttpServletResponse();
        boolean bobRuns = run(interceptor, post("Bearer token-of-bob"), bob);

        assertTrue(bobRuns, "bob must get a record of his own, not alice's: " + bob.getContentAsString());
        assertEquals(2, store.data.size());
    }

    @Test
    void F11_theSameBearerTokenStillFindsItsOwnRecord() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope());

        assertTrue(run(interceptor, post("Bearer token-of-alice"), new MockHttpServletResponse()));
        MockHttpServletResponse retry = new MockHttpServletResponse();

        assertFalse(run(interceptor, post("Bearer token-of-alice"), retry));
        assertEquals(409, retry.getStatus());
        assertEquals(1, store.data.size());
    }

    /** The stored key the default {@link CallerScope} builds for key {@code k1} and this Authorization header. */
    private static String storedKeyFor(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay");
        request.addHeader("Authorization", authorization);
        return new CallerScope().storedKey(request, "k1");
    }

    /**
     * RFC 9110 section 11.1: the auth scheme is case-insensitive, and a client may change its case (or the spacing
     * around it) between retries. Those are the same caller, so they must land on the same record.
     */
    @ParameterizedTest(name = "\"{0}\" is the same caller as \"Bearer token-of-alice\"")
    @ValueSource(strings = {"bearer token-of-alice", "BEARER token-of-alice", "bEaReR token-of-alice",
            "Bearer   token-of-alice", "  Bearer token-of-alice", "Bearer token-of-alice  "})
    void theSchemesCaseAndSurroundingSpacesDoNotChangeTheCaller(String authorization) {
        assertEquals(storedKeyFor("Bearer token-of-alice"), storedKeyFor(authorization));
    }

    /**
     * Credentials are case-sensitive: {@code abc} and {@code ABC} are different tokens, and Basic credentials are
     * Base64, where case is part of the value. Folding their case would put two different callers in one scope, and
     * one could be replayed the other's saved response.
     */
    @ParameterizedTest(name = "\"{0}\" and \"{1}\" are different callers")
    @CsvSource(delimiter = '|', value = {
            "Bearer abc            | Bearer ABC",
            "Bearer token-of-alice | Bearer TOKEN-OF-ALICE",
            "Basic dXNlcjpwdw==    | Basic DXNLCJPDW==",
            "Bearer abc            | Basic abc",
            "api-key-abc           | API-KEY-ABC"
    })
    void credentialsThatDifferOnlyInCaseAreDifferentCallers(String first, String second) {
        assertNotEquals(storedKeyFor(first), storedKeyFor(second));
    }

    /** A header with no scheme (a bare API key) is used as it is, apart from surrounding spaces. */
    @Test
    void aBareApiKeyIsTheSameCallerOnlyWithTheSameValue() {
        assertEquals(storedKeyFor("api-key-abc"), storedKeyFor("  api-key-abc  "));
        assertNotEquals(storedKeyFor("api-key-abc"), storedKeyFor("api-key-abd"));
    }

    /** End to end through the interceptor: a retry that only changes the scheme's case is refused as in progress. */
    @Test
    void aRetryThatOnlyChangesTheSchemesCaseFindsTheFirstRecord() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope());

        assertTrue(run(interceptor, post("bearer token-of-alice"), new MockHttpServletResponse()));
        MockHttpServletResponse retry = new MockHttpServletResponse();

        assertFalse(run(interceptor, post("Bearer token-of-alice"), retry), "the handler must not run a second time");
        assertEquals(409, retry.getStatus());
        assertEquals(1, store.data.size());
    }

    /**
     * Documented: with no servlet principal, the credentials are the identity, so a refreshed token is a new caller
     * and its retry gets a record of its own (and runs the handler again). The token is deliberately not decoded,
     * because it has not been verified and a subject read from it could be forged.
     */
    @Test
    void aRefreshedTokenIsANewCallerWhenTheAuthorizationHeaderIsTheIdentity() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope());

        assertTrue(run(interceptor, post("Bearer user-v1"), new MockHttpServletResponse()));

        assertTrue(run(interceptor, post("Bearer user-v2"), new MockHttpServletResponse()),
                "a new token is a new caller, so it does not find the first record");
        assertEquals(2, store.data.size());
    }

    /**
     * The documented fix for the above (README, "scoped to the caller"): a {@link CallerScope} that returns a stable
     * id from the application's own, verified authentication. A retry with a refreshed token then finds the first
     * record and is refused as in progress, so the handler does not run again.
     */
    @Test
    void aCallerScopeWithAStableIdKeepsARefreshedTokenOnTheSameRecord() throws Exception {
        CallerScope stable = new CallerScope() {
            @Override
            protected String identify(jakarta.servlet.http.HttpServletRequest request) {
                return (String) request.getAttribute("verifiedUserId");
            }
        };
        IdempotencyInterceptor interceptor = interceptor(stable);
        MockHttpServletRequest first = post("Bearer user-v1");
        first.setAttribute("verifiedUserId", "alice");
        MockHttpServletRequest retry = post("Bearer user-v2");
        retry.setAttribute("verifiedUserId", "alice");

        assertTrue(run(interceptor, first, new MockHttpServletResponse()));
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(run(interceptor, retry, response), "the handler must not run a second time");
        assertEquals(409, response.getStatus());
        assertEquals(1, store.data.size());
    }

    @Test
    void F12_aConfiguredTenantHeaderSeparatesTenantsBehindOneServiceAccount() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope(null, null, List.of("X-Tenant-Id"), false));
        MockHttpServletRequest tenantA = post(null);
        tenantA.setUserPrincipal(() -> "service-account");
        tenantA.addHeader("X-Tenant-Id", "A");
        MockHttpServletRequest tenantB = post(null);
        tenantB.setUserPrincipal(() -> "service-account");
        tenantB.addHeader("X-Tenant-Id", "B");

        assertTrue(run(interceptor, tenantA, new MockHttpServletResponse()));

        assertTrue(run(interceptor, tenantB, new MockHttpServletResponse()), "tenant B must not see tenant A's record");
    }

    @Test
    void F13_twoApplicationsSharingARedisDoNotReadEachOthersRecords() throws Exception {
        IdempotencyInterceptor orders = interceptor(new CallerScope("orders", null, List.of(), false));
        IdempotencyInterceptor billing = interceptor(new CallerScope("billing", null, List.of(), false));
        MockHttpServletRequest a = post(null);
        a.setUserPrincipal(() -> "alice");
        MockHttpServletRequest b = post(null);
        b.setUserPrincipal(() -> "alice");

        assertTrue(run(orders, a, new MockHttpServletResponse()));

        assertTrue(run(billing, b, new MockHttpServletResponse()));
        assertEquals(2, store.data.size());
    }

    @Test
    void F14_anonymousCallersCanBeRefusedInsteadOfSharingOneNamespace() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope(null, null, List.of(), true));
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(run(interceptor, post(null), response));

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("caller-not-identified"));
        assertEquals(0, store.data.size());
    }

    @Test
    void F14_anIdentifiedCallerIsStillServedWhenAnonymousCallersAreRefused() throws Exception {
        IdempotencyInterceptor interceptor = interceptor(new CallerScope(null, null, List.of(), true));
        MockHttpServletRequest request = post(null);
        request.setUserPrincipal(() -> "alice");

        assertTrue(run(interceptor, request, new MockHttpServletResponse()));
    }
}
