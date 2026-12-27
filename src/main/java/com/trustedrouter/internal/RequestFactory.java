package com.trustedrouter.internal;

import com.google.gson.JsonElement;
import com.trustedrouter.CallOptions;
import com.trustedrouter.TrustedRouter;
import com.trustedrouter.TrustedRouterOptions;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.Authenticator;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

/**
 * L4 attempt assembly: per-attempt request construction. Internal class with
 * no compatibility guarantees.
 *
 * <p>Owns default and per-call headers, Bearer/workspace override-and-remove
 * with empty-string suppression, User-Agent, credential stripping for
 * absolute metadata fetches, Idempotency-Key stamping, empty-body
 * POST/PUT/PATCH, and streaming-vs-buffered timeout shaping. It builds one
 * {@link Request} per attempt from immutable inputs and never decides retry
 * or failover — that is the engine's job.
 *
 * <p>This class is also the SDK's single idempotency-key generator: the key
 * is minted ONCE per logical call BEFORE the attempt loop (by the endpoints
 * that opt in today) and replayed verbatim on every attempt and every domain
 * move, so the caller is never double-charged.
 */
public final class RequestFactory {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final MediaType PLAIN_JSON = MediaType.get("application/json");
    /** OkHttp's own read timeout. A client that has it was given none. */
    private static final int OKHTTP_READ_TIMEOUT_MILLIS = 10_000;

    private final String apiKey;
    private final OkHttpClient client;
    private final Long timeoutMillis;
    private final Map<String, String> headers;
    private final String workspaceId;

    /**
     * Creates a RequestFactory.
     *
     * @param options the options
     */
    public RequestFactory(TrustedRouterOptions options) {
        this.apiKey = options.getApiKey();
        OkHttpClient configured = options.getHttpClient();
        OkHttpClient base = configured == null
                ? new OkHttpClient.Builder().readTimeout(0L, TimeUnit.MILLISECONDS).build() : configured;
        // The reserved-header invariant is enforced at the wire, appended LAST
        // so it runs after every caller interceptor and on every OkHttp
        // physical call. Done once here, so no per-call client is built.
        // The SDK loop is the sole owner of physical attempts. OkHttp's
        // built-in recovery and redirects otherwise create invisible sends
        // that do not consume maxRetries and can replay a prompt or its
        // credentials to another origin.
        this.client = PhysicalAttemptGuard.install(
                CredentialGuard.install(ReservedHeader.install(base))).newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                // A cached 408/421/503 bypasses network interceptors and can
                // still enter OkHttp's private follow-up engine. The SDK clone
                // therefore has no response cache; the caller-owned client's
                // cache object and policy remain unchanged.
                .cache(null)
                // Authenticators are follow-up engines too: a caller's
                // origin/proxy authenticator can otherwise turn one SDK
                // attempt into a hidden second physical request after a
                // 401/407, outside maxRetries and idempotency accounting.
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .build();
        this.timeoutMillis = options.getTimeoutMillis();
        this.headers = options.getHeaders();
        this.workspaceId = options.getWorkspaceId();
    }

    /**
     * Returns options carrying an idempotency key, minting one only when the
     * caller did not supply one. Called once per logical call, before the
     * attempt loop, by exactly the endpoints that opt in today — stamping
     * GETs or control-plane reads would change pinned wire behaviour.
     *
     * @param options the options
     * @return the ensure idempotency key
     */
    public static CallOptions ensureIdempotencyKey(CallOptions options) {
        CallOptions value = options == null ? CallOptions.NONE : options;
        if (value.getIdempotencyKey() != null && !value.getIdempotencyKey().isEmpty()) {
            return value;
        }
        return value.toBuilder().idempotencyKey(newIdempotencyKey()).build();
    }

    /**
     * The single key-generator helper in this SDK.
     *
     * @return the new idempotency key
     */
    public static String newIdempotencyKey() {
        return "tr-req-" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Shapes timeouts for this call: buffered requests get a single call
     * timeout, since an answer is silent until it is complete; stream-opens
     * get per-phase connect/read/write timeouts with the call timeout disabled
     * so a long-lived stream is not killed. OkHttp's own ten seconds of silence
     * are never a limit; a read timeout that the caller's client was given is
     * one for buffered requests, and for all without a timeout.
     *
     * @param options the options
     * @param streaming the streaming
     * @return the request client
     */
    public OkHttpClient requestClient(CallOptions options, boolean streaming) {
        Long timeout = optionsTimeout(options);
        boolean silenceUnset = client.readTimeoutMillis() == OKHTTP_READ_TIMEOUT_MILLIS;
        if (timeout == null && !silenceUnset) {
            return client;
        }
        OkHttpClient.Builder builder = client.newBuilder();
        if (silenceUnset) {
            builder.readTimeout(0L, TimeUnit.MILLISECONDS);
        }
        if (timeout == null) {
            return builder.build();
        }
        if (streaming) {
            builder.connectTimeout(timeout.longValue(), TimeUnit.MILLISECONDS);
            builder.readTimeout(timeout.longValue(), TimeUnit.MILLISECONDS);
            builder.writeTimeout(timeout.longValue(), TimeUnit.MILLISECONDS);
            builder.callTimeout(0L, TimeUnit.MILLISECONDS);
        } else {
            builder.callTimeout(timeout.longValue(), TimeUnit.MILLISECONDS);
        }
        return builder.build();
    }

    /**
     * Assembles one request without engine telemetry. This is the public
     * pre-telemetry signature retained for source and binary compatibility;
     * only the package-private overload can mint the opaque engine stamp.
     *
     * @param url the url
     * @param method the method
     * @param body the body
     * @param options the options
     * @param includeCredentials the include credentials
     * @return the build request
     */
    public Request buildRequest(
            String url,
            String method,
            JsonElement body,
            CallOptions options,
            boolean includeCredentials) {
        return buildRequest(url, method, body, options, includeCredentials, null);
    }

    /**
     * Assembles one engine attempt; pure function of its arguments.
     *
     * @param telemetryHeader the per-attempt {@code x-tr-client} value from
     *     the engine's recorder, or null to send no telemetry header — the
     *     engine passes null for control-plane calls, absolute fetches,
     *     custom hosts, opted-out clients, and out-of-grammar values
     */
    Request buildRequest(
            String url,
            String method,
            JsonElement body,
            CallOptions options,
            boolean includeCredentials,
            String telemetryHeader) {
        Request.Builder request = new Request.Builder().url(url);
        if (includeCredentials) {
            mergeHeaders(request, headers);
            mergeHeaders(request, options.getHeaders());
        }
        request.header("User-Agent", userAgent());
        // x-tr-client is SDK-reserved across all six TrustedRouter SDKs: a
        // caller-supplied value is stripped on EVERY path (OkHttp header
        // names are case-insensitive), so the opt-out, custom-host,
        // control-plane, and absolute-fetch exclusions are unconditional.
        // Only an active recorder's validated value may ride the wire.
        request.removeHeader(ReservedHeader.NAME);
        if (telemetryHeader != null) {
            request.header(ReservedHeader.NAME, telemetryHeader);
            // The same value travels as a tag so the wire-level enforcer can
            // re-assert it after any caller interceptor, and can withhold it
            // from OkHttp's own follow-ups and from non-TrustedRouter hosts.
            ReservedHeader.stamp(request, telemetryHeader);
        }

        String idempotencyKey = options.getIdempotencyKey();
        if (idempotencyKey != null && !idempotencyKey.isEmpty()) {
            request.header("Idempotency-Key", idempotencyKey);
        }

        if (includeCredentials) {
            String callWorkspace = options.hasWorkspaceIdOverride()
                    ? options.getWorkspaceId() : workspaceId;
            if (callWorkspace != null && !callWorkspace.isEmpty()) {
                request.header("X-TrustedRouter-Workspace", callWorkspace);
            } else if (options.hasWorkspaceIdOverride()) {
                request.removeHeader("X-TrustedRouter-Workspace");
            }
            String callKey = options.hasApiKeyOverride() ? options.getApiKey() : apiKey;
            if (callKey != null && !callKey.isEmpty()) {
                request.header("Authorization", "Bearer " + callKey);
            } else if (options.hasApiKeyOverride()) {
                request.removeHeader("Authorization");
            }
        } else {
            // Absolute metadata fetches intentionally inherit no caller headers.
            request.removeHeader("Authorization");
            request.removeHeader("Proxy-Authorization");
            request.removeHeader("Cookie");
            request.removeHeader("X-TrustedRouter-Workspace");
            request.removeHeader("Idempotency-Key");
            CredentialGuard.markCredentialFree(request);
        }

        RequestBody requestBody = body == null
                ? null
                : RequestBody.Companion.create(JsonSupport.GSON.toJson(body), JSON);
        if (requestBody == null && requiresRequestBody(method)) {
            requestBody = RequestBody.Companion.create(new byte[0], JSON);
        }
        request.method(method, requestBody);
        return request.build();
    }

    /** The client that every request goes out on, with the guards that this class adds to it. */
    OkHttpClient client() {
        return client;
    }

    /**
     * One request of a sealed batch, byte for byte. It carries no telemetry. The client's API key takes the
     * place of any credential among the default headers, since the batch belongs to that key.
     */
    Request batchRequest(HttpUrl url, String method, byte[] body, Map<String, String> more) {
        Request.Builder request = new Request.Builder().url(url);
        mergeHeaders(request, headers);
        mergeHeaders(request, more);
        request.header("User-Agent", userAgent());
        request.removeHeader(ReservedHeader.NAME);
        // OkHttp then asks for gzip itself and decodes it. With a value of the caller's it would decode nothing.
        request.removeHeader("Accept-Encoding");
        if (workspaceId != null && !workspaceId.isEmpty()) {
            request.header("X-TrustedRouter-Workspace", workspaceId);
        }
        if (apiKey != null && !apiKey.isEmpty()) {
            request.header("Authorization", "Bearer " + apiKey);
            request.removeHeader("X-Api-Key");
        }
        return request.method(method, body == null ? null : RequestBody.Companion.create(body, PLAIN_JSON)).build();
    }

    /** A GET for the sealing key: public, and nothing of the client's goes with it but its version. */
    Request anonymousBatchRequest(HttpUrl url) {
        Request.Builder request = new Request.Builder().url(url)
                .header("User-Agent", userAgent())
                .header("Accept", "application/json")
                .header("Accept-Encoding", "identity");
        CredentialGuard.markCredentialFree(request);
        return request.build();
    }

    private static void mergeHeaders(Request.Builder request, Map<String, String> values) {
        Map<String, java.util.List<String>> grouped = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            grouped.computeIfAbsent(entry.getKey(), key -> new java.util.ArrayList<>()).add(entry.getValue());
        }
        for (Map.Entry<String, java.util.List<String>> entry : grouped.entrySet()) {
            request.removeHeader(entry.getKey());
            for (String value : entry.getValue()) { request.addHeader(entry.getKey(), value); }
        }
    }

    private Long optionsTimeout(CallOptions options) {
        return options.hasTimeoutOverride() ? options.getTimeoutMillis() : timeoutMillis;
    }

    /** The SDK-level call timeout in effect for this call, or null when disabled. */
    Long sdkTimeoutMillis(CallOptions options) {
        return optionsTimeout(options == null ? CallOptions.NONE : options);
    }

    private static boolean requiresRequestBody(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
    }

    /**
     * The User-Agent the telemetry contract's enclave parser accepts
     * (contract §3.1): {@code trusted-router-java/SEMVER( runtime/ver)?}.
     * The previous form appended {@code os.name} ("Mac OS X"), which fails
     * that grammar and downgraded every request's identity to unparsed;
     * OS/arch never belonged in the UA (§3.2: static identity is UA-only,
     * and the closed OS enum is beacon vocabulary).
     */
    static String userAgent() {
        String runtime = runtimeToken(System.getProperty("java.version", ""));
        if (runtime.isEmpty()) {
            return "trusted-router-java/" + TrustedRouter.VERSION;
        }
        return "trusted-router-java/" + TrustedRouter.VERSION + " java/" + runtime;
    }

    /**
     * Sanitizes {@code java.version} into the contract's runtime grammar
     * {@code [0-9A-Za-z.+-]{1,24}} — legacy versions like {@code 1.8.0_452}
     * carry an underscore, which the grammar forbids.
     */
    static String runtimeToken(String version) {
        String value = version == null ? "" : version;
        StringBuilder token = new StringBuilder();
        for (int index = 0; index < value.length() && token.length() < 24; index++) {
            char c = value.charAt(index);
            if (c == '_') {
                c = '-';
            }
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z') || c == '.' || c == '+' || c == '-';
            if (allowed) {
                token.append(c);
            }
        }
        return token.toString();
    }
}
