package com.trustedrouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.trustedrouter.models.ChatCompletion;
import com.trustedrouter.models.ModelDecoder;
import com.trustedrouter.requests.FusionRequest;
import com.trustedrouter.requests.ProviderPreferences;
import com.trustedrouter.requests.ResponsesRequest;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class RequestBuilderTest {

    @Test void modelBoundaryRejectsMalformedConsumedFields() {
        for (String body : java.util.List.of("null", "[]", "7", "\"x\"")) {
            assertThatThrownBy(() -> ModelDecoder.decode(
                    com.trustedrouter.internal.JsonSupport.parse(body), ChatCompletion.class))
                    .isInstanceOf(com.trustedrouter.errors.InvalidResponseException.class);
        }
        for (String body : java.util.List.of("{\"choices\":[null]}", "{\"choices\":{}}",
                "{\"choices\":[{\"message\":7}]}", "{\"choices\":[{\"message\":{\"content\":7}}]}")) {
            assertThatThrownBy(() -> ModelDecoder.decode(
                    com.trustedrouter.internal.JsonSupport.parse(body), ChatCompletion.class))
                    .isInstanceOf(com.trustedrouter.errors.InvalidResponseException.class);
        }
        for (String body : java.util.List.of("{\"choices\":[null]}",
                "{\"choices\":[{\"delta\":{\"content\":7}}]}")) {
            assertThatThrownBy(() -> ModelDecoder.decode(com.trustedrouter.internal.JsonSupport.parse(body),
                    com.trustedrouter.models.ChatCompletionChunk.class))
                    .isInstanceOf(com.trustedrouter.errors.InvalidResponseException.class);
        }
        for (String body : java.util.List.of("{\"data\":[null]}", "{\"data\":[{\"id\":7}]}")) {
            assertThatThrownBy(() -> ModelDecoder.decode(com.trustedrouter.internal.JsonSupport.parse(body),
                    com.trustedrouter.models.ModelList.class))
                    .isInstanceOf(com.trustedrouter.errors.InvalidResponseException.class);
        }
    }

    @Test void metadataPassesThroughWithoutCoercion() {
        var json = com.trustedrouter.internal.JsonSupport.parse(
                "{\"id\":7,\"created\":\"bad\",\"usage\":[],\"choices\":[],\"future\":{\"x\":true}}");
        ChatCompletion value = ModelDecoder.decode(json, ChatCompletion.class);
        assertThat(value.getRaw()).isEqualTo(json);
        assertThat(value.getId()).isNull();
        assertThat(value.getUsage()).isNull();
        assertThat(value.firstText()).isEmpty();
        var tokenJson = com.trustedrouter.internal.JsonSupport.parse(
                "{\"key\":\"k\",\"user_id\":{},\"identity\":{\"sub\":null,\"future\":[]}}");
        var token = ModelDecoder.decode(tokenJson, com.trustedrouter.oauth.OAuthToken.class);
        assertThat(token.getRaw()).isEqualTo(tokenJson);
        assertThat(token.getKey()).isEqualTo("k");
        assertThat(token.getUserId()).isNull();
    }

    @Test void releasePinsCannotBeCoerced() {
        for (String body : java.util.List.of("{\"image_digest\":7}", "{\"image_reference\":false}",
                "{\"accepted_image_digests\":[7]}", "{\"accepted_image_references\":[null]}",
                "{\"accepted_image_digests\":{}}")) {
            assertThatThrownBy(() -> ModelDecoder.decode(com.trustedrouter.internal.JsonSupport.parse(body),
                    com.trustedrouter.models.TrustRelease.class))
                    .isInstanceOf(com.trustedrouter.errors.InvalidResponseException.class);
        }
    }

    @Test void headerMergePreservesRepeatsAndOverridesIgnoringCase() {
        var options = TrustedRouterOptions.builder().header("X-Example", "base")
                .header("X-Repeat", "one").header("x-repeat", "two").build();
        var call = CallOptions.builder().header("x-example", "override")
                .header("X-EXAMPLE", "second").build();
        var request = new com.trustedrouter.internal.RequestFactory(options)
                .buildRequest("https://example.com", "GET", null, call, true);
        assertThat(request.headers().values("X-Repeat")).containsExactly("one", "two");
        assertThat(request.headers().values("X-Example")).containsExactly("override", "second");
    }

    @Test void acceptsMillisecondTimeoutsWithoutDuration() {
        TrustedRouterOptions options = TrustedRouterOptions.builder()
                .timeoutMillis(1_234L)
                .build();
        CallOptions call = CallOptions.builder().timeoutMillis(567L).build();

        assertThat(options.getTimeoutMillis()).isEqualTo(1_234L);
        assertThat(call.getTimeoutMillis()).isEqualTo(567L);
        assertThatThrownBy(() -> TrustedRouterOptions.builder().timeoutMillis(-1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CallOptions.builder().timeoutMillis(-1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void verifiedProviderRequiresTheVerifiedFloorAndDeniesCollection() {
        JsonObject value = ProviderPreferences.verified().toJson();
        assertThat(value.get("min_privacy").getAsString()).isEqualTo("verified");
        assertThat(value.get("data_collection").getAsString()).isEqualTo("deny");
    }

    @Test void trustedPrivacyFloorIsAccepted() {
        JsonObject value = ProviderPreferences.builder()
                .minimumPrivacy(ProviderPreferences.PRIVACY_TRUSTED).build().toJson();
        assertThat(value.get("min_privacy").getAsString()).isEqualTo("trusted");
    }

    @Test void openPrivacyLevelIsAccepted() {
        JsonObject value = ProviderPreferences.builder().minimumPrivacy("open").build().toJson();
        assertThat(value.get("min_privacy").getAsString()).isEqualTo("open");
    }

    @Test void confidentialProviderPreferencesAreExactAndFailClosed() {
        JsonObject maxPrice = new JsonObject();
        maxPrice.addProperty("prompt", 1.25);
        maxPrice.addProperty("completion", 4.50);
        ProviderPreferences preferences = ProviderPreferences.builder()
                .order("tinfoil", "phala")
                .only(Arrays.asList("tinfoil", "phala"))
                .ignore("unknown-disabled-provider")
                .allowFallbacks(false)
                .requireParameters(true)
                .dataCollection("deny")
                .minimumPrivacy("confidential")
                .sort("throughput")
                .usage("credits")
                .jurisdiction("us")
                .quantizations(Arrays.asList("fp8"))
                .maxPrice(maxPrice)
                .build();
        JsonObject value = preferences.toJson();
        assertThat(value.get("min_privacy").getAsString()).isEqualTo("confidential");
        assertThat(value.get("data_collection").getAsString()).isEqualTo("deny");
        assertThat(value.getAsJsonArray("order")).hasSize(2);
        assertThat(value.get("allow_fallbacks").getAsBoolean()).isFalse();
        assertThat(value.get("require_parameters").getAsBoolean()).isTrue();
        assertThat(value.getAsJsonArray("quantizations").get(0).getAsString()).isEqualTo("fp8");
        assertThat(value.getAsJsonObject("max_price").get("prompt").getAsDouble())
                .isEqualTo(1.25);

        assertThatThrownBy(() -> ProviderPreferences.builder().minimumPrivacy("probably").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProviderPreferences.builder().jurisdiction("eu").build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void stableAliasesAndEveryAtomicOrchestrationToolAreExposed() {
        assertThat(TrustedRouter.ZDR_MODEL).isEqualTo("trustedrouter/zdr");
        assertThat(TrustedRouter.E2E_MODEL).isEqualTo("trustedrouter/e2e");
        assertThat(TrustedRouter.CONFIDENTIAL_MODEL).isEqualTo("trustedrouter/confidential");
        assertThat(TrustedRouter.SUBAGENT_MODEL).isEqualTo("trustedrouter/subagent");

        JsonObject parameters = new JsonObject();
        parameters.add("analysis_models", TrustedRouter.stringArray(Arrays.asList("a", "b")));
        assertThat(TrustedRouter.selectorTool(parameters).get("type").getAsString())
                .isEqualTo("trustedrouter:selector");
        assertThat(TrustedRouter.mapReduceTool(parameters).get("type").getAsString())
                .isEqualTo("trustedrouter:mapreduce");
        assertThat(TrustedRouter.subagentTool(parameters).get("type").getAsString())
                .isEqualTo("trustedrouter:subagent");
        parameters.addProperty("mutated_after_build", true);
        assertThat(TrustedRouter.selectorTool(new JsonObject())
                .getAsJsonObject("parameters").size()).isZero();
    }

    @Test void providerPreferencesWorkAcrossResponsesAndDoNotMutateAfterBuild() {
        ProviderPreferences preferences = ProviderPreferences.confidential();
        JsonObject first = preferences.toJson();
        first.addProperty("min_privacy", "any");
        JsonObject body = ResponsesRequest.builder().input("hello")
                .provider(preferences).build().toJson(false);
        assertThat(body.getAsJsonObject("provider").get("min_privacy").getAsString())
                .isEqualTo("confidential");
    }

    @Test void firstClassSynthRequestUsesTypedToolAndLongDefaultTimeout() {
        FusionRequest request = FusionRequest.builder()
                .message("user", "Compare these approaches")
                .analysisModels(Arrays.asList("minimax/minimax-m3", "~zai/glm-latest"))
                .judgeModel("minimax/minimax-m3")
                .fallbackJudges(Arrays.asList("~kimi/latest"))
                .fallbackFinalModels(Arrays.asList("~zai/glm-latest"))
                .selectionStrategy(TrustedRouter.SELECTION_SYNTHESIZE_NON_REFUSALS)
                .panelPrompt("Focus on correctness")
                .synthesisPrompt("Return one answer")
                .maxCompletionTokens(4096)
                .build();

        JsonObject body = request.toChatRequest().toJson(false);
        assertThat(body.get("model").getAsString()).isEqualTo(TrustedRouter.SYNTH_MODEL);
        JsonObject tool = body.getAsJsonArray("tools").get(0).getAsJsonObject();
        assertThat(tool.get("type").getAsString()).isEqualTo("trustedrouter:fusion");
        JsonObject parameters = tool.getAsJsonObject("parameters");
        assertThat(parameters.getAsJsonArray("analysis_models")).hasSize(2);
        assertThat(parameters.get("selection_strategy").getAsString())
                .isEqualTo("synthesize_non_refusals");
        assertThat(parameters.get("panel_prompt").getAsString()).isEqualTo("Focus on correctness");
        assertThat(parameters.get("synthesis_prompt").getAsString()).isEqualTo("Return one answer");
        assertThat(body.has("panel_prompt")).isFalse();
        assertThat(body.has("synthesis_prompt")).isFalse();
        assertThat(request.toChatRequest().getCallOptions().getTimeoutMillis())
                .isEqualTo(TrustedRouter.DEFAULT_FUSION_TIMEOUT_MILLIS);
    }

    @Test void synthRequestPreservesExplicitPerCallTimeout() {
        CallOptions options = CallOptions.builder().timeout(Duration.ofSeconds(9)).build();
        FusionRequest request = FusionRequest.builder().message("user", "hello")
                .callOptions(options).build();
        assertThat(request.toChatRequest().getCallOptions().getTimeoutMillis()).isEqualTo(9000L);
    }

    @Test void snakeCaseUsageAndExactMicrodollarCostDecodeCorrectly() {
        ChatCompletion value = ModelDecoder.decode(
                com.trustedrouter.internal.JsonSupport.parse("{\"choices\":[],\"usage\":{"
                        + "\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18,"
                        + "\"cost_microdollars\":1234567,\"provider_usage\":{\"provider\":\"x\"}}}"),
                ChatCompletion.class);
        assertThat(value.getUsage().getPromptTokens()).isEqualTo(11);
        assertThat(value.getUsage().getCompletionTokens()).isEqualTo(7);
        assertThat(value.getUsage().getCostMicrodollars()).isEqualTo(1_234_567L);
        assertThat(value.getUsage().getProviderUsage().get("provider").getAsString()).isEqualTo("x");
    }
}
