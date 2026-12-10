# Idempotency Spring Boot Starter

[![CI](https://github.com/lowvisjacket/Idempotency-Spring-Boot-Starter/actions/workflows/ci.yml/badge.svg)](https://github.com/lowvisjacket/Idempotency-Spring-Boot-Starter/actions/workflows/ci.yml)
![Version 0.2.0](https://img.shields.io/badge/version-0.2.0-orange.svg)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4.x-6DB33F.svg)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

Make `POST`, `PUT` and `PATCH` endpoints safe to retry. Put `@Idempotent` on a controller method, and a repeated
request with the same `Idempotency-Key` gets the **saved response** instead of running the code a second time.

```java
@Idempotent(ttl = "24h")
@PostMapping("/orders")
public ResponseEntity<Order> create(@RequestBody NewOrder order) {
    return ResponseEntity.created(location).body(orders.place(order));
}
```

```
POST /orders                        POST /orders                        POST /orders
Idempotency-Key: abc123             Idempotency-Key: abc123             Idempotency-Key: abc123
  -> 201 Created (code ran)           -> 201 Created (replayed)           -> 201 Created (replayed)
                                         Idempotency-Replayed: true          Idempotency-Replayed: true
```

> **Status: early (0.x).** The behaviour below is implemented and tested, but settings and APIs may still change
> before 1.0. The library is not published to Maven Central or any other repository: you build it from source. Please wait until the first stable release (1.x.x) before using this library in a production enviroment.

## Requirements

- Java 21
- Spring Boot 4.x with Spring MVC (servlet applications; WebFlux is not supported)
- Redis (the only store for now; a JDBC store is planned)

## Quick start

**1. Build the starter and install it into your local Maven repository** (`~/.m2`).

```
git clone https://github.com/lowvisjacket/Idempotency-Spring-Boot-Starter.git
cd Idempotency-Spring-Boot-Starter
git checkout v0.2.0
./mvnw install -DskipTests
```

`-DskipTests` is there because the tests need Docker (see [Building](#building)). With Docker running, drop it and
the tests run as part of the install.

**2. Add the starter and Redis** to your application.

```xml
<dependency>
    <groupId>io.github.lowvisjacket</groupId>
    <artifactId>idempotency-spring-boot-starter</artifactId>
    <version>0.2.0</version>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

With Gradle, add `mavenLocal()` to `repositories` and use
`implementation 'io.github.lowvisjacket:idempotency-spring-boot-starter:0.2.0'`.

**3. Point Spring at Redis** as you normally would (`spring.data.redis.host`, and so on). There is nothing to configure
for the library itself: with a Redis connection present it switches itself on.

**4. Annotate the endpoints** that must not run twice, on a method or on a whole controller class.

**5. Clients send a key** with every such request: a unique value per *intended* operation, such as a UUID, reused
unchanged when they retry.

```
curl -X POST http://localhost:8080/orders \
     -H 'Idempotency-Key: 7f3a1c9e-6d0b-4a52-9a7e-2b1e5c8d4f10' \
     -H 'Content-Type: application/json' \
     -d '{"item":"book"}'
```

## `@Idempotent`

| Attribute | Default | Meaning |
|---|---|---|
| `header` | `Idempotency-Key` | Request header that carries the key. |
| `ttl` | `24h` | How long a key is remembered. A whole number plus one unit: `s`, `m`, `h` or `d` (`"30s"`, `"10m"`, `"24h"`, `"7d"`). At most 365 days. |

A key is 1 to 255 printable ASCII characters with no spaces. Endpoints without the annotation are never touched.

## What the client sees

| Situation | Response |
|---|---|
| First request with this key | The controller runs; the client gets its response, and a copy is saved. |
| Same key, same request, after the first finished | The **saved response** again, with `Idempotency-Replayed: true`. The controller does not run. |
| Same key while the first is still running | `409` with `Retry-After: 1`. |
| Same key, but a **different** request | `422`. The saved response is never shown. |
| Key missing, repeated, or not acceptable | `400`. |
| Request body larger than `idempotency.max-request-body-bytes` (64 KB by default) | `413`. |
| Caller cannot be identified, with `idempotency.anonymous-access=reject` | `401`. |
| Same key, but the first request finished with a response that could not be saved (too large, or not text) | `409`. The controller does not run again. (With `idempotency.on-unreplayable-response=release`, the controller runs again instead.) |
| The store cannot be reached | `503` with `Retry-After: 5`. The request is refused rather than run unprotected. |

Refusals are `application/problem+json` ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)) with a stable `type`:

```json
{
  "type": "urn:idempotency:key-reused",
  "title": "Idempotency key reused with a different request",
  "status": 422
}
```

The types are `urn:idempotency:invalid-key`, `request-in-progress`, `body-too-large`, `key-reused`,
`response-not-replayable`, `caller-not-identified` and `store-unavailable`. Error text never repeats the key or the store's own error message.

### What counts as "the same request"

The method, path, query string, media type (without parameters such as `charset`) and body. Text bodies are
Unicode-normalised, so the same text typed two ways matches; binary bodies are compared byte for byte. Form posts
(`application/x-www-form-urlencoded`) are compared by their fields, whatever order they come in. Other headers are not
part of it.

Keys are also **scoped to the caller**: who the caller is (hashed, never stored as is) is part of the stored key, so two
users who happen to send the same key never see each other's responses. The caller is the authenticated principal's
name; failing that, the `Authorization` header; plus any headers listed in `idempotency.caller-headers` (a tenant id,
say). A request with none of these is anonymous. By default all anonymous requests share one space, so anyone who knows
a key can read its saved response: set `idempotency.anonymous-access=reject` to answer them with `401` instead.

When the `Authorization` header is the identity, the case of its scheme and the spaces around it are ignored
(`bearer abc` and `Bearer abc` are the same caller), but the credentials are compared exactly. So a client that
**refreshes its token between retries counts as a new caller**, and its retry runs the controller again. The library does
not decode the token to find a user id, because it has not verified the token and a forged one could then read another
user's saved responses. If your tokens can change between retries, either let your authentication set the servlet
principal (Spring Security does), or define a `CallerScope` bean that returns a stable id:

```java
@Bean
CallerScope callerScope(IdempotencyProperties properties) {
    return new CallerScope(properties.getNamespace(), properties.getKeySecret(), properties.getCallerHeaders(),
            properties.getAnonymousAccess() == IdempotencyProperties.AnonymousAccess.REJECT) {
        @Override
        protected String identify(HttpServletRequest request) {
            return (String) request.getAttribute("verifiedUserId"); // set by your own authentication
        }
    };
}
```

`identify` replaces the whole default identity, including the `idempotency.caller-headers` values, so add a tenant id
yourself if you need one. Returning `null` makes the caller anonymous.

Redis keys can also carry a prefix (`idempotency.namespace`, so several applications can share a Redis) and be derived
with a secret (`idempotency.key-secret`, so a Redis reader cannot recompute them from guessed user names).

### What is saved and replayed

The status, the body, the `Content-Type`, and these headers: `Location`, `Content-Location`, `ETag` and
`Content-Language`, `Cache-Control`, `Expires`, `Pragma` and `Vary`. Nothing else is kept. In particular `Set-Cookie` and other per-response or private headers are
never written to the store and never replayed.

### When a response is *not* saved

In every case the client still receives the first response in full. What a retry gets depends on why it was not saved.

The key is **released**, so a retry runs the controller again, when:

- the status is `5xx`, or the controller threw an exception (a failure should be retried, not replayed). Set
  `idempotency.on-server-error=replay` to save these instead: a `5xx` response is replayed as it was, and an exception
  is saved as a `500` with no body;
- the status is `401`, `403` or `407` (the request was refused, and a retry may well succeed). Your own
  authentication filters and interceptors run before the library and never claim a key, so this only concerns refusals
  from the controller itself. If a controller can do its work and then refuse, set
  `idempotency.on-refusal-status=replay` to save these like any other response;
- the status is `408`, `425` or `429` (the client is told to try again later). These are released whatever the
  settings: replaying one would turn "try again later" into "never" for the whole TTL.

The key is **blocked**, so a retry gets `409 response-not-replayable` and the controller does not run again, when the
controller finished but its response cannot be stored:

- the body is larger than `idempotency.max-response-body-bytes` (64 KB by default);
- the body is not UTF-8 text (for example a PDF or an image).

The controller has already done its work, and running it twice (charging a card twice, say) is worse than not being
able to show the first answer. Where running again is harmless and a full answer on retry matters more, set
`idempotency.on-unreplayable-response=release` (the default before 0.2.0).

Other `3xx` and `4xx` responses are saved and replayed like any other.

## Configuration

All settings are optional.

```properties
idempotency.enabled=true
idempotency.max-response-body-bytes=65536
# Largest request body on an @Idempotent endpoint; larger gets 413
idempotency.max-request-body-bytes=65536
# How long a key stays "in progress" before it frees itself (see below)
idempotency.in-progress-lease=1m

# Prefix for Redis keys: letters, digits, . _ - (default: none)
idempotency.namespace=orders
# Derive keys with HMAC-SHA256 instead of plain SHA-256
idempotency.key-secret=change-me
# Extra headers that identify the caller
idempotency.caller-headers=X-Tenant-Id
# shared | reject
idempotency.anonymous-access=shared
# block | release
idempotency.on-unreplayable-response=block
# release | replay
idempotency.on-server-error=release
# release | replay (401, 403 and 407 only; 408, 425 and 429 are always released)
idempotency.on-refusal-status=release

idempotency.circuit-breaker.enabled=true
idempotency.circuit-breaker.sliding-window-size=20
idempotency.circuit-breaker.minimum-number-of-calls=10
idempotency.circuit-breaker.failure-rate-threshold=50
idempotency.circuit-breaker.wait-duration-in-open-state=30s
idempotency.circuit-breaker.permitted-calls-in-half-open-state=3
```

`idempotency.enabled=false` switches the whole library off. Bad values stop the application at startup and name the
property.

### The in-progress lease

While a request runs, its key is held by an "in progress" record that lives for `idempotency.in-progress-lease`
(1 minute by default, or the endpoint's TTL if that is shorter), not for the whole TTL. When the request finishes, the
saved response is written with the full TTL. So if the application crashes mid-request, the key frees itself after the
lease and a retry runs, instead of getting `409` for the rest of the day.

A request that runs longer than the lease keeps its key: while the handler runs, the library extends the lease every
third of its length (a heartbeat), so a retry keeps getting `409` until the first request finishes. A crashed process
stops extending it, so the lease only decides how quickly the key frees itself after a crash. A short lease frees keys
sooner but means more store calls while long requests run.

If you replace the store, implement `IdempotencyStore.extend`. Without it the heartbeat stops at its first beat, and a
request that outlives the lease can run twice.

### Circuit breaker

If [Resilience4j](https://resilience4j.readme.io/) is on the classpath, the store is wrapped in a circuit breaker.
When Redis keeps failing, the breaker opens and idempotent requests are answered with `503` straight away instead of
each one waiting on a dead connection. It tries again after `wait-duration-in-open-state`.

If the store fails **after** the controller has run, while its response is being saved, the client still gets the
response. The save is retried a few times straight away (within about a quarter of a second), then in the background
until the in-progress lease would have ended, so a store outage shorter than the lease never runs the controller twice.
Meanwhile a retry gets `409`, and once a save lands it gets the saved response.

```xml
<dependency>
    <groupId>io.github.resilience4j</groupId>
    <artifactId>resilience4j-circuitbreaker</artifactId>
    <version>2.3.0</version>
</dependency>
```

Without Resilience4j the library works the same, just without the breaker.

### Replacing the parts

Every piece is a bean that backs off if you define your own:

- an `IdempotencyStore` bean replaces the Redis store (it is still wrapped by the breaker). Implement `extend` as well,
  so long requests keep their claim (see "The in-progress lease");
- a `CircuitBreaker` bean named `idempotencyCircuitBreaker` replaces the default breaker;
- a `CallerScope` bean replaces how the caller is identified;
- the interceptor, fingerprint calculator and problem writer can be replaced the same way.

The interceptor runs after your own interceptors, so authentication and similar checks happen before a saved response
is served. If no `IdempotencyStore` bean exists, an application with `@Idempotent` endpoints refuses to start.

## Limitations

Please read these before relying on the library.

**When a retry can still run the controller again:**

- **Failures and refusals are retried, not replayed, by default.** If the controller does its work and then throws,
  returns a `5xx`, or returns `401`, `403` or `407`, the key is released and a retry runs it again. Set
  `idempotency.on-server-error=replay` and `idempotency.on-refusal-status=replay` if your controllers can fail or
  refuse after doing their work. `408`, `425` and `429` are always released, since they tell the client to try again
  later.
- **A response that cannot be saved before the lease ends is lost.** If the process stops after the controller ran but
  before its response was saved, or the store stays down for the whole in-progress lease, the claim expires and a retry
  runs the controller again.
- **A long request depends on its lease heartbeat.** If the store stays down for a whole in-progress lease while a
  request is still running (or a custom store does not implement `extend`), the claim expires and a retry can run the
  controller a second time. (A late finisher cannot overwrite or delete the newer request's record.)
- **A refreshed token is a new caller** when the `Authorization` header is the identity (no servlet principal), so a
  retry with a new token runs the controller again. Set the principal or define a `CallerScope` bean (see above).
- **Large and binary responses can run again with `release`.** By default they are delivered normally and a retry gets
  `409 response-not-replayable`; with `idempotency.on-unreplayable-response=release` the retry runs the controller
  again instead.

**Other limitations:**

- **Async handlers are refused at startup.** An `@Idempotent` method that returns `Callable`, `DeferredResult`,
  `CompletionStage`, a reactive type, an emitter or `StreamingResponseBody` stops the application with a message naming
  the method. Its answer does not exist when the method returns, so it cannot be saved.
- **Request bodies over 64 KB are rejected** (`413`) on `@Idempotent` endpoints, because the body is read into memory
  to fingerprint it. Raise `idempotency.max-request-body-bytes` if you need more. Endpoints without the annotation
  receive large and chunked bodies unchanged.
- **A crash mid-request** leaves the key marked as running until the in-progress lease ends (1 minute by default), so
  retries get `409` until then.
- **Anonymous callers share one scope.** Anyone who knows (or guesses) a key can read its saved response. Set
  `idempotency.anonymous-access=reject` to refuse them, or identify callers yourself (see above).
- **Only `POST`, `PUT` and `PATCH` bodies are fingerprinted.** Other methods are fingerprinted on method, path and
  query.
- **Functional endpoints** (`RouterFunction`) are not covered; only annotated controllers are.
- **Method security does not run again** when a response is replayed. Put access checks in a filter or interceptor.
- **There is no limit on how many keys one caller can create.** Rate-limit at the edge.
- **Redis is the only store so far.**

## Building

```
./mvnw test
```

The tests start a real Redis with [Testcontainers](https://testcontainers.com/), so Docker must be running.

## License

[Apache License 2.0](LICENSE)
