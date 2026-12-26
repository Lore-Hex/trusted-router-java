package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.hex;
import static com.trustedrouter.internal.batches.Vectors.parse;
import static com.trustedrouter.internal.batches.Vectors.string;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchResults;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedBatchSummary;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.internal.batches.Vectors.Case;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The finished jobs of the shared vectors, followed and read as a caller does: from the job file, and with
 * the gateway's answers as the vectors have them.
 */
final class VectorJobs {
    private VectorJobs() {}

    static List<SealedBatchResult> all(SealedBatchResults results) throws IOException {
        List<SealedBatchResult> taken = new ArrayList<>();
        for (SealedBatchResult one = results.read(); one != null; one = results.read()) { taken.add(one); }
        return taken;
    }

    // --- tool.json ------------------------------------------------------------------------------------------------------

    private static SealedBatchJob opened(World world, String set) throws IOException {
        JsonObject given = Vectors.file("tool.json").getAsJsonObject(set);
        Path file = world.file(given.getAsJsonArray("args").get(2).getAsString());
        Files.writeString(file, given.get("job_file_json").getAsString());
        return world.batches().open(file);
    }

    /** What the tool printed says the same as the call. */
    private static void sameSummary(JsonObject printed, SealedBatchJob job, SealedBatchSummary summary) {
        assertThat(job.getId()).isEqualTo(printed.get("batch_id").getAsString());
        assertThat(summary.getStatus()).hasToString(printed.get("status").getAsString());
        assertThat(summary.getCount()).isEqualTo(printed.get("count").getAsInt());
    }

    private static void failsCheck(JsonObject printed, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThat(printed.keySet()).containsExactlyInAnyOrder("verified", "check");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(call)).isInstanceOfSatisfying(SealedCheckException.class,
                error -> assertThat(error.getCheck()).isEqualTo(printed.get("check").getAsInt()));
    }

    /** One finished job, read and opened. */
    static void results(Case entry, Path folder) throws Exception {
        World world = new World(folder);
        SealedBatchJob job = opened(world, "results");
        String read = entry.text("read_response_json");
        world.gateway.readAnswers.add(always(reply(200, read)));
        world.gateway.readAnswers.add(always(reply(200, read)));
        JsonObject expect = entry.object("expect");
        JsonObject printed = parse(expect.get("stdout").getAsString());
        if (!printed.get("verified").getAsBoolean()) {
            assertThat(expect.get("answers_jsonl").isJsonNull()).isTrue();
            failsCheck(printed, job::results);
            return;
        }
        List<SealedBatchResult> results = all(job.results());
        StringBuilder lines = new StringBuilder();
        results.forEach(result -> lines.append(string(result.getPlaintext())).append('\n'));
        assertThat(lines).hasToString(expect.get("answers_jsonl").getAsString());
        assertThat(results).hasSize(printed.get("written").getAsInt());
        sameSummary(printed, job, job.refresh().getSummary());
        assertThat(world.gateway.readAnswers).isEmpty();
    }

    /**
     * What a create writes and sends when it draws what the vector gives: the two files, byte for byte. The vectors'
     * gateway takes no sealed batches, so the create ends there.
     */
    static void dryRun(Case entry, Path folder) throws Exception {
        assertThat(entry.value().keySet()).containsExactly("variant", "args", "api_key", "requests_jsonl", "suite",
                "result_suite", "randomness", "expect");
        JsonObject expect = entry.object("expect");
        List<String> args = entry.list("args").asList().stream().map(JsonElement::getAsString).toList();
        World world = new World(folder);
        Path file = world.file(args.get(args.indexOf("--job") + 1));
        if (!entry.text("suite").equals(Vectors.X25519)) {
            // This library seals to X25519 alone. Another client's job file opens here with a result key of X25519.
            Files.writeString(file, expect.get("job_file_json").getAsString());
            if (entry.text("result_suite").equals(Vectors.X25519)) {
                made(entry, world.batches().open(file));
            } else {
                refused("xwing_unavailable", () -> world.batches().open(file));
            }
            return;
        }
        JsonObject evidence = Vectors.file(SealingDocument.FILE);
        JsonObject valid = evidence.getAsJsonObject("valid");
        world.time.unix = evidence.get("now").getAsLong();
        world.gateway.apiKey = entry.text("api_key");
        TrustFetch hosts = (url, limit) -> utf8(url.endsWith(ProductionChecker.LIST_PATH) ? valid.get("custody_list_json").getAsString()
                : url.endsWith(ProductionChecker.BUNDLE_PATH) ? valid.get("custody_bundle_json").getAsString()
                : evidence.get("jwks_json").getAsString());
        StandInSigstore library = new StandInSigstore(SealingDocument::withoutTheLogs);
        world.checker = new ProductionChecker(world.time, () -> hosts, () -> library, 30_000);
        world.gateway.keyAnswers.add(always(reply(200, valid.get("answer_json").getAsString())));
        world.gateway.createAnswers.add(always(reply(400, StandInGateway.error("bad_request", "seal"))));
        JsonObject drawn = entry.object("randomness");
        world.time.random = Vectors.fixed(hex(drawn.get("result_seed_hex").getAsString()),
                hex(drawn.get("seal_id_hex").getAsString()), hex(drawn.get("ikm_e_hex").getAsString()));
        List<RequestItem> lines = entry.text("requests_jsonl").lines()
                .map(line -> new RequestItem(parse(line).get("custom_id").getAsString(), utf8(line))).toList();
        assertThat(lines.stream().map(line -> string(line.text)))
                .containsExactlyElementsOf(expect.getAsJsonArray("plaintexts").asList().stream().map(JsonElement::getAsString).toList());
        NewBatch batch = new NewBatch(file, args.get(args.indexOf("--endpoint") + 1), args.get(args.indexOf("--model") + 1),
                lines, null, true, null, null, Duration.ofMinutes(5));
        refused("sealed_batches_not_taken",
                () -> BatchRuntime.withoutProductionTrust(world.time, world.gateway, world.checker).create(batch));
        JsonObject printed = made(entry, world.batches().open(file));
        assertThat(Files.readString(file)).isEqualTo(expect.get("job_file_json").getAsString());
        assertThat(Files.readString(world.file(printed.get("body_file").getAsString())))
                .isEqualTo(expect.get("body_file").getAsString());
        assertThat(string(world.sent(0))).isEqualTo(expect.get("body_file").getAsString());
        assertThat(world.gateway.asked).containsExactly(StandInGateway.KEY, StandInGateway.CREATE);
    }

    /** The job says of itself what the tool printed. */
    private static JsonObject made(Case entry, SealedBatchJob job) {
        JsonObject printed = parse(entry.object("expect").get("stdout").getAsString());
        assertThat(job.getId()).isEqualTo(printed.get("batch_id").getAsString());
        assertThat(job.getSuite()).isEqualTo(printed.get("suite").getAsString());
        assertThat(job.getResultSuite()).isEqualTo(printed.get("result_suite").getAsString());
        assertThat(job.getJobFile().getFileName()).hasToString(printed.get("job_file").getAsString());
        return printed;
    }

    /** One saved answer, verified without the network. */
    static void verify(Case entry, Path folder) throws Exception {
        World world = new World(folder);
        SealedBatchJob job = opened(world, "verify");
        byte[] saved = utf8(entry.text("saved_response_json"));
        JsonObject printed = parse(entry.object("expect").get("stdout").getAsString());
        if (printed.get("verified").getAsBoolean()) {
            sameSummary(printed, job, job.verify(saved));
        } else {
            failsCheck(printed, () -> job.verify(saved));
        }
        assertThat(world.gateway.asked).isEmpty();
    }

    // --- gateway/pool-job.json -----------------------------------------------------------------------------------------

    /**
     * The two files that a create leaves before it sends a case's body: what the case's client knows, and
     * sealing-document.json's evidence for the epoch's key. With {@code external} the job file only names
     * the result key.
     */
    static World held(Case entry, Path folder, String external) throws Exception {
        World world = new World(folder);
        world.gateway.apiKey = entry.text("api_key_preimage");
        JsonObject key = entry.object("result_key");
        JsonObject epoch = Vectors.epoch("epoch").getAsJsonObject("record");
        JsonObject valid = Vectors.file("sealing-document.json").getAsJsonObject("valid");
        JsonObject answer = parse(valid.get("answer_json").getAsString());
        List<String> customIds = entry.list("custom_ids").asList().stream().map(JsonElement::getAsString).toList();
        JobFile job = JobFile.sealed(Vectors.view(entry.value(), entry.text("signing_key")),
                new JobFile.ResultKey(Suite.named(key.get("suite").getAsString()), b64(key.get("public_b64").getAsString()),
                        external == null ? hex(key.get("seed_hex").getAsString()) : null, external),
                epoch.get("seal_not_after").getAsLong(), epoch.get("open_not_after").getAsLong(),
                new SealingEvidence(b64(answer.get("document").getAsString()), answer.get("att").getAsString(),
                        utf8(valid.get("custody_list_json").getAsString()), utf8(valid.get("custody_bundle_json").getAsString())),
                JobPlace.bodyName(world.file()), null, customIds);
        Files.write(world.file(), job.checkedBytes());
        Files.writeString(world.body(), entry.text("create_body_json"));
        return world;
    }

    private static JsonElement member(String object, String name) {
        JsonElement value = parse(object).get(name);
        return value == null ? JsonNull.INSTANCE : value;
    }

    private static JsonElement orNull(JsonObject value) {
        return value == null ? JsonNull.INSTANCE : value;
    }

    /** A Pool job that the gateway's own code made, from its two files to its last answer. */
    static void poolJob(Case entry, Path folder) throws Exception {
        assertThat(entry.value().keySet()).containsExactly("name", "kind", "batch_id", "header_b64", "header_hash_hex",
                "enc_b64", "count", "epoch", "signing_key", "result_key", "api_key_preimage", "custom_ids", "create_body_json",
                "create_response_json", "running_response_json", "read_response_json", "runs_in_store", "expect");
        JsonObject expect = entry.object("expect");
        assertThat(expect.keySet()).containsExactly("running", "status", "completed", "failed", "usage", "created_at",
                "finalized_at", "ended_at", "answers");
        String suite = entry.object("result_key").get("suite").getAsString();
        boolean opens = suite.equals(Vectors.X25519);
        if (!opens) {
            // Without ML-KEM-768 the library takes no job file with this key's seed. With the key kept
            // elsewhere it takes every step but the opening of the answers.
            refused("xwing_unavailable", () -> held(entry, Files.createDirectory(folder.resolve("unwritten")), null));
        }
        created(entry, held(entry, Files.createDirectory(folder.resolve("created")), opens ? null : "kept elsewhere"));
        World world = held(entry, folder, opens ? null : "kept elsewhere");
        String id = entry.text("batch_id");
        SealedBatchJob job = world.batches().open(world.file());
        assertThat(job.getId()).isEqualTo(id);
        assertThat(job.getResultSuite()).isEqualTo(suite);
        assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
        followed(entry, world);
        results(entry, world, opens);
        assertThat(world.gateway.asked).hasSize(4).containsOnly("GET /api/beta/batches/" + id);
        assertThat(world.gateway.readAnswers).isEmpty();
    }

    /** The stored create goes out as the case has it, and the case's own answer settles it. */
    private static void created(Case entry, World world) throws Exception {
        world.gateway.createAnswers.add(always(reply(202, entry.text("create_response_json"))));
        SealedBatchJob job = world.again();
        assertThat(job.getId()).isEqualTo(entry.text("batch_id"));
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.gateway.asked).containsExactly(StandInGateway.CREATE);
        assertThat(string(world.sent(0))).isEqualTo(entry.text("create_body_json"));
        JsonObject seal = parse(entry.text("create_response_json")).getAsJsonObject("seal");
        assertThat(world.stored().get("receipt")).isEqualTo(seal.get("receipt"));
        assertThat(world.body()).doesNotExist();
    }

    /** While it runs, and until it has ended. */
    private static void followed(Case entry, World world) throws Exception {
        JsonObject expect = entry.object("expect");
        world.gateway.readAnswers.add(always(reply(200, entry.text("running_response_json"))));
        SealedBatchStatus status = world.batches().open(world.file()).refresh();
        JsonObject running = expect.getAsJsonObject("running");
        assertThat(status.getStatus()).isEqualTo(running.get("status").getAsString());
        assertThat(status.isEnded()).isFalse();
        assertThat(status.getSummary()).isNull();
        assertThat(status.isReceiptVerified()).isTrue();
        assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(status.getRequestCounts()).isEqualTo(parse("{\"total\":" + entry.number("count") + ",\"completed\":"
                + running.get("completed") + ",\"failed\":" + running.get("failed") + "}"));
        JsonObject seal = parse(entry.text("create_response_json")).getAsJsonObject("seal");
        assertThat(world.stored().get("receipt")).isEqualTo(seal.get("receipt"));
        assertThat(seal.get("header_hash").getAsString()).isEqualTo(entry.text("header_hash_hex"));
        assertThat(world.body()).doesNotExist();
        // `await` goes on past such a read, and ends on the signed summary.
        world.gateway.readAnswers.add(always(reply(200, entry.text("running_response_json"))));
        world.gateway.readAnswers.add(always(reply(200, entry.text("read_response_json"))));
        SealedBatchJob again = world.batches().open(world.file());
        SealedBatchStatus last = again.await(Duration.ofHours(1));
        assertThat(world.time.pauses).hasSize(1);
        assertThat(last.isEnded()).isTrue();
        assertThat(last.getStatus()).isEqualTo(expect.get("status").getAsString());
        SealedBatchSummary summary = last.getSummary();
        JsonObject usage = expect.getAsJsonObject("usage");
        assertThat(summary).hasToString("SealedBatchSummary{status=" + expect.get("status").getAsString() + ", count="
                + entry.number("count") + ", completed=" + expect.get("completed") + ", failed=" + expect.get("failed")
                + ", createdAt=" + expect.get("created_at") + ", finalizedAt=" + expect.get("finalized_at") + ", endedAt="
                + expect.get("ended_at") + ", usage=" + summary.getUsage() + "}");
        assertThat(summary.getUsage()).usingRecursiveComparison().isEqualTo(new com.trustedrouter.batches.SealedBatchUsage(
                usage.get("prompt_tokens").getAsLong(), usage.get("completion_tokens").getAsLong(),
                usage.get("cost_microdollars").getAsLong(), false));
        assertThat(again.verify(utf8(entry.text("read_response_json")))).hasToString(summary.toString());
    }

    /** One answer for each request, from the run that the summary names for it. */
    private static void results(Case entry, World world, boolean opens) throws Exception {
        world.gateway.readAnswers.add(always(reply(200, entry.text("read_response_json"))));
        SealedBatchJob job = world.batches().open(world.file());
        if (!opens) {
            refused("result_key_missing", job::results);
            return;
        }
        List<SealedBatchResult> results = all(job.results());
        List<Case> answers = Vectors.cases(entry.object("expect").get("answers"));
        assertThat(results).hasSameSizeAs(answers);
        for (int at = 0; at < answers.size(); at++) {
            SealedBatchResult result = results.get(at);
            Case answer = answers.get(at);
            String plaintext = answer.text("plaintext");
            assertThat(result.getIndex()).isEqualTo(answer.number("index")).isEqualTo(at);
            assertThat(result.getCustomId()).isEqualTo(answer.text("custom_id"))
                    .isEqualTo(entry.list("custom_ids").get(at).getAsString());
            assertThat(result.getRun()).isEqualTo(answer.text("run"));
            assertThat(entry.list("runs_in_store").get(at).getAsJsonArray().asList().stream().map(JsonElement::getAsString))
                    .contains(result.getRun());
            assertThat(string(result.getPlaintext())).isEqualTo(plaintext);
            assertThat(orNull(result.getResponse())).isEqualTo(member(plaintext, "response"));
            assertThat(orNull(result.getError())).isEqualTo(member(plaintext, "error"));
        }
        assertThat(results.stream().filter(result -> result.getError() != null).count())
                .isEqualTo(entry.object("expect").get("failed").getAsLong());
    }
}
