package com.trustedrouter.internal;

import com.trustedrouter.errors.InternalException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import okhttp3.Call;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okio.Buffer;
import okio.BufferedSource;

/**
 * Sends the requests of sealed batches, each of them once. Internal class with no compatibility
 * guarantees.
 *
 * <p>Nothing here goes through the loop of {@link Transport}. Whether a sealed create may be sent again
 * depends on what its answers prove, and only the caller of this class knows that. So there is no retry,
 * no failover, no alias domain, no redirect and no telemetry here. A request goes out on the client's own
 * connections, to the API host that the client was made with, and with that client's API key.
 *
 * <p>An exchange runs on a thread of its own. An interrupt, or a cancelled future, therefore ends the
 * call at once, whatever the network does, and what the exchange gives after that is dropped. Once the
 * call has ended so, or its future shows as cancelled, nothing more is sent for it.
 */
public final class SingleSender {
    /** How long the network may give nothing before an exchange counts as failed. */
    private static final long SILENCE_SECONDS = 300L;

    /** One request, and how much of its answer is read. */
    public static final class Message {
        private final String method;
        private final String path;
        private final Map<String, String> headers;
        private final byte[] body;
        private final boolean anonymous;
        private final int limit;
        private final int otherLimit;

        private Message(String method, String path, Map<String, String> headers, byte[] body,
                        boolean anonymous, int limit, int otherLimit) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
            this.anonymous = anonymous;
            this.limit = limit;
            this.otherLimit = otherLimit;
        }

        /**
         * A GET that nothing of the client's goes with but its version. The body of an answer other than
         * 200 is not read.
         *
         * @param path the path under the API host's root
         * @param limit how many bytes of the answer's body are wanted
         * @return the message
         */
        public static Message anonymousGet(String path, int limit) {
            return new Message("GET", path, Map.of(), null, true, limit, -1);
        }

        /**
         * A GET with the client's API key.
         *
         * @param path the path under the API host's root
         * @param headers the headers of this request
         * @param limit how many bytes of a 200 answer's body are wanted
         * @param otherLimit how many bytes of any other answer's body are wanted
         * @return the message
         */
        public static Message get(String path, Map<String, String> headers, int limit, int otherLimit) {
            return new Message("GET", path, headers, null, false, limit, otherLimit);
        }

        /**
         * A POST of JSON, byte for byte, with the client's API key.
         *
         * @param path the path under the API host's root
         * @param body the body
         * @param limit how many bytes of the answer's body are wanted
         * @return the message
         */
        public static Message post(String path, byte[] body, int limit) {
            return new Message("POST", path, Map.of(), body, false, limit, limit);
        }
    }

    /** An answer as it came, or the kind of the failure when none came. Nothing vouches for an answer. */
    public static final class Reply {
        private final int status;
        private final Double retryAfter;
        private final byte[] body;
        private final boolean coded;
        private final String failure;

        private Reply(int status, Double retryAfter, byte[] body, boolean coded, String failure) {
            this.status = status;
            this.retryAfter = retryAfter;
            this.body = body;
            this.coded = coded;
            this.failure = failure;
        }

        /**
         * An answer.
         *
         * @param status the HTTP status
         * @param retryAfter the server's hint for the next request in seconds, or null
         * @param body the body, with one byte more than was wanted when there are more
         * @return the reply
         */
        public static Reply answer(int status, Double retryAfter, byte[] body) {
            return new Reply(status, retryAfter, body, false, null);
        }

        /**
         * No answer.
         *
         * @param failure the kind of the failure, which quotes nothing of it
         * @return the reply
         */
        public static Reply none(String failure) {
            return new Reply(0, null, new byte[0], false, failure);
        }

        /**
         * Whether an answer came.
         *
         * @return false when the exchange failed
         */
        public boolean isAnswer() { return failure == null; }

        /**
         * The HTTP status.
         *
         * @return the status, or 0 without an answer
         */
        public int status() { return status; }

        /**
         * The server's hint for the next request.
         *
         * @return seconds, or null when there is none
         */
        public Double retryAfter() { return retryAfter; }

        /**
         * The body as it came. One that is longer than was wanted ends one byte after that.
         *
         * @return the bytes, not a copy
         */
        public byte[] body() { return body; }

        /**
         * Whether the body came in a content coding that OkHttp did not undo.
         *
         * @return true when {@link SingleSender#isCoded} says so of the answer
         */
        public boolean isCoded() { return coded; }

        /**
         * The kind of the failure.
         *
         * @return a word that quotes nothing of the failure, or null when an answer came
         */
        public String failure() { return failure; }
    }

    private final RequestFactory requests;
    private final OkHttpClient client;
    private final String root;
    private final String apiKey;

    SingleSender(RequestFactory requests, String baseUrl, String apiKey) {
        this.requests = requests;
        // The option's time is for a whole call. A create of 10 MiB or a long read needs more, and one that
        // was cut short might have arrived all the same. A caller's cookie jar gives these requests nothing,
        // and keeps nothing of their answers.
        this.client = requests.client().newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .callTimeout(0L, TimeUnit.SECONDS)
                .readTimeout(SILENCE_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(SILENCE_SECONDS, TimeUnit.SECONDS)
                .build();
        this.root = CandidateUrls.hostRoot(baseUrl);
        this.apiKey = apiKey;
    }

    /**
     * The API key that the client was made with, which every request goes with that is not anonymous.
     *
     * @return the key, or null
     */
    public String apiKey() {
        return apiKey;
    }

    /**
     * Sends one request, once. What fails on its way is a reply without an answer.
     *
     * @param message the request
     * @return the answer, or the kind of the failure
     * @throws InternalException with the status 499 when the call was cancelled or its thread interrupted
     */
    public Reply send(Message message) throws InternalException {
        HttpUrl url = HttpUrl.parse(root + message.path);
        if (url == null) { return Reply.none("a URL that is not valid"); }
        // A name or a password in the URL could take the place of the batch's owner.
        if (!url.username().isEmpty() || !url.password().isEmpty()) {
            return Reply.none("a URL with user information");
        }
        Call call = client.newCall(message.anonymous ? requests.anonymousBatchRequest(url)
                : requests.batchRequest(url, message.method, message.body, message.headers));
        try {
            return exchanged(call, "trustedrouter-sealed-batch", () -> exchange(call, message), Long.MAX_VALUE);
        } catch (ExecutionException failed) {
            return Reply.none(kindOf(failed.getCause()));
        } catch (TimeoutException late) {
            return Reply.none(kindOf(late));
        }
    }

    /**
     * Has one exchange on a thread of its own, and waits for it. When the current call's future is cancelled, the
     * cancel itself ends the exchange, however long this thread takes to notice.
     *
     * @param call the exchange, which has not begun
     * @param name the thread's name
     * @param work what makes the exchange and reads its answer
     * @param millis how long to wait at most
     * @param <T> what the work gives
     * @return what the work gave
     * @throws InternalException with the status 499 when the call was cancelled or its thread interrupted
     * @throws ExecutionException with the failure of the exchange
     * @throws TimeoutException when the exchange goes on for longer
     */
    public static <T> T exchanged(Call call, String name, Callable<T> work, long millis)
            throws InternalException, ExecutionException, TimeoutException {
        Transport.CancellationToken cancellation = Transport.currentCancellation();
        if (cancellation != null) { cancellation.attach(call); }
        try {
            requireRunning();
            OwnThread<T> exchange = new OwnThread<>(name, work);
            exchange.start();
            return exchange.await(millis);
        } catch (InternalException | TimeoutException ended) {
            call.cancel();
            throw ended;
        } finally {
            if (cancellation != null) { cancellation.clear(); }
        }
    }

    private static Reply exchange(Call call, Message message) throws IOException {
        try (Response response = call.execute()) {
            int status = response.code();
            int limit = status == 200 ? message.limit : message.otherLimit;
            byte[] body = limit < 0 ? new byte[0] : upTo(response.body().source(), limit);
            // What comes after it is for nobody. A TLS connection that is closed in the usual way waits for a
            // silent host's last word as long as for any other.
            if (body.length > limit) { call.cancel(); }
            return new Reply(status, limit < 0 ? null : ErrorClassifier.retryAfterSeconds(response), body,
                    isCoded(response), null);
        }
    }

    /**
     * Whether an answer says that its body has a content coding. A request that asks for {@code identity} is to have
     * none, and what comes in one all the same is not decoded. Where OkHttp asked for gzip itself and has decoded it,
     * the answer does not say so any more.
     *
     * @param response the answer
     * @return false when it names no coding, or {@code identity} alone
     */
    public static boolean isCoded(Response response) {
        List<String> codings = response.headers("Content-Encoding");
        return !codings.isEmpty() && !(codings.size() == 1 && "identity".equalsIgnoreCase(codings.get(0).trim()));
    }

    /** The body, or its start with one byte more than the limit. No more than that is ever held. */
    private static byte[] upTo(BufferedSource source, int limit) throws IOException {
        long most = limit + 1L;
        source.request(most);
        Buffer held = source.getBuffer();
        return held.readByteArray(Math.min(held.size(), most));
    }

    /** The class of a failure, which quotes nothing of it: a message can hold what was sent. */
    private static String kindOf(Throwable failure) {
        Throwable kind = failure;
        for (int links = 0; links < 8 && kind.getClass() == IOException.class && kind.getCause() != null; links++) {
            kind = kind.getCause();
        }
        String name = kind.getClass().getSimpleName();
        return name.matches("[A-Za-z0-9]{1,60}") ? name : "Exception";
    }

    // --- ending a call early ------------------------------------------------------------------------------------

    /**
     * Ends the call when its future was cancelled or its thread interrupted. The thread keeps its interrupt.
     *
     * @throws InternalException with the status 499
     */
    public static void requireRunning() throws InternalException {
        Transport.CancellationToken cancellation = Transport.currentCancellation();
        if (Thread.currentThread().isInterrupted() || (cancellation != null && cancellation.isCancelled())) {
            throw stopped(null);
        }
    }

    /**
     * Pauses. An interrupt or a cancelled future ends the pause at once, and the call with it.
     *
     * @param millis the length of the pause
     * @throws InternalException with the status 499 when the call was cancelled or its thread interrupted
     */
    public static void pause(long millis) throws InternalException {
        Transport.CancellationToken cancellation = Transport.currentCancellation();
        try {
            if (cancellation == null) {
                Thread.sleep(millis);
            } else if (cancellation.awaitCancelled(millis)) {
                throw stopped(null);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw stopped(interrupted);
        }
    }

    static InternalException stopped(Throwable cause) {
        return new InternalException(499, "TrustedRouter request cancelled", null, cause);
    }
}
