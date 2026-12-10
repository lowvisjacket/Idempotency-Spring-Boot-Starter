# Changelog

## 0.3.0 (unreleased)

Nothing yet.

## 0.2.0 (2026-12-10)

### Changed

- **`idempotency.on-unreplayable-response` now defaults to `block`.** A response that is too large or not text to
  save no longer releases its key: a retry gets `409 response-not-replayable` instead of running the controller
  again. Set `idempotency.on-unreplayable-response=release` to keep the 0.1.0 behaviour. The
  `ResponseCaptureFilter(store)` and `ResponseCaptureFilter(store, maxResponseBytes)` constructors follow the new
  default too.
- **Callers identified by the `Authorization` header get new stored keys.** The scheme's case and the spaces around
  the header are now ignored, which changes the stored key of almost every such caller (`Bearer ...`). A retry that
  spans the upgrade will not find the first request's record and runs the controller again; deploy at a quiet time if
  that matters. Callers identified by the servlet principal are not affected.

### Added

- `idempotency.on-refusal-status=replay` saves and replays a `401`, `403` or `407` from the controller, so a handler
  that did its work and then refused does not run again. The default (`release`) keeps the 0.1.0 behaviour. `408`,
  `425` and `429` are always released, since they tell the client to try again later.
- `IdempotencyStore.extend(key, owner, lease)`, used by the lease heartbeat. It has a default that returns false, so
  existing custom stores still compile, but they should implement it: without it, a request that outlives the lease
  can still run twice.
- `IdempotencyDefaults.REFUSAL_STATUSES` and `RETRY_LATER_STATUSES`. `NEVER_SAVED_STATUSES` is deprecated: with the
  new setting, refusals are not always "never saved".

### Fixed

- A handler that runs **longer than the in-progress lease** no longer runs twice. While it runs, its claim is extended
  every third of the lease (a heartbeat, on the same background thread as the save retries), so a retry keeps getting
  `409` until it finishes. A crashed process stops extending, so its key still frees itself after one lease.
- A failure of the store **while saving a response** no longer makes the retry run the controller again. The save is
  retried inline, then in the background (on one daemon thread, `idempotency-save-retry`) until the in-progress lease
  would have ended. Before, it was tried once, and the claim expired with the lease.
- With `idempotency.on-server-error=replay`, a controller that **throws** is now saved as a `500` and replayed, like a
  `5xx` it returns. Before, the key was released and the retry ran the controller again.
- A retry that only changes the case of the `Authorization` scheme (`bearer` / `Bearer`) or the spaces around it is
  now recognised as the same caller instead of running the controller again.

### Documented

- A client that refreshes its token between retries counts as a new caller when the `Authorization` header is the
  identity. The README explains how to set a stable identity with a `CallerScope` bean.

### Dependencies

- Spring Boot 4.2.0, Maven 3.10.2.
