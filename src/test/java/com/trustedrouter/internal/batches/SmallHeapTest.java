package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.finished;
import static com.trustedrouter.internal.batches.StandInGateway.running;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.trustedrouter.internal.SingleSender.Reply;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The limits of a read are shares of the memory that the process may use. Here a process has 128 MiB, and each read has
 * as many bytes and as many values as it may have there. The process does with them all that the library does with a read:
 * it does not run out of memory, and it holds nothing of one read when the next one comes.
 */
@Timeout(300)
class SmallHeapTest {
    @TempDir
    Path folder;
    private World world;
    /** The limits of the process, as it says them itself: a part of its memory can be out of reach of its programs. */
    private int bytes;
    private long memory;

    /** What the program said, one line for each thing that it has done. */
    private List<String> said(String collector, String... given) throws Exception {
        Path said = folder.resolve("said.txt");
        Process process = OwnProcess.start(said, List.of("-Xmx128m", collector), SmallHeapProgram.class, given);
        assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
        String text = Files.readString(said);
        assertThat(process.exitValue()).as(text).isZero();
        return text.lines().toList();
    }

    /** This answer, brought to both limits: with a list of zeros under a name, and with a text that nobody reads. */
    private Reply filled(JsonObject answer, String zeros) {
        String read = answer.toString();
        // The memory for the values without any zero, and with a text that takes all the bytes. For a zero it is 99 more:
        // it takes 101, and two bytes from the text.
        long without = StandInGateway.memoryOf(answer) - read.length() + 689 + bytes;
        int count = (int) Math.max(1, (memory - without) / 99);
        String list = ",\"" + zeros + "\":[0" + ",0".repeat(count - 1) + "],\"text\":\"";
        long room = Math.min(0, memory - without - 99L * count);
        int rest = (int) (bytes - (read.length() - 1) - list.length() - 2 + room);
        byte[] raw = Vectors.utf8(read.substring(0, read.length() - 1) + list + "x".repeat(rest) + "\"}");
        assertThat(raw.length).isBetween(bytes - 20_000, bytes);
        assertThat(StrictJson.read(raw, StrictJson.MAX_VALUES, memory)).isNotNull();
        assertThat(StrictJson.read(raw, StrictJson.MAX_VALUES, memory - 101)).isNull();
        return Reply.answer(200, null, raw);
    }

    /** One answer that takes what these leave of a read, other than room for its zeros. */
    private JsonObject largest(StandInGateway.Job job, Holder.Signer by, JsonArray before) {
        int left = bytes - before.toString().length() - (int) ((memory - bytes) / 99 * 2) - 20_000;
        String text = "{\"custom_id\":\"last\",\"response\":{\"text\":\"" + "x".repeat(left / 4 * 3) + "\"},\"error\":null}";
        return StandInGateway.answerOf(job, before.size(), by, "", text, job.view.parsed.resultPublic);
    }

    /** An answer that has as many values as it can have beside its text. */
    private JsonObject many(StandInGateway.Job job, Holder.Signer by, int index) {
        String start = "{\"custom_id\":\"many\",\"response\":{\"all\":[0";
        String end = "]},\"error\":null}";
        long alone = StandInGateway.memoryOf(Vectors.parse(start + end)) + start.length() + end.length();
        String text = start + ",0".repeat((int) ((memory - alone) / 103)) + end;
        assertThat(StrictJson.read(Vectors.utf8(text), Integer.MAX_VALUE, memory - text.length())).isNotNull();
        assertThat(StrictJson.read(Vectors.utf8(text), Integer.MAX_VALUE, memory - text.length() - 103)).isNull();
        return StandInGateway.answerOf(job, index, by, "", text, job.view.parsed.resultPublic);
    }

    /** Two answers with many values, and one that is as large as it can be beside them. */
    private JsonArray three(StandInGateway.Job job, Holder.Signer by) {
        JsonArray answers = new JsonArray();
        for (int index = 0; index < 2; index++) { answers.add(many(job, by, index)); }
        answers.add(largest(job, by, answers));
        return answers;
    }

    private void readsTheLargest(String collector) throws Exception {
        world = new World(folder);
        World.Given first = world.sealed("first.json", List.of("{}"), null, null, null);
        World.Given second = world.sealed("second.json", World.ORDERS, null, null,
                new JobFile.Replaces(first.batch().view, "first.json"));
        try (StandInServer server = new StandInServer(world)) {
            String[] limits = said(collector, server.url()).get(0).split(" ");
            bytes = Integer.parseInt(limits[0]);
            memory = Long.parseLong(limits[1]);
            assertThat(Math.min(bytes, memory)).isGreaterThan(15 << 20);

            StandInGateway.Job old = first.batch();
            StandInGateway.Job job = second.batch();
            Holder.Signer other = new Holder().signer;
            JsonArray one = new JsonArray();
            one.add(largest(old, old.by, one));
            // Of the replaced batch only the one answer is genuine, so everything else in the read is looked at before it.
            Reply replaced = filled(finished(old, world.gateway.summaryOf(old, other, Holder.AS_IT_IS), one), "unknown");
            Reply runs = filled(running(job), "request_counts");
            Reply ended = filled(finished(job, world.gateway.summaryOf(job), three(job, job.by)), "unknown");
            Reply unsigned = filled(finished(job, world.gateway.summaryOf(job, other, Holder.AS_IT_IS), three(job, other)), "unknown");
            Path saved = folder.resolve("saved.json");
            Files.write(saved, ended.body());
            for (Reply reply : List.of(runs, replaced, unsigned, replaced, runs, replaced, ended, replaced, ended)) {
                world.gateway.readAnswers.add(always(reply));
            }
            assertThat(said(collector, server.url(), world.file("second.json").toString(), "refresh", "refused", "await",
                    "results", saved.toString())).containsExactly(
                    "refresh in_progress answer",
                    "refused summary_signature answer",
                    "await completed answer",
                    "result 0 with values", "result 1 with values", "result 2 with values",
                    "verified 3");
            assertThat(world.gateway.readAnswers).isEmpty();
        }
    }

    @Test
    void theLargestReadsFitWithTheUsualCollector() throws Exception {
        readsTheLargest("-XX:+UseG1GC");
    }

    @Test
    void theLargestReadsFitWithTheCollectorOfSmallMachines() throws Exception {
        readsTheLargest("-XX:+UseSerialGC");
    }
}
