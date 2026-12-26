package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Refusals.uncertain;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A process that ends between a batch's first file and its last answer, wherever that is. A new process goes on from
 * the job file with the same bytes, and there is one batch.
 */
@Timeout(120)
class EndedProcessTest {
    private static final String JOB = "orders.sealed.json";
    private static final String BODY = "orders.sealed.body";
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;

    @BeforeEach
    void begin() throws IOException { anotherWorld("first"); }

    private void anotherWorld(String name) throws IOException {
        world = new World(Files.createDirectory(folder.resolve(name)));
        gateway = world.gateway;
    }

    // --- at every step --------------------------------------------------------------------------------------------------

    private interface Part {
        void run(Batches batches) throws Exception;
    }

    /** What the ended process may have left under names that are not private. */
    private Set<String> named() {
        return world.names().stream().filter(name -> !name.endsWith(".tmp")).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Goes on where the ended process was: from the job file when there is one, and with a new batch when nothing was sent. */
    private void aNewProcessGoesOn(String step) throws IOException {
        world.time.disk = Disk.SYSTEM;
        gateway.createAnswers.clear();
        gateway.readAnswers.clear();
        Set<String> named = named();
        boolean sent = !gateway.bodies.isEmpty();
        SealedBatchJob job;
        if (named.contains(JOB) && Files.size(world.file()) > 0) {
            boolean accepted = world.stored().get("state").getAsString().equals("accepted");
            if (!accepted) { assertThat(named).as(step).containsExactly(BODY, JOB); }
            job = world.again();
        } else {
            // Either name can be there alone, or empty. In none of these cases had anything been sent.
            assertThat(sent).as(step).isFalse();
            refused(named.contains(JOB) ? "job_file_empty" : "job_file_missing", world::again);
            for (String name : named) {
                boolean empty = Files.size(world.file(name)) == 0;
                refused(named.contains(JOB) || empty ? "job_file_empty" : "job_file_exists", world::create);
            }
            for (String name : named) { Files.delete(world.file(name)); }
            job = world.create();
        }
        assertThat(job.getState()).as(step).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.stored().get("state").getAsString()).as(step).isEqualTo("accepted");
        assertThat(gateway.jobs.keySet()).as(step).containsExactly(job.getId());
        assertThat(gateway.bodies).as(step).allSatisfy(body -> assertThat(body).isEqualTo(world.sent(0)));
        world.held().ended = true;
        assertThat(VectorJobs.all(job.results())).as(step).hasSize(3);
    }

    /** Ends the process at each step of a part in its turn. It gives the names of the steps. */
    private List<String> endsAtEveryStep(String name, boolean links, Part before, Part part) throws Exception {
        for (int at = 1; ; at++) {
            anotherWorld(name + at);
            before.run(world.batches());
            int last = at;
            Ending ending = new Ending((number, step) -> number == last, () -> { }, links);
            Batches batches = ending.batches(world, gateway);
            Throwable thrown = catchThrowable(() -> part.run(batches));
            if (ending.steps.size() < at) {
                assertThat(thrown).isNull();
                assertThat(named()).containsExactly(JOB);
                return ending.steps;
            }
            assertThat(thrown).isInstanceOf(Ending.Ended.class);
            aNewProcessGoesOn(name + " " + at + " " + ending.steps.get(at - 1));
        }
    }

    private void lostAfterItWasStored(Batches batches) {
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            return Reply.none("SocketException");
        });
        uncertain(world, "no_answer", 0, "", () -> batches.create(world.orders().timeout(Duration.ZERO).build()));
    }

    @Test
    void aCreateThatEndsAnywhereLeavesNothingThatWasSentOrAWholeJob() throws Exception {
        List<String> steps = endsAtEveryStep("links", true, batches -> { }, batches -> batches.create(world.orders().build()));
        assertThat(steps).contains("with the key's answer", "in the middle of the content", "named " + BODY, "named " + JOB,
                "before the create", "with the create's answer", "after the move to " + JOB, "after the move to temporary");
        assertThat(steps.indexOf("named " + BODY)).isLessThan(steps.indexOf("named " + JOB));
        assertThat(steps.subList(steps.indexOf("named " + JOB), steps.indexOf("before the create")).contains("synced"))
                .isEqualTo(!Disk.SYSTEM.isWindows());
    }

    @Test
    void soItIsWhereThereAreNoHardLinks() throws Exception {
        List<String> steps = endsAtEveryStep("none", false, batches -> { }, batches -> batches.create(world.orders().build()));
        assertThat(steps).contains("after the file " + BODY, "after the move to " + BODY, "after the file " + JOB,
                "after the move to " + JOB);
    }

    @Test
    void aStoredCreateThatEndsAnywhereCanGoAgain() throws Exception {
        List<String> steps = endsAtEveryStep("stored", true, this::lostAfterItWasStored, batches -> batches.create(world.file()));
        assertThat(steps).contains("before the create", "with the create's answer", "after the move to " + JOB);
    }

    @Test
    void aReadThatEndsWhileItSettlesTheCreateSettlesItAgain() throws Exception {
        List<String> steps = endsAtEveryStep("read", true, this::lostAfterItWasStored,
                batches -> batches.open(world.file()).refresh());
        assertThat(steps).contains("with the read's answer", "after the move to " + JOB).doesNotContain("before the create");
    }

    @Test
    void aRefusalThatIsNotWrittenDownWholeIsAskedForAgain() throws Exception {
        List<String> steps = endsAtEveryStep("refused", true, this::lostAfterItWasStored, batches -> {
            gateway.createAnswers.add((body, view) -> gateway.refusal(body, Holder.AS_IT_IS));
            gateway.readAnswers.add(always(refuse(404, "not_found")));
            Throwable thrown = catchThrowable(() -> batches.create(world.file()));
            if (thrown instanceof Ending.Ended ended) { throw ended; }
            assertThat(world.stored().get("state").getAsString()).isEqualTo("refused");
            batches.create(world.file());
        });
        assertThat(steps.stream().filter(("after the move to " + JOB)::equals)).hasSize(2);
    }

    // --- in a process of its own -----------------------------------------------------------------------------------------

    /** The stand-in gateway for another process. When a create arrives, {@code onCreate} runs before its answer. */
    private MockWebServer served() throws IOException {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String line = request.getMethod() + " " + request.getPath();
                try {
                    if (line.equals("GET " + EndingProgram.KEYS)) {
                        return new MockResponse().setBody(new Buffer().write(Holder.json(gateway.epoch.keySet())));
                    }
                    Reply reply = line.equals(KEY) ? gateway.sealingKey()
                            : line.equals(CREATE) ? gateway.create(request.getBody().readByteArray())
                            : gateway.read(world.held().view);
                    return new MockResponse().setResponseCode(reply.status()).setBody(new Buffer().write(reply.body()));
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        });
        server.start();
        return server;
    }

    /** Starts the program, with everything that it says in a file that a failure shows. */
    private Process started(MockWebServer server, String part, String last) throws IOException {
        ProcessBuilder program = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xshare:auto",
                EndingProgram.class.getName(), server.url("/v1").toString(), world.folder.toString(), part, last);
        // Too long for a command line on Windows.
        program.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        File said = folder.resolve("said.txt").toFile();
        return program.redirectErrorStream(true).redirectOutput(said).start();
    }

    private void endedBy(Process process, boolean itself) throws Exception {
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        String said = Files.readString(folder.resolve("said.txt"));
        assertThat(process.exitValue() == EndingProgram.ENDED).as(said).isEqualTo(itself);
    }

    @Test
    void aProcessThatReallyEndsLeavesTheSame() throws Exception {
        for (String last : List.of("named " + BODY, "named " + JOB, "before the create", "with the create's answer",
                "after the move to " + JOB)) {
            anotherWorld(last.replace(' ', '-'));
            try (MockWebServer server = served()) {
                endedBy(started(server, "create", last), true);
            }
            assertThat(gateway.bodies).as(last).hasSize(last.startsWith("named") || last.startsWith("before") ? 0 : 1);
            aNewProcessGoesOn(last);
        }
    }

    /** From outside, as a system that is short of memory does, while the create is under way. */
    @Test
    void aProcessThatIsStoppedWhileItsCreateIsUnderWayLeavesAWholeJob() throws Exception {
        Process[] running = new Process[1];
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            running[0].destroyForcibly().waitFor();
            return Reply.answer(500, null, new byte[0]);
        });
        try (MockWebServer server = served()) {
            running[0] = started(server, "create", "never");
            endedBy(running[0], false);
        }
        assertThat(named()).containsExactly(BODY, JOB);
        aNewProcessGoesOn("stopped");
        assertThat(gateway.bodies).hasSize(2);
    }

    @Test
    void theAnswersCanBeReadAgainAfterAProcessThatEndedAtTheFirst() throws Exception {
        world.create();
        world.held().ended = true;
        try (MockWebServer server = served()) {
            endedBy(started(server, "results", "never"), true);
        }
        assertThat(VectorJobs.all(world.batches().open(world.file()).results())).hasSize(3);
    }
}
