package com.trustedrouter.internal.batches;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchResults;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.internal.SingleSender.Reply;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** A program that reads a batch in a process with little memory, and says one line for each thing that came of it. */
final class SmallHeapProgram {
    /** Less than an answer that fills a limit takes by itself: 14 MiB for its values, and 15 for its bytes. */
    private static final long LITTLE = 5 << 20;
    /** The reads of one part, of which the first is one of the job's own batch. */
    private static final List<Held> HELD = new ArrayList<>();

    /** What is in use when a read of this batch begins, once all is cleared away that nobody holds any more. */
    private record Held(String batchId, long bytes) {}

    private SmallHeapProgram() {}

    /** @param given the gateway's base URL and, unless it is only to say its limits, the job file and what to do */
    public static void main(String[] given) throws IOException {
        LiveGateway live = new LiveGateway(
                new Transport(TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(given[0]).build()).singleSender());
        if (given.length == 1) {
            say(live.readLimit() + " " + live.readMemory() + " " + JobFile.Limits.OPENED.memory());
            return;
        }
        Gateway noting = new AnotherGateway(live) {
            @Override
            public Reply read(BatchView view) throws IOException {
                System.gc();
                HELD.add(new Held(view.batchId, Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()));
                return super.read(view);
            }
        };
        Batches batches = new Batches(BatchRuntime.withoutProductionTrust(new World.Time(), noting, null));
        SealedBatchJob job = batches.open(Path.of(given[1]));
        for (String part : List.of(given).subList(2, given.length)) {
            switch (part) {
                case "refresh" -> say(part + told(job.refresh()));
                case "await" -> say(part + told(job.await(Duration.ofDays(1))));
                case "refused" -> refused(job);
                case "saved" -> say(part + " " + job.refresh().getState());
                case "results" -> results(job.results());
                default -> say("verified " + job.verify(Files.readAllBytes(Path.of(part))).getCount());
            }
        }
    }

    private static void say(String line) { System.out.println(line); }

    private static String told(SealedBatchStatus status) {
        return " " + status.getStatus() + " " + status.getReplaced().getEvidence() + held();
    }

    private static void refused(SealedBatchJob job) throws IOException {
        try {
            job.refresh();
        } catch (SealedCheckException error) {
            say("refused " + error.getReason() + " " + error.getReplaced().getEvidence() + held());
        }
    }

    /** As a program goes through them that holds one result until it has the next. */
    private static void results(SealedBatchResults results) throws IOException {
        for (SealedBatchResult one = results.read(); one != null; one = results.read()) {
            say("result " + one.getIndex() + (one.getResponse() == null ? "" : " with values"));
        }
        HELD.clear();
    }

    /** Says when more was in use at a later read of a part than at its first, unless that is little. */
    private static String held() {
        StringBuilder said = new StringBuilder();
        for (Held later : HELD) {
            long more = later.bytes - HELD.get(0).bytes;
            if (more > LITTLE) {
                said.append(later.batchId.equals(HELD.get(0).batchId) ? ", with " + more + " bytes held at the next read"
                        : ", with something held while the replaced batch was read");
            }
        }
        HELD.clear();
        return said.toString();
    }
}
