# SDK parity

This table is a release gate for the public Java SDK. It tracks the supported surface of the
TrustedRouter Python and JavaScript SDKs as of Java SDK 0.1.0.

| Area | Java API | Sync | Async | Streaming |
|---|---|---:|---:|---:|
| Chat completions | `chatCompletions` | Yes | Yes | Typed chunks, text, raw |
| Synth and Fusion | `synth`, `fusion` | Yes | Yes | Through chat stream methods |
| Responses | `responses` | Yes | Yes | Typed events, raw |
| Responses input tokens | `responsesInputTokens` | Yes | Yes | N/A |
| Anthropic Messages | `messages` | Yes | Yes | Raw API escape hatch |
| Embeddings | `embeddings` | Yes | Yes | N/A |
| Models and filters | `models` | Yes | Yes | N/A |
| Providers | `providers` | Yes | Yes | N/A |
| Regions | `regions` | Yes | Yes | N/A |
| Credits | `credits` | Yes | Yes | N/A |
| Activity | `activity` | Yes | Yes | N/A |
| Billing checkout | `billingCheckout`, `stablecoinCheckout` | Yes | Yes | N/A |
| Broadcast destinations | CRUD plus test | Yes | Yes | N/A |
| Browser session | `authSession`, `logout`, `userInfo` | Yes | Yes | N/A |
| OAuth credit delegation | PKCE authorize, callback, exchange, user info | Yes | Yes | N/A |
| Status and trust release | `status`, `trustRelease` | Yes | Yes | N/A |
| Attestation | `attestation`, `verifyGatewayAttestation` | Yes | Yes | N/A |
| Inference receipts | `ReceiptVerifier.verifyReceipt` | Yes | N/A | `ReceiptCapture` |
| Encrypted batches | `batches`: `create`, `open`; the job's `refresh`, `await`, `results`, `verify` | Yes | Yes | N/A |
| Sealed Pool orders | `batches().create` with a `BatchPool` | Yes | Yes | N/A |
| Unsealed batches | `batches`: `createUnsealed`, `retrieveUnsealed` | Yes | Yes | N/A |
| Raw extension surface | API and control request/raw request | Yes | Yes | Raw response |

Encrypted batches are those of the JavaScript SDK: the same checks, job file and wire format, and the
same reasons of errors but for a few of its own. As there, the X-Wing suite, partial results, deletion
and a command-line program for batches are not part of them.

## Behavioral parity gates

- Inference and control-plane URLs remain separate.
- Per-call workspaces become `X-TrustedRouter-Workspace`, never JSON body fields.
- Retry behavior is bounded and honors numeric `Retry-After`.
- Mutating SDK helpers use idempotency keys. Those for batches do not: a plain create has none and is sent
  once, and a sealed create is sent again with the same bytes, and so with the same batch ID.
- SSE streams fail closed on malformed events, empty streams, or a missing `[DONE]` marker.
- Errors retain HTTP status, router/provider layer, source, retry delay, and raw payload. An error about a
  sealed batch has the status alone, and quotes nothing that is not signed.
- Costs remain integer microdollars; checkout amounts remain decimal strings.
- OAuth uses PKCE and validates callback state exactly.
- Metadata fetches cannot inherit API-key, cookie, workspace, or idempotency headers.
- Attestation rejects debug workloads and validates the nonce, image, Google signature, and exact
  TLS leaf certificate.
- Request builders preserve unknown JSON fields so new provider features do not require an SDK
  release.
- A sealed batch is sent only when all six checks of the sealing key have passed and both its files are
  on the disk. After that only its own engine sends it again, the same bytes: neither the retries and the
  domain failover of the other calls nor OkHttp does.
- Nothing that the gateway did not sign is given out as an answer of a sealed batch, and no error quotes
  it.
- The shared vectors of encrypted batches are copied byte for byte, and every case runs, except those
  that need the X-Wing suite and those about what only the gateway stores.

## Intentional runtime differences

The async API uses a caller-configurable executor and returns `CompletableFuture`. It is an async
facade over the same blocking OkHttp implementation, which keeps one audited transport. Cancelling
the future does not promise cancellation of an in-flight network call. For a sealed batch it does
promise that nothing more is sent.

What the formats of sealed batches fix is the same bytes in every SDK. Your own JSON in a request is
written the Java way: a number as you gave it (`1.0` stays `1.0`, and one beyond a double stays too),
and the members in your order. So close to 10 MiB a batch can fit in one SDK and not in another.

A job's `await` is `wait` in the other SDKs, since `Object` has a method of that name. Interrupting the
thread is what aborting a `signal` is in JavaScript: it ends a call for a sealed batch that is using the
network. The API key of a client does not change, so the reason `api_key_changed` does not occur. An
answer to `GET /sealing-key` that comes compressed is refused at step 1, and taken in JavaScript. The
custody lists and their bundles are fetched one after the other, and all at once in JavaScript. The
Sigstore library is an optional dependency, and it brings no finished trust root along, so the first
check of a sealing key needs one successful update of that root. On Android a new sealed batch cannot be
made for now, since the evidence for the sealing key is fetched with the certificate authorities of the
Java runtime alone; a job can be opened, followed and read there where the platform has the algorithms.

Java before JDK 25 has no standard TLS-exporter API. Certificate-bound attestation works on the
supported Java 17 surface. Exporter-bound verification is available when the application supplies
exporter bytes from its TLS provider; otherwise use the TrustedRouter Go verifier for that stronger
session-binding mode.
