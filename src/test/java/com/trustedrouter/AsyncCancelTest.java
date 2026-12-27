package com.trustedrouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.requests.ChatRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A future of the asynchronous client and its call, in each order in which the two can end. */
@Timeout(60)
final class AsyncCancelTest {
    private final MockWebServer server = new MockWebServer();
    /** Completes when the thread of the call has left it. */
    private final CompletableFuture<Void> left = new CompletableFuture<>();
    /** How often a call was cancelled below, and what else that does. */
    private final AtomicInteger cancelled = new AtomicInteger();
    private volatile Runnable whenCancelled = () -> { };

    @BeforeEach
    void start() throws IOException { server.start(); }

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    private TrustedRouterAsyncClient client() {
        OkHttpClient connections = new OkHttpClient.Builder().eventListener(new EventListener() {
            @Override
            public void canceled(Call call) {
                cancelled.incrementAndGet();
                whenCancelled.run();
            }
        }).build();
        String url = server.url("/v1").toString();
        return new TrustedRouterClient(TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(url).controlBaseUrl(url)
                .httpClient(connections).asyncExecutor(call -> new Thread(() -> {
                    call.run();
                    left.complete(null);
                }).start()).build()).async();
    }

    @Test
    void aFutureIsCancelledAlsoWhenItsCallEndsFirst() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        Thread here = Thread.currentThread();
        whenCancelled = () -> {
            // The call is cancelled first. Before its future is, it has ended.
            if (Thread.currentThread() == here) { left.join(); }
        };
        CompletableFuture<?> future = client().models();
        assertThat(server.takeRequest(20, TimeUnit.SECONDS)).isNotNull();
        assertThat(future.cancel(false)).isTrue();
        assertThat(left).isDone();
        assertThat(future.isCancelled()).isTrue();
        assertThat(catchThrowable(future::join)).isInstanceOf(CancellationException.class);
        assertThat(future.cancel(false)).as("once more").isTrue();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    /** The call ends when the thread that cancels it has decided to, and has not come to the call yet. */
    @Test
    void aFutureIsNotSeenCancelledBeforeItsCallIs() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                answer.await(20, TimeUnit.SECONDS);
                return new MockResponse().setBody("{\"data\":[]}");
            }
        });
        CompletableFuture<?> future = client().models();
        CompletableFuture<Throwable> seen = new CompletableFuture<>();
        future.whenComplete((models, error) -> seen.complete(catchThrowable(SingleSender::requireRunning)));
        assertThat(((TrustedRouterAsyncClient.CancellableFuture<?>) future).cancelsTheCall()).isTrue();
        answer.countDown();
        left.get(20, TimeUnit.SECONDS);
        assertThat(future.isCancelled()).isTrue();
        assertThat(seen.get(20, TimeUnit.SECONDS)).isInstanceOfSatisfying(InternalException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(499));
        assertThat(cancelled).hasValue(1);
    }

    /** The call is over when somebody cancels it, and its result is on its way to the future. */
    @Test
    void aCancelThatComesAfterTheEndOfTheCallChangesNothing() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                answer.await(20, TimeUnit.SECONDS);
                return new MockResponse().setBody("{\"data\":[]}");
            }
        });
        CompletableFuture<?> future = client().models();
        assertThat(((TrustedRouterAsyncClient.CancellableFuture<?>) future).endsUncancelled()).isTrue();
        assertThat(future.cancel(true)).isFalse();
        assertThat(future).isNotDone();
        answer.countDown();
        assertThat(future.get(20, TimeUnit.SECONDS)).isNotNull();
        assertThat(future.isCancelled()).isFalse();
        assertThat(cancelled).hasValue(0);
    }

    @Test
    void aCallThatHadItsResultStillGivesIt() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"data\":[]}"));
        CompletableFuture<?> future = client().models();
        Object result = future.get(20, TimeUnit.SECONDS);
        assertThat(future.cancel(true)).isFalse();
        assertThat(future.isCancelled()).isFalse();
        assertThat(future.join()).isSameAs(result);
        assertThat(cancelled).hasValue(0);
    }

    /** The caller has completed the future by hand, so nobody else can close what the call gave. */
    @Test
    void aStreamThatNobodyGetsIsClosed() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                arrived.countDown();
                answer.await(20, TimeUnit.SECONDS);
                return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {}\n\n");
            }
        });
        CompletableFuture<InputStream> future =
                client().chatCompletionsRawStream(ChatRequest.builder().message("user", "unit").build());
        assertThat(arrived.await(20, TimeUnit.SECONDS)).isTrue();
        assertThat(future.complete(null)).isTrue();
        assertThat(cancelled).hasValue(0);
        answer.countDown();
        left.get(20, TimeUnit.SECONDS);
        assertThat(cancelled).hasValue(1);
        assertThat(future.join()).isNull();
    }
}
