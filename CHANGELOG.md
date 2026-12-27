# Changelog

## 0.5.1

- An API call no longer fails because the server says nothing for ten seconds. That is OkHttp's own read timeout,
  which ended every call that was not a stream, whatever timeout you gave: any answer that took longer than
  ten seconds failed. The SDK's timeout is now the limit. An `OkHttpClient` that you pass in keeps a read
  timeout that you set; ten seconds counts as not set.
- `chatCompletions`, `responses`, `messages`, `fusion` and `synth` wait up to an hour for their answer, for each
  attempt. The gateway allows an answer an hour, and nothing of it arrives before it is complete. The limit was
  two minutes, and ten for a `FusionRequest`. A timeout that you give, to the call or to the client, counts as
  before (a `FusionRequest` still looks only at the call's). With an `OkHttpClient` that has a call timeout, the
  limit stays what it was. Streams and every other call keep their limits. The new
  `TrustedRouter.DEFAULT_ANSWER_TIMEOUT_MILLIS` is the hour.
- `noTimeout()` means none: OkHttp's ten seconds no longer hold with it, for streams either.
- `ChatRequest.hasDefaultTimeout()` tells whether the timeout of a request is the ten minutes that
  `FusionRequest.toChatRequest()` adds for a stream.

## 0.5.0

- End-to-end encrypted (sealed) batches, for `/v1/chat/completions`, `/v1/responses`, `/v1/messages`
  and `/v1/embeddings`. `client.batches().create(...)` checks the gateway's sealing key, encrypts each
  request on your machine, keeps the job in a file, and sends the batch. `await` follows it, and
  `results()` gives the answers, each verified and opened on your machine. The job file is the one of the
  Python, JavaScript and Go SDKs. Making a new sealed batch needs one more library,
  `dev.sigstore:sigstore-java:2.4.0`, which this SDK does not bring along.
- Sealed Pool orders: a new sealed batch takes the terms of an order in its `pool`.
- Unsealed batches, over the plain batch API: `createUnsealed` and `retrieveUnsealed`.
- `client.async().batches()` has the same calls with futures.
- In the asynchronous client an `Error` in a call now ends its future, which never completed before. The
  interrupt of `cancel(true)` no longer stays with the executor's thread when the call is over. A stream
  that was just being opened for a cancelled future is closed.
- `ProviderPreferences` accepts `open` as a minimum privacy level, beside `any`, which means the same.

## 0.4.3

- The README and `PARITY.md` say that this SDK has no calls for batches, and that the Python,
  JavaScript and Go SDKs create and read encrypted ones. The code is the same as in 0.4.2.

## 0.4.2

- Accept `trusted` as a minimum privacy level (`ProviderPreferences.PRIVACY_TRUSTED`). It asks for the
  providers on TrustedRouter's Trusted list.

## 0.4.1

- Support the `verified` privacy floor with data collection denied. The existing `confidential` spelling remains available.

## 0.4.0 — 2026-09-20

- Signed inference receipt verification for compact and flattened JWS, strict duplicate-member
  JSON rejection, exact body and SSE hashing, typed fail-closed errors, GCP receipt-key attestation
  binding without live TLS-channel requirements, compact receipt evidence supplied through
  `attestationDocument(...)`, and `ReceiptCapture` for byte-exact streaming verification. The
  artifact now targets Java 17 so Ed25519 uses the standard JDK provider. Receipt verification now
  requires a pinned HTTPS issuer and request/response bindings by default; deliberate signature-only
  inspection requires `requireBindings(false)`.
- Client telemetry beacon channel (contract v1, §4/§5/§6.2–§6.4): a bounded, content-free
  reporter posts exact per-minute counters and sampled request events to
  `/v1/client-events` from its own single-shot HTTP client on a lazily started daemon thread.
  New `TrustedRouterOptions.Builder.telemetrySampleRate(double)`, `TrustedRouterClient.close()`
  (`Closeable`, one 2 s final flush), stream TTFT / `stream_broken` / `aborted` recording, and
  `TRUSTEDROUTER_TELEMETRY_DEBUG=1`. Opting out still disables the header and the beacon together.

- Receipt-key attestation binding mode: compact receipts verify fully when the caller supplies the
  attestation document pinned by `att_sha256` (`attestationDocument(byte[])`); the live-gateway path
  is unchanged. Env-gated live production receipt smoke tests (`TRUSTEDROUTER_API_KEY`).
- Boundary audit: unchecked casts and null dereferences on decoded JSON now throw a typed
  `InvalidResponseException`; consumed fields are validated strictly while all metadata is retained in
  `getRaw()`. The `/auth/keys` exchange requires only `key` and passes unknown fields through;
  `/auth/userinfo` requires `data` to be an object and accepts the legacy null subject. Header access
  is case-insensitive with repeated values preserved.
- Consumer DX: every public type, method, field, and enum constant is documented (`-Xdoclint:all
  -Werror`); `LICENSE` and `README.md` ship in `META-INF` of the binary, sources, and javadoc jars;
  every README Java and Kotlin snippet compiles against the packaged jar; a Maven Local scratch
  consumer is verified in CI. A plain `./gradlew check` no longer requires signing credentials.
- Internal: Error Prone on production code (NullAway wired, disabled pending 345 sites), a shared
  cross-SDK auth wire fixture, and a fails-without-fix mutation gate in CI.

## 0.3.0 — 2026-08-21

### Added

- `x-tr-client` header channel (client telemetry contract v1). Inference-plane calls to
  TrustedRouter hosts now carry a content-free, per-attempt `x-tr-client` header (attempt index
  plus the previous attempt's outcome, error class, host, timing, and failover state) so the
  gateway can measure client-side reliability. Control-plane calls, absolute metadata fetches,
  custom base URLs, and opted-out clients send nothing. Opt out with
  `TrustedRouterOptions.builder().telemetry(false)`, `TRUSTEDROUTER_TELEMETRY=0`, or
  `DO_NOT_TRACK=1`. The header is SDK-reserved: caller-supplied `x-tr-client` values are stripped
  on every path, and a last-position network interceptor (`ReservedHeader`) re-validates the value
  against the contract grammar, stamps it on exactly the first wire request of each attempt so
  OkHttp's own 503/408 and redirect follow-ups are never counted as extra attempts, and never
  forwards it to a non-TrustedRouter host. Telemetry never fails a request. Beacons are not part
  of this release.
- Alias-domain failover. Requests to the default API host fall back to `api.allyrouter.com` and
  `api.uptimerouter.com` (`TrustedRouter.ALIAS_API_BASE_URLS`) on connection failures and on
  502/503/504; a 500 is retried on the same host because inference is not idempotent. Custom base
  URLs are never rewritten, and `regionalFailover(false)` still pins to one host.
- `x-should-retry` is honored, so the gateway can mark a 5xx as unsafe to re-send; `retry-after-ms`
  is parsed and wins over `Retry-After`.
- Attestation rollout pins: `TrustRelease.getAcceptedImageDigests()` /
  `getAcceptedImageReferences()` and `AttestationPolicy.Builder.expectedImageDigests(...)` /
  `expectedImageReferences(...)` accept the published rollout set, and
  `AttestationPolicy.fromTrustRelease` uses it.

### Changed

- **User-Agent format.** The SDK now sends `trusted-router-java/<version> java/<runtime>`, where
  `<runtime>` is `java.version` sanitized to the contract's `[0-9A-Za-z.+-]{1,24}` grammar
  (`1.8.0_452` becomes `1.8.0-452`; the `java/` token is omitted when `java.version` is empty).
  0.2.x appended `os.name` ("Mac OS X"), which fails the telemetry contract's §3.1 grammar and
  left every request's identity unparsed at the enclave.
- `TrustedRouter.VERSION` now reports the released version. It had stayed at `0.1.0` through the
  0.2.x releases, so their User-Agent reported `trusted-router-java/0.1.0`.
- Transport refactored into one engine with a pure decision kernel (`internal/RetryPolicy`,
  `Sleeper`, `CandidateUrls`, `RequestFactory`, `ErrorClassifier`, `AttestationHttp`). Public API
  and import paths are unchanged.

### Fixed

- `Retry-After` is bounded to 60 seconds (`RetryPolicy.MAX_RETRY_AFTER_SECONDS`).
  `Retry-After: Infinity` previously parsed to a ~292-million-year sleep.
- An attestation policy that pins no image identity is refused (fail-closed) by both the builder
  and the verifier; `AttestationPolicy.pinsImageIdentity()` added.
- `regionalFailover` now only controls host movement; a pinned client still retries 502/503/504
  in place instead of giving up.
- One SDK attempt is one physical request: OkHttp's status-driven follow-ups (503 with
  `Retry-After: 0`, 408, 421 on a coalesced HTTP/2 connection) can no longer re-send a request
  behind the retry policy's back.
- Credential-free requests (status, trust release, OAuth) stay credential-free at the wire even
  when an injected `OkHttpClient` interceptor re-adds ambient credentials.
- The SDK no longer follows HTTP redirects (OkHttp `followRedirects` and `followSslRedirects`
  are off), so a redirect can neither carry SDK headers or credentials to another origin nor
  create a second, invisible send.
- `TrustedRouterAsyncClient` futures: `cancel(true)` now cancels the in-flight call and closes a
  stalled response body.
- SSE streams cap each line and each frame at 1 MiB (`EventStream.MAXIMUM_FRAME_BYTES`) before a
  `String` is allocated, and reject invalid UTF-8 with `InternalException` instead of decoding it
  silently.
- `NoRouteToHostException` and `BindException` classify as `connect_error` rather than `io_error`,
  matching the Python SDK.

### Other

- Pull requests and `main` are gated by the shared SDK conformance harness
  (`Lore-Hex/trusted-router-sdk-conformance`) with no scenario skips allowed.
- README documents the alias domains and the SSE frame cap. SECURITY.md moves to private
  vulnerability reporting (no email intake) with a 72-hour acknowledgement. CODEOWNERS added.

## 0.1.0

- Initial Java, Kotlin, and Android SDK.
- Synchronous and `CompletableFuture` clients.
- Chat, Responses, Messages, embeddings, Synth, models, providers, regions, credits, activity,
  billing, Broadcast, OAuth, status, trust release, and attestation support.
- Typed streaming, errors, routing/privacy filters, exact money handling, retry/failover behavior,
  and Java 8 bytecode compatibility.
