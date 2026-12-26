package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.string;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchState;
import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The job file's own rules, beside the shared vectors: each case changes one thing in a file that is whole. */
class JobFileTest {
    static String textOf(String variant) {
        return Vectors.cases("job-file.json", "cases").stream().filter(entry -> entry.text("variant").equals(variant))
                .findFirst().orElseThrow().text("job_file_json");
    }

    static JobFile sealed() throws Exception {
        return JobFile.decode(utf8(textOf("x25519_sealed")));
    }

    static JobFile accepted() throws Exception {
        return JobFile.decode(utf8(textOf("x25519_accepted")));
    }

    private static byte[] changed(String variant, Consumer<JsonObject> edit) {
        JsonObject document = Vectors.parse(textOf(variant));
        edit.accept(document);
        byte[] raw = utf8(document.toString());
        assertThat(string(raw)).isNotEqualTo(textOf(variant));
        return raw;
    }

    private static void refusedFor(String variant, String detail, Consumer<JsonObject> edit) {
        refused("job_file_invalid", detail, variant, () -> JobFile.decode(changed(variant, edit)));
    }

    private static void mismatched(String variant, String detail, Consumer<JsonObject> edit) {
        refused("job_file_mismatch", detail, variant, () -> JobFile.decode(changed(variant, edit)));
    }

    private static final String SEALED = "x25519_sealed";
    private static final String REFUSED = "x25519_refused";

    @Test
    void theFileOfTheseTestsIsTaken() throws Exception {
        assertThat(string(sealed().encode())).isEqualTo(textOf(SEALED));
        assertThat(sealed().state).isEqualTo(SealedBatchState.SEALED);
    }

    @Test
    void aFormThatIsWrongInOneMemberIsRefused() {
        refused("job_file_invalid", "whole number", "", () -> JobFile.decode(
                utf8(textOf(SEALED).replace("\"count\":3", "\"count\":3.0"))));
        refusedFor(SEALED, "result_key must hold", d -> d.getAsJsonObject("result_key").addProperty("note", "x"));
        refusedFor(SEALED, "exactly one", d -> d.getAsJsonObject("result_key").remove("private_seed"));
        refusedFor(SEALED, "exactly one", d -> d.getAsJsonObject("result_key").addProperty("external", "x"));
        refusedFor("x25519_external", "external", d -> d.getAsJsonObject("result_key").addProperty("external", ""));
        refusedFor(SEALED, "32 bytes", d -> d.getAsJsonObject("result_key").addProperty("private_seed", "AAAA"));
        refusedFor(SEALED, "suite", d -> d.getAsJsonObject("result_key").addProperty("suite", "other"));
        refusedFor(SEALED, "whole number", d -> d.getAsJsonObject("epoch").addProperty("seal_not_after", "1"));
        refusedFor(SEALED, "hex digits", d -> d.getAsJsonObject("epoch").addProperty("id", "A".repeat(32)));
        refusedFor(SEALED, "att", d -> d.getAsJsonObject("key_evidence").addProperty("att", ""));
        refusedFor(SEALED, "not a sealing-key document", d -> d.getAsJsonObject("key_evidence").addProperty("document", "e30="));
        refusedFor(SEALED, "standard base64", d -> d.addProperty("enc", d.get("enc").getAsString().replaceAll("=+$", "")));
        refusedFor(SEALED, "batch_id must be a string", d -> d.addProperty("batch_id", 1));
        refusedFor(SEALED, "not a sealed batch's", d -> d.addProperty("enc", Bytes.base64(new byte[33])));
        refusedFor(SEALED, "must be an object", d -> d.addProperty("epoch", 1));
        refusedFor(SEALED, "custom_ids", d -> {
            JsonArray ids = new JsonArray();
            ids.add("a");
            ids.add(1);
            ids.add("c");
            d.add("custom_ids", ids);
        });
        refusedFor(SEALED, "custom_ids", d -> d.addProperty("custom_ids", "abc"));
        refusedFor("x25519_replaces", "job_file", d -> d.getAsJsonObject("replaces").addProperty("job_file", ""));
        refusedFor("x25519_replaces", "header and enc", d -> d.getAsJsonObject("replaces").addProperty("header", "AAAA"));
        refusedFor("x25519_replaces", "header and enc", d -> d.getAsJsonObject("replaces").addProperty("batch_id", "x"));
    }

    @Test
    void theBodyIsABareNameBesideTheJobFile() {
        for (String name : List.of("", ".", "..", "../orders.sealed.body", "a\\b", "a\0b", "/etc/x")) {
            refusedFor(SEALED, "bare file name", d -> d.addProperty("body", name));
        }
    }

    @Test
    void aStateAgreesWithWhatTheFileHolds() {
        refusedFor(SEALED, "state must be", d -> d.addProperty("state", "Accepted"));
        refusedFor(SEALED, "state must be", d -> d.addProperty("state", 1));
        refusedFor(SEALED, "a sealed job file", d -> d.remove("body"));
        refusedFor(REFUSED, "a refused job file", d -> d.remove("body"));
        refusedFor(REFUSED, "a refused job file",
                d -> d.add("receipt", Vectors.parse(textOf("x25519_accepted")).get("receipt")));
        refusedFor(REFUSED, "one spelling", d -> d.addProperty("refusal",
                Bytes.base64(utf8(string(b64(d.get("refusal").getAsString())).replaceFirst(",", ", ")))));
        mismatched(REFUSED, "another epoch", d -> d.addProperty("refusal",
                Bytes.base64(utf8(string(b64(d.get("refusal").getAsString())).replaceFirst("\"epoch\":\".", "\"epoch\":\"f")))));
    }

    @Test
    void theEpochIsTheOneOfTheDocument() {
        mismatched(SEALED, "not named", d -> d.getAsJsonObject("epoch").addProperty("id", "0".repeat(32)));
        mismatched(SEALED, "result_signing_key", d -> d.getAsJsonObject("epoch").addProperty("result_signing_key",
                Bytes.base64(new byte[32])));
        mismatched(SEALED, "times", d -> d.getAsJsonObject("epoch").addProperty("open_not_after", 1));
        mismatched(SEALED, "does not match its key_id", d -> {
            JsonObject evidence = d.getAsJsonObject("key_evidence");
            JsonObject document = Vectors.parse(string(b64(evidence.get("document").getAsString())));
            for (JsonElement epoch : document.getAsJsonArray("epochs")) {
                for (JsonElement key : epoch.getAsJsonObject().getAsJsonArray("keys")) {
                    key.getAsJsonObject().addProperty("public_key", Bytes.base64(new byte[32]));
                }
            }
            evidence.addProperty("document", Bytes.base64(utf8(document.toString())));
        });
    }

    @Test
    void aFileThatDoesNotParseGivesNothingOfItself() {
        byte[] raw = utf8(textOf(SEALED));
        String seed = Vectors.parse(string(raw)).getAsJsonObject("result_key").get("private_seed").getAsString();
        assertThat(string(raw)).contains(seed);
        for (byte[] damaged : List.of(Arrays.copyOf(raw, raw.length - 1), Bytes.concat(utf8("\ufeff"), raw),
                Bytes.concat(Arrays.copyOf(raw, 40), new byte[] {(byte) 0xff}, Arrays.copyOfRange(raw, 40, raw.length)))) {
            SealedBatchException error = refused("job_file_invalid", "not JSON", "", () -> JobFile.decode(damaged));
            StringWriter shown = new StringWriter();
            error.printStackTrace(new PrintWriter(shown));
            assertThat(shown + " " + error.getPayload()).doesNotContain(seed);
            assertThat(error).hasNoCause();
        }
        refused("job_file_invalid", "an object", "", () -> JobFile.decode(utf8("[]")));
        refused("job_file_invalid", "too large", "", () -> JobFile.decode(new byte[JobFile.MAX_BYTES + 1]));
    }

    @Test
    void anotherVersionIsRefusedBeforeAnythingElse() {
        refused("job_file_version", "version 7, newer than this library's version 1", "", () -> JobFile.decode(utf8("{\"v\":7}")));
        for (String other : List.of("1e0", "1.0", "0", "true", "null", "\"1\"", "-1", "9007199254740993")) {
            refused("job_file_version", "reads job files of version 1", other, () -> JobFile.decode(utf8("{\"v\":" + other + "}")));
        }
        refused("job_file_invalid", "must hold v, batch_id", "", () -> JobFile.decode(utf8("{}")));
    }

    @Test
    void aJobThatWouldNotOpenAgainIsNotWritten() throws Exception {
        JobFile job = sealed();
        JobFile.ResultKey nameless = new JobFile.ResultKey(job.resultKey.suite, job.resultKey.publicHalf, null, "");
        refused("job_file_invalid", "would not reopen", "", () -> JobFile.sealed(job.view, nameless, job.sealNotAfter,
                job.openNotAfter, job.evidence, job.body, null, null).checkedBytes());
        refused("job_file_mismatch", "would not reopen", "", () -> JobFile.sealed(job.view, job.resultKey,
                job.sealNotAfter + 1, job.openNotAfter, job.evidence, job.body, null, null).checkedBytes());
        refused("job_file_invalid", "would not reopen", "", () -> job.accepted(Bytes.base64(new byte[64])).checkedBytes());
        refused("job_file_invalid", "would not reopen", "", () -> JobFile.sealed(job.view, job.resultKey,
                job.sealNotAfter, job.openNotAfter, job.evidence, "a/b", null, null).checkedBytes());
    }

    @Test
    void acceptedAndRefusedKeepWhatTheJobHas() throws Exception {
        JobFile job = sealed();
        JobFile accepted = job.accepted(accepted().receipt);
        assertThat(accepted.body).isNull();
        assertThat(string(accepted.encode())).isEqualTo(textOf("x25519_accepted"));
        JobFile refused = job.refused(JobFile.decode(utf8(textOf(REFUSED))).refusal);
        assertThat(string(refused.encode())).isEqualTo(textOf(REFUSED));
        assertThat(refused.accepted(null).refusal).isNull();
        assertThat(JobFile.decode(accepted.accepted(null).checkedBytes()).receipt).isNull();
    }

    @Test
    void nothingThatHoldsTheSeedShowsItOrIsSerializable() throws Exception {
        JobFile job = sealed();
        String seed = Bytes.base64(job.resultKey.seed);
        String hex = Bytes.hex(job.resultKey.seed);
        for (Object held : List.of(job, job.resultKey, job.view, job.evidence, new JobFiles.Changed(job, job),
                new JobFile.Replaces(job.view, "x"), Opener.withSeed(Suite.X25519, job.resultKey.seed),
                Hpke.KeyPair.fromSeed(job.resultKey.seed))) {
            assertThat(held.toString().toLowerCase(Locale.ROOT)).as(held.getClass().getName())
                    .doesNotContain(seed.toLowerCase(Locale.ROOT)).doesNotContain(hex)
                    .doesNotContain(Arrays.toString(job.resultKey.seed));
            assertThat(held).isNotInstanceOf(Serializable.class);
        }
    }
}
