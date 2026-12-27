package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.attestation.AttestationVerifier;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.internal.OwnThread;
import com.trustedrouter.internal.batches.CustodyHistory.Pair;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * All six steps, on evidence that this checker fetches for itself: Google's key set, then the custody list and
 * its bundle from each trust host. A host that fails either file supplies no pair, and no host vouches for a
 * list: each list is checked against its own bundle.
 *
 * <p>The Sigstore root is updated at the first check, and at the first check after the last update is 12 hours
 * old by the clock (or the clock has gone back). An update that fails keeps the root in use, and is tried again
 * 10 minutes later. The library has no finished root of its own, so until an update has succeeded there is
 * none: the check refuses, and the next one tries again at once.
 */
final class ProductionChecker implements RecipientChecker {
    static final List<String> HOSTS = List.of("https://trust.trustedrouter.com", "https://trust.quill.lorehex.co");
    static final String LIST_PATH = "/gcp/custody-accepted.json";
    static final String BUNDLE_PATH = LIST_PATH + ".bundle";
    private static final int MAX_KEY_SET_BYTES = 256 * 1024;
    private static final long ROOT_MAX_AGE = 12 * 3600L;
    private static final long ROOT_RETRY = 10 * 60L;
    /** The time of one whole update, which is several fetches of the library's own. */
    static final long UPDATE_PATIENCE_MILLIS = 30_000L;

    /** Something that a check needs, made when the first one needs it. */
    interface Source<T> {
        T get() throws SealingKeyException;
    }

    /** When an update of the root ended, in Unix seconds. */
    private record Attempt(long ended, boolean failed) {}

    /**
     * The one production checker of this process, or of the class loader that loaded this library, so that its
     * list history (never an older list after a newer one) holds across creates and across clients.
     */
    static final ProductionChecker OF_THIS_PROCESS =
            new ProductionChecker(Machine.REAL, DirectFetch::ofThisRuntime, Sigstore::load, UPDATE_PATIENCE_MILLIS);

    private final Machine machine;
    private final Source<? extends TrustFetch> fetches;
    private final Source<? extends Sigstore> library;
    private final long updatePatience;
    private final CustodyHistory history = new CustodyHistory();
    private TrustFetch fetch;
    private Attempt last;
    private Update updating;

    /** With other sources, or a shorter time, for a test. */
    ProductionChecker(Machine machine, Source<? extends TrustFetch> fetches, Source<? extends Sigstore> library,
            long updatePatience) {
        this.machine = machine;
        this.fetches = fetches;
        this.library = library;
        this.updatePatience = updatePatience;
    }

    @Override
    public void ready() throws SealingKeyException {
        library.get();
    }

    @Override
    public CheckedRecipient check(byte[] raw, long now, List<Suite> suites) throws IOException {
        ready();
        SealingAnswer answer = SealingAnswer.parse(raw); // step 1, before any evidence is fetched
        TrustFetch from = fetch();
        JsonElement keySet = keySet(from);
        List<Pair> pairs = new ArrayList<>();
        for (String host : HOSTS) {
            byte[] list = from.get(host + LIST_PATH, CustodyList.MAX_BYTES);
            byte[] bundle = list == null ? null : from.get(host + BUNDLE_PATH, CustodyBundle.MAX_BYTES);
            if (bundle != null) { pairs.add(new Pair(list, bundle)); }
        }
        updateRoot();
        return history.check(answer, keySet, now, suites, pairs);
    }

    @Override
    public <T> T decide(CheckedRecipient to, Machine clock, CustodyHistory.Start<T> start)
            throws SealingKeyException, GeneralSecurityException {
        return history.decide(to, clock, start);
    }

    private synchronized TrustFetch fetch() throws SealingKeyException {
        if (fetch == null) { fetch = fetches.get(); }
        return fetch;
    }

    private static JsonElement keySet(TrustFetch from) throws IOException {
        Check form = new Check(2, "attestation_keys_unavailable");
        byte[] raw = from.get(AttestationVerifier.GCP_JWKS_URL, MAX_KEY_SET_BYTES);
        if (raw == null) { throw form.refuse("the attestation key set could not be fetched"); }
        JsonObject keySet = form.object(raw, MAX_KEY_SET_BYTES, "the attestation key set");
        if (!(keySet.get("keys") instanceof JsonArray)) {
            throw form.refuse("the attestation key set has no keys list");
        }
        return keySet;
    }

    // --- the Sigstore root ------------------------------------------------------------------------------------------

    /** One update of the root, on a thread of its own. */
    private final class Update {
        private final OwnThread<Void> thread;

        Update(Sigstore sigstore) {
            thread = new OwnThread<>("trustedrouter-sigstore-root", () -> {
                Sigstore.Root root = null;
                try {
                    root = updated(sigstore);
                } finally {
                    // An Error ends the update too. The checks that wait for it get it, and none after them.
                    end(root);
                }
                return null;
            });
        }

        /** Puts what it gave in use, or notes that it failed with null, unless it was given up before. */
        private void end(Sigstore.Root root) {
            synchronized (ProductionChecker.this) {
                if (updating != this) { return; }
                updating = null;
                last = new Attempt(machine.now(), root == null);
                if (root == null) {
                    history.updateFailed();
                } else {
                    history.use(root);
                }
            }
        }
    }

    private static Sigstore.Root updated(Sigstore sigstore) {
        try {
            return sigstore.updatedRoot();
        } catch (Exception | LinkageError failed) {
            // No network, no temporary folder, or an update that did not verify.
            return null;
        }
    }

    /**
     * Updates the root when that is due. Checks that need an update at the same time share one, which goes on
     * when one of them is ended from outside.
     */
    private void updateRoot() throws IOException {
        machine.requireRunning();
        Update update = dueUpdate();
        if (update == null) { return; }
        try {
            update.thread.await(updatePatience);
        } catch (ExecutionException | TimeoutException late) {
            // One that ran out of its time has failed, whatever it gives after that.
            update.end(null);
            update.thread.giveUp();
        }
    }

    /** The update that is under way, or a new one where that is due, or null. */
    private synchronized Update dueUpdate() throws SealingKeyException {
        if (updating == null && isDue()) {
            Update next = new Update(library.get());
            next.thread.start();
            updating = next; // its end waits for this lock
        }
        return updating;
    }

    private boolean isDue() {
        if (last == null) { return true; }
        long elapsed = machine.now() - last.ended();
        long wait = history.hasRoot() ? ROOT_RETRY : 0L;
        return elapsed < 0 || elapsed >= (last.failed() ? wait : ROOT_MAX_AGE);
    }
}
