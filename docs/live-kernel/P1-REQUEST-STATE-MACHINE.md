# Qilin Live Kernel — P1 Request State Machine

## Scope

P1 adds a latest-request-wins coordinator for asynchronous live URL resolution.
It remains outside the playback path: it does not instantiate ExoPlayer, create
a MediaSource/DataSource, open network connections, or change LivePlayActivity.

## Implementation

- `LiveRequestCoordinator` assigns monotonically increasing opaque request IDs.
- A newly submitted request cancels the previous request.
- Each request has a positive caller-supplied timeout; timeout interrupts its worker.
- Explicit cancellation applies only when the supplied ID matches the active request.
- Completion, failure, timeout, and cancellation are terminal and cannot publish
  a second result.
- A late result from an obsolete request is discarded.
- `close()` is idempotent, cancels active work, and rejects later submissions.
- Callback delivery uses the supplied Executor. UI integrations must supply a
  main-thread executor; the default constructor uses direct callback delivery.
- The coordinator never logs request URLs, headers, or credentials.

## Ownership and limitations

The coordinator owns its worker and timer executors when constructed with the
default constructor. The injection constructor transfers executor lifecycle
ownership to the coordinator as well; `close()` shuts them down only for the
default-owned executor set, leaving injected executors running for their owner.

Resolver implementations must propagate cancellation to their underlying
operation where supported. Thread interruption is best-effort and does not
prove that an HTTP call or third-party resolver has been cancelled. Concrete
extractor/HTTP cancellation wiring is intentionally deferred to later phases.

## P1 acceptance

- [ ] Java 8 / minSdk 21 compilation.
- [ ] Latest request wins; obsolete results are ignored.
- [ ] Timeout fires once and interrupts active work.
- [ ] Explicit cancellation suppresses late callbacks.
- [ ] Close is idempotent and prevents future submissions/callbacks.
- [ ] Existing live and VOD call sites remain unchanged.
- [ ] Unit tests and debug build pass.

## Rollback

Revert the P1 commit. P0 API files and legacy playback paths are independent.
