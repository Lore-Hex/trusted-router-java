package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.internal.batches.Vectors.Case;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** What is noticed in a Pool job that the gateway's own code made, when one value of its read is another one. */
class PoolJobTest {
    @TempDir
    Path folder;
    private final Case expired = Vectors.cases("gateway/pool-job.json", "cases").get(0);

    private static Arguments change(String name, int check, String reason, Integer index, Consumer<JsonObject> edit) {
        return Arguments.of(name, check, reason, index, edit);
    }

    private static JsonObject last(JsonObject read) { return read.getAsJsonObject("final"); }

    private static JsonObject answer(JsonObject read, int index) {
        return read.getAsJsonArray("results").get(index).getAsJsonObject();
    }

    /** Two answers in each other's place, with their runs. */
    private static void exchanged(JsonObject read) {
        JsonObject first = answer(read, 0);
        JsonObject second = answer(read, 1);
        JsonElement run = first.get("run");
        first.addProperty("index", 1);
        second.addProperty("index", 0);
        first.add("run", second.get("run"));
        second.add("run", run);
    }

    static Stream<Arguments> changes() {
        return Stream.of(
                change("another cost", 1, "summary_signature", null,
                        read -> last(read).getAsJsonObject("usage").addProperty("cost_microdollars", 0)),
                change("another end", 1, "summary_signature", null, read -> last(read).addProperty("status", "completed")),
                change("an earlier time of its end", 1, "summary_signature", null,
                        read -> last(read).addProperty("ended_at", last(read).get("ended_at").getAsLong() - 1)),
                change("another run that counts", 1, "summary_signature", null,
                        read -> last(read).getAsJsonArray("kept").get(1).getAsJsonObject().addProperty("run", "155-1")),
                change("no answer for the request that did not run", 2, "answer_set", null,
                        read -> read.getAsJsonArray("results").remove(2)),
                change("an answer of a run that does not count", 3, "answer_run", 1,
                        read -> answer(read, 1).addProperty("run", "155-1")),
                change("two answers in each other's place", 3, "answer_signature", 1, PoolJobTest::exchanged),
                change("another answer's ciphertext", 3, "answer_signature", 0,
                        read -> answer(read, 0).add("ciphertext", answer(read, 1).get("ciphertext"))));
    }

    @ParameterizedTest(name = "a finished Pool job with {0} is refused")
    @MethodSource("changes")
    void aChangedReadIsRefused(String name, int check, String reason, Integer index, Consumer<JsonObject> edit) throws Exception {
        World world = VectorJobs.held(expired, folder, null);
        JsonObject read = Vectors.parse(expired.text("read_response_json"));
        edit.accept(read);
        world.gateway.readAnswers.add(always(reply(200, read)));
        SealedCheckException error = (SealedCheckException) refused(reason, "", name,
                () -> world.batches().open(world.file()).results());
        assertThat(error.getCheck()).isEqualTo(check);
        assertThat(error.getIndex()).isEqualTo(index);
    }

    @Test
    void theAnswersOfTheRunsMayComeInAnyOrderAndAreGivenInRequestOrder() throws Exception {
        World world = VectorJobs.held(expired, folder, null);
        JsonObject read = Vectors.parse(expired.text("read_response_json"));
        JsonArray results = read.getAsJsonArray("results");
        List<JsonElement> reversed = Stream.of(2, 1, 0).map(results::get).toList();
        read.add("results", new JsonArray());
        reversed.forEach(read.getAsJsonArray("results")::add);
        world.gateway.readAnswers.add(always(reply(200, read)));
        List<SealedBatchResult> given = VectorJobs.all(world.batches().open(world.file()).results());
        assertThat(given).extracting(SealedBatchResult::getIndex).containsExactly(0, 1, 2);
        assertThat(given).extracting(SealedBatchResult::getRun).containsExactly("138-1", "213-1", "237-1");
    }

    @Test
    void anotherJobsReceiptDoesNotVerify() throws Exception {
        World world = VectorJobs.held(expired, folder, null);
        Case refused = Vectors.cases("gateway/pool-job.json", "cases").get(1);
        JsonObject read = Vectors.parse(expired.text("running_response_json"));
        read.getAsJsonObject("seal").add("receipt",
                Vectors.parse(refused.text("running_response_json")).getAsJsonObject("seal").get("receipt"));
        world.gateway.readAnswers.add(always(reply(200, read)));
        SealedBatchStatus status = world.batches().open(world.file()).refresh();
        assertThat(status.getState()).isEqualTo(SealedBatchState.SEALED);
        assertThat(status.getStatus()).isEqualTo("in_progress");
        assertThat(status.isReceiptVerified()).isFalse();
    }
}
