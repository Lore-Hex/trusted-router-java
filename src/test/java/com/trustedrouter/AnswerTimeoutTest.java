package com.trustedrouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.trustedrouter.errors.TrustedRouterException;
import com.trustedrouter.requests.ChatRequest;
import com.trustedrouter.requests.EmbeddingsRequest;
import com.trustedrouter.requests.FusionRequest;
import com.trustedrouter.requests.MessagesRequest;
import com.trustedrouter.requests.ResponsesRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;

/** What each call lets the server take, in milliseconds: the whole call, then one silence. Zero is no limit. */
final class AnswerTimeoutTest {
    private static final long HOUR = 3_600_000L;
    private static final long TWO_MINUTES = 120_000L;

    private interface Ask {
        Object of(TrustedRouterClient client, CallOptions options) throws TrustedRouterException;
    }

    private final List<List<Long>> seen = new ArrayList<List<Long>>();

    private static Map<String, Ask> wholeAnswers() {
        Map<String, Ask> asks = new LinkedHashMap<String, Ask>();
        asks.put("chat", (client, options) -> client.chatCompletions(chat(options)));
        asks.put("fusion of a chat request", (client, options) -> client.fusion(chat(options)));
        asks.put("messages", (client, options) -> client.messages(MessagesRequest.builder()
                .model("m").message("user", "hi").callOptions(options).build()));
        asks.put("responses", (client, options) -> client.responses(responses(options)));
        return asks;
    }

    @Test void aWholeAnswerMayTakeAnHour() {
        for (Map.Entry<String, Ask> ask : wholeAnswers().entrySet()) {
            assertThat(limits(ask.getValue(), options(), http(), CallOptions.NONE))
                    .as(ask.getKey()).containsExactly(HOUR, 0L);
        }
        assertThat(TrustedRouter.DEFAULT_ANSWER_TIMEOUT_MILLIS).isEqualTo(HOUR);
    }

    @Test void aTimeoutThatWasSetCounts() {
        CallOptions nine = CallOptions.builder().timeout(Duration.ofSeconds(9)).build();
        for (Map.Entry<String, Ask> entry : wholeAnswers().entrySet()) {
            Ask ask = entry.getValue();
            String name = entry.getKey();
            assertThat(limits(ask, options(), http(), nine)).as(name).containsExactly(9_000L, 0L);
            assertThat(limits(ask, options().timeout(Duration.ofSeconds(7)), http(), CallOptions.NONE))
                    .as(name).containsExactly(7_000L, 0L);
            assertThat(limits(ask, options().timeoutMillis(7_000L), http(), nine))
                    .as(name).containsExactly(9_000L, 0L);
            // The default's number, but asked for.
            assertThat(limits(ask, options().timeoutMillis(TWO_MINUTES), http(), CallOptions.NONE))
                    .as(name).containsExactly(TWO_MINUTES, 0L);
            assertThat(limits(ask, options(), http(), CallOptions.builder().noTimeout().build()))
                    .as(name + ", OkHttp's own timeouts").containsExactly(0L, 10_000L);
            assertThat(limits(ask, options().noTimeout(), http(), CallOptions.NONE))
                    .as(name + ", OkHttp's own timeouts").containsExactly(0L, 10_000L);
        }
    }

    @Test void theLimitsOfTheCallersOwnHttpClientStay() {
        for (Map.Entry<String, Ask> entry : wholeAnswers().entrySet()) {
            assertThat(limits(entry.getValue(), options(),
                    http().readTimeout(11, TimeUnit.SECONDS), CallOptions.NONE))
                    .as(entry.getKey()).containsExactly(HOUR, 11_000L);
            assertThat(limits(entry.getValue(), options(),
                    http().callTimeout(13, TimeUnit.SECONDS), CallOptions.NONE))
                    .as(entry.getKey() + ", as before").containsExactly(TWO_MINUTES, 0L);
        }
    }

    @Test void synthMayTakeAnHourWhateverTheClientsTimeoutIs() {
        Ask synth = (client, options) -> client.synth(synth(options));
        assertThat(limits(synth, options(), http(), CallOptions.NONE)).containsExactly(HOUR, 0L);
        assertThat(limits(synth, options().timeoutMillis(7_000L), http(), CallOptions.NONE))
                .containsExactly(HOUR, 0L);
        assertThat(limits(synth, options(), http(), CallOptions.builder().timeoutMillis(9_000L).build()))
                .containsExactly(9_000L, 0L);
        assertThat(limits(synth, options(), http(), CallOptions.builder()
                .timeoutMillis(TrustedRouter.DEFAULT_FUSION_TIMEOUT_MILLIS).build()))
                .containsExactly(TrustedRouter.DEFAULT_FUSION_TIMEOUT_MILLIS, 0L);
    }

    @Test void otherCallsAndStreamsKeepTheirLimits() {
        assertThat(limits((client, options) -> client.embeddings(EmbeddingsRequest.builder()
                .model("m").input("hi").callOptions(options).build()), options(), http(), CallOptions.NONE))
                .containsExactly(TWO_MINUTES, 0L);
        assertThat(limits((client, options) -> client.responsesInputTokens(responses(options)),
                options(), http(), CallOptions.NONE)).containsExactly(TWO_MINUTES, 0L);
        assertThat(limits((client, options) -> client.models(), options(), http(), CallOptions.NONE))
                .containsExactly(TWO_MINUTES, 0L);
        assertThat(limits((client, options) -> client.chatCompletionsChunks(chat(options)),
                options(), http(), CallOptions.NONE)).containsExactly(0L, TWO_MINUTES);
        assertThat(limits((client, options) -> client.responsesEvents(responses(options)),
                options(), http(), CallOptions.NONE)).containsExactly(0L, TWO_MINUTES);
        assertThat(limits((client, options) -> client.chatCompletionsChunks(synth(options).toChatRequest()),
                options(), http(), CallOptions.NONE))
                .containsExactly(0L, TrustedRouter.DEFAULT_FUSION_TIMEOUT_MILLIS);
    }

    private static ChatRequest chat(CallOptions options) {
        return ChatRequest.builder().message("user", "hi").callOptions(options).build();
    }

    private static ResponsesRequest responses(CallOptions options) {
        return ResponsesRequest.builder().input("hi").callOptions(options).build();
    }

    private static FusionRequest synth(CallOptions options) {
        return FusionRequest.builder().message("user", "hi").callOptions(options).build();
    }

    private static TrustedRouterOptions.Builder options() {
        return TrustedRouterOptions.builder().apiKey("sk-test").baseUrl("http://gateway.test/v1")
                .controlBaseUrl("http://control.test/v1").maxRetries(0);
    }

    /** A client that notes the limits of each request and sends nothing. */
    private OkHttpClient.Builder http() {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            seen.add(List.of(
                    TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()),
                    (long) chain.readTimeoutMillis()));
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(418).message("enough").body(ResponseBody.create(new JsonObject().toString(), null))
                    .build();
        });
    }

    private List<Long> limits(
            Ask ask, TrustedRouterOptions.Builder options, OkHttpClient.Builder http, CallOptions call) {
        seen.clear();
        try (TrustedRouterClient client = new TrustedRouterClient(options.httpClient(http.build()).build())) {
            assertThatThrownBy(() -> ask.of(client, call)).isInstanceOf(TrustedRouterException.class);
        }
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }
}
