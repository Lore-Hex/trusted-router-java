package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.SealedBatchJob;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A gateway, a client of it that goes by a stand-in for the Sigstore library, a folder for its files, and a time of
 * its own: a pause moves it at once, and is noted.
 */
final class World {
    static final String ENDPOINT = "/v1/chat/completions";
    static final String MODEL = "unit/model";
    static final List<String> ORDERS = List.of(
            "{\"custom_id\":\"first\",\"body\":{\"messages\":[{\"role\":\"user\",\"content\":\"Hello.\"}]}}",
            "{\"custom_id\":\"second\",\"body\":{\"messages\":[{\"role\":\"user\",\"content\":\"Bonjour, caf\u00e9.\"}]}}",
            "{\"custom_id\":\"third\",\"body\":{\"messages\":[],\"temperature\":0.5}}");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A machine whose time a test moves. */
    static final class Time extends Machine {
        long unix = Holder.NOW;
        long now = 7;
        /** By how much each pause ends too late. */
        long late;
        final List<Long> pauses = new ArrayList<>();
        Disk disk = Disk.SYSTEM;
        SecureRandom random = RANDOM;
        JobFile.Limits limits = JobFile.Limits.OPENED;
        long memory = StrictJson.MAX_MEMORY;

        @Override
        long now() { return unix; }

        @Override
        long elapsed() { return now; }

        @Override
        void pause(long millis) throws IOException {
            requireRunning();
            pauses.add(millis);
            now += millis + late;
        }

        @Override
        SecureRandom random() { return random; }

        @Override
        Disk disk() { return disk; }

        @Override
        JobFile.Limits jobFileLimits() { return limits; }

        @Override
        long memory() { return memory; }
    }

    /** One job, with what its gateway holds of it. */
    record Given(SealedBatchJob job, StandInGateway.Job batch) {}

    private static final Authority AUTHORITY = new Authority();
    private static final byte[] LIST = new Holder().list();
    private static final byte[] BUNDLE = Holder.json(AUTHORITY.bundle(LIST));

    final StandInGateway gateway = new StandInGateway();
    final Time time = new Time();
    final Path folder;
    /** What Google answers. */
    Supplier<byte[]> keySet = () -> Holder.json(gateway.epoch.keySet());
    /** Production's check of the sealing key, on what this world's trust hosts and Google answer. */
    RecipientChecker checker = new ProductionChecker(time, () -> this::evidence, () -> StandInSigstore.of(AUTHORITY), 30_000);

    World(Path folder) throws IOException {
        // Without links on the way, so that the paths in errors are the ones here.
        this.folder = folder.toRealPath();
    }

    private byte[] evidence(String url, int limit) {
        if (url.endsWith(ProductionChecker.LIST_PATH)) { return LIST; }
        return url.endsWith(ProductionChecker.BUNDLE_PATH) ? BUNDLE : keySet.get();
    }

    Batches batches() {
        return new Batches(BatchRuntime.withoutProductionTrust(time, gateway, checker));
    }

    // --- creates --------------------------------------------------------------------------------------------------------

    /** The requests of these JSON texts. */
    static List<BatchRequest> requests(List<String> items) {
        return items.stream().map(Vectors::parse)
                .map(item -> BatchRequest.of(item.get("custom_id").getAsString(), item.getAsJsonObject("body"))).toList();
    }

    /** The three orders, with their job file at its usual name. */
    NewSealedBatch.Builder orders() {
        return NewSealedBatch.builder().endpoint(ENDPOINT).model(MODEL).requests(requests(ORDERS)).jobFile(file());
    }

    SealedBatchJob create(NewSealedBatch.Builder batch) throws IOException { return batches().create(batch.build()); }

    SealedBatchJob create() throws IOException { return create(orders()); }

    /** The stored body once more. */
    SealedBatchJob again() throws IOException { return batches().create(file()); }

    /** The bytes of the only create that has come, or of a later one. */
    byte[] sent(int number) { return gateway.bodies.get(number); }

    /** The batch that the gateway holds, which is the only one. */
    StandInGateway.Job held() {
        if (gateway.jobs.size() != 1) { throw new AssertionError(gateway.jobs.size() + " batches"); }
        return gateway.jobs.values().iterator().next();
    }

    Path file() { return file("orders.sealed.json"); }

    Path file(String name) { return folder.resolve(name); }

    Path body() { return body("orders.sealed.json"); }

    Path body(String name) { return file(JobPlace.bodyName(file(name))); }

    JsonObject stored() { return stored("orders.sealed.json"); }

    JsonObject stored(String name) {
        try {
            return Vectors.parse(Files.readString(file(name)));
        } catch (IOException missing) {
            throw new AssertionError(missing);
        }
    }

    Set<String> names() {
        try (var all = Files.list(folder)) {
            return new java.util.TreeSet<>(all.map(file -> file.getFileName().toString()).toList());
        } catch (IOException missing) {
            throw new AssertionError(missing);
        }
    }

    // --- jobs that are made without a create ----------------------------------------------------------------------------

    /** A job whose create had no answer, with its two files, made here from the pieces. */
    Given sealed(String name, List<String> requests, PoolTerms pool, ExternalResultKey external, JobFile.Replaces replaces)
            throws Exception {
        Holder epoch = gateway.epoch;
        byte[] list = epoch.list();
        byte[] document = epoch.document(Holder.AS_IT_IS, list);
        byte[] seed = Hpke.randomBytes(RANDOM, 32);
        JobFile.ResultKey key = external == null
                ? new JobFile.ResultKey(Suite.X25519, Opener.publicOf(Suite.X25519, seed), seed, null)
                : new JobFile.ResultKey(Suite.X25519, external.getPublicKey(), null, external.getName());
        Header parsed = new Header(Suite.X25519, epoch.sealingKeyId(), ENDPOINT, MODEL, requests.size(),
                Header.ownerOf(gateway.apiKey), Hpke.randomBytes(RANDOM, 16), key.suite, key.publicHalf, pool);
        byte[] header = parsed.encode();
        Hpke.Sender sender = Hpke.begin(epoch.recipient.publicHalf, header, RANDOM);
        byte[] body = CreateBody.write(parsed, sender.enc, index -> {
            try {
                return sender.seal(Canonical.itemData(index), Vectors.utf8(requests.get(index)));
            } catch (GeneralSecurityException impossible) {
                throw new AssertionError(impossible);
            }
        });
        JobFile job = JobFile.sealed(new BatchView(header, sender.enc, epoch.id, epoch.signer.publicHalf), key,
                Holder.NOW + 86_400, Holder.NOW + 5 * 86_400,
                new SealingEvidence(document, epoch.token(document), list, Vectors.utf8("{}")),
                JobPlace.bodyName(file(name)), replaces, null);
        Files.write(body(name), body);
        Files.write(file(name), job.checkedBytes(JobFile.Limits.OPENED));
        StandInGateway.Job held = gateway.open(body);
        return new Given(batches().open(file(name), external), held);
    }

    /** The same, accepted: with its receipt, or as a signed summary alone shows it. */
    Given accepted(Given given, boolean withReceipt) throws IOException {
        JobPlace place = JobPlace.of(given.job.getJobFile());
        JobFolder files = new JobFolder(Machine.REAL);
        JsonElement receipt = StandInGateway.seal(given.batch).get("receipt");
        files.accept(place, files.files.read(place), withReceipt ? receipt.getAsString() : null);
        return given;
    }

    Given sealed() throws Exception {
        return sealed("orders.sealed.json", ORDERS, null, null, null);
    }

    Given accepted() throws Exception {
        return accepted(sealed(), true);
    }
}
