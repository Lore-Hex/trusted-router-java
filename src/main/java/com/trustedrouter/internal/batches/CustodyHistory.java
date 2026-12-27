package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.internal.batches.CheckedRecipient.Freshness;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

/**
 * The checks on evidence that is given: the answer of the gateway, Google's key set, and the custody lists
 * that the two trust hosts serve, each with its own Sigstore bundle. Nothing is fetched here.
 *
 * <p>It has the Sigstore root in use, and it remembers the newest list that it accepted: an older one is
 * refused from then on. The memory lasts as long as this object.
 */
final class CustodyHistory {
    private static final String UNSIGNED = "custody_signature_invalid";

    /** The exact answers of one trust host. A failed read supplies no pair. */
    static final class Pair {
        final byte[] list;
        final byte[] bundle;

        Pair(byte[] list, byte[] bundle) {
            this.list = list;
            this.bundle = bundle;
        }
    }

    /** What starts a seal once the decision has passed: the encapsulation. It must not wait for anything. */
    interface Start<T> {
        T make() throws GeneralSecurityException;
    }

    /** The generation is one more at each root put in use. */
    private record Root(Sigstore.Root trust, int generation, boolean updateFailed) {}

    /** The list that a check goes by, the pair that it came in, and all that {@link Freshness} says of the rest. */
    private record Selection(CustodyList list, Pair from, List<CustodyList> standing) {}

    private Root root;
    private CustodyList newest;

    // --- the Sigstore root ------------------------------------------------------------------------------------------

    synchronized boolean hasRoot() {
        return root != null;
    }

    /** Verify later lists with an updated root. A key whose list an earlier root verified is not decided on. */
    synchronized void use(Sigstore.Root updated) {
        root = new Root(updated, root == null ? 0 : root.generation() + 1, false);
    }

    /** An update failed: the root in use stays, if there is one, and a refusal for a signature says so. */
    synchronized void updateFailed() {
        if (root != null) { root = new Root(root.trust(), root.generation(), true); }
    }

    private synchronized Root rootInUse() throws SealingKeyException {
        if (root == null) {
            throw Check.refuse(4, "sigstore_root_unavailable",
                    "the Sigstore trust root could not be updated, and there is no earlier one to go by");
        }
        return root;
    }

    /** What a refusal adds when a signature did not verify under a root that is a fallback. It names no cause. */
    private static String rootNote(Root under) {
        return under.updateFailed()
                ? ". The Sigstore root could not be updated: the root in use may be outdated" : "";
    }

    // --- the check --------------------------------------------------------------------------------------------------

    /** Steps 2 to 6, with the lists of the trust hosts that gave one. Every call checks everything. */
    CheckedRecipient check(SealingAnswer answer, JsonElement keySet, long now, List<Suite> suites, List<Pair> pairs)
            throws SealingKeyException {
        Root under = rootInUse();
        if (now < 0 || now > Json.MAX_INTEGER) {
            throw Check.refuse(4, "invalid_clock", "the client's time must be an integer from 0 to 2^53");
        }
        SealingAnswer.Attested from = answer.attested(keySet, now);
        Selection chosen = select(pairs, under, from.document(), now);
        // A newer list takes the place of an older one even when the image is no longer on it, or when the
        // epoch can no longer be used.
        accept(chosen.list(), under);
        String image = from.claims().imageDigest();
        if (!chosen.list().imageDigests().contains(image)) {
            throw Check.refuse(5, "image_digest_not_in_custody_list",
                    "the token's image digest is not in the custody list");
        }
        EpochDocument.Choice choice = from.document().choose(now, suites);
        SealingEvidence evidence = new SealingEvidence(answer.document, answer.attestation, chosen.from().list,
                chosen.from().bundle);
        return new CheckedRecipient(choice, image, evidence, new Freshness(this, from.claims().times(),
                chosen.list(), under.generation(), chosen.standing()));
    }

    /**
     * The newest list that verifies and passes every rule at {@code now}, and beside it every list that
     * verifies and passes the rules that no clock changes. No host vouches for a list: each list is checked
     * against the bundle of its own host.
     */
    private Selection select(List<Pair> pairs, Root under, EpochDocument document, long now)
            throws SealingKeyException {
        List<CustodyList> standing = new ArrayList<>();
        CustodyList best = null;
        Pair from = null;
        SealingKeyException failure =
                Check.refuse(4, "custody_list_unavailable", "neither trust host returned a pair");
        boolean unsigned = false;
        for (Pair pair : pairs) {
            CustodyList list;
            try {
                long logTime = verify(pair, under);
                list = CustodyList.parse(pair.list);
                if (stands(list, logTime, document)) { standing.add(list); }
                list.checkClock(now);
                list.checkStanding(logTime, document);
            } catch (SealingKeyException refused) {
                unsigned |= UNSIGNED.equals(refused.getReason());
                failure = refused;
                continue;
            }
            if (best != null && list.conflictsWith(best)) {
                throw Check.refuse(4, "custody_list_conflict", "the mirrors disagree at one time");
            }
            if (best == null || list.issuedAt() > best.issuedAt()) {
                best = list;
                from = pair;
            }
        }
        if (best != null) { return new Selection(best, from, List.copyOf(standing)); }
        if (!unsigned) { throw failure; }
        throw new SealingKeyException(failure.getMessage() + rootNote(under), failure.getReason(), failure.getStep());
    }

    /** The list's log time, once its bundle verified for its exact bytes. */
    private static long verify(Pair pair, Root under) throws SealingKeyException {
        if (pair.list.length == 0 || pair.list.length > CustodyList.MAX_BYTES) {
            throw Check.refuse(4, "invalid_custody_list", "the list must fit in 16 KiB");
        }
        return CustodyBundle.parse(pair.bundle).verify(pair.list, under.trust());
    }

    private static boolean stands(CustodyList list, long logTime, EpochDocument document) {
        try {
            list.checkStanding(logTime, document);
            return true;
        } catch (SealingKeyException refused) {
            return false;
        }
    }

    private synchronized void accept(CustodyList chosen, Root under) throws SealingKeyException {
        if (newest != null) {
            if (chosen.issuedAt() < newest.issuedAt()) {
                throw Check.refuse(4, "custody_list_rollback", "a newer list was accepted");
            }
            if (chosen.conflictsWith(newest)) {
                throw Check.refuse(4, "custody_list_conflict", "the accepted list changed");
            }
        }
        // Under a root that is no longer in use nothing is accepted. The decision then refuses the key.
        if (root.generation() == under.generation()) { newest = chosen; }
    }

    // --- the decision -----------------------------------------------------------------------------------------------

    /**
     * Makes the one final decision to seal to {@code to}, after its check has returned, and then
     * {@code start}, which starts the seal with the encapsulation.
     *
     * <p>The clock is read afresh and every rule that time can change is applied again. {@code start} runs
     * only once they pass, and it must not wait for anything: until this returns, no other check changes the
     * history or the root, so nothing comes between the last look at the evidence and the encapsulation. After
     * it the clock is read and the rules are applied once more, and where one no longer holds, what
     * {@code start} made is dropped unused.
     */
    synchronized <T> T decide(CheckedRecipient to, Machine machine, Start<T> start)
            throws SealingKeyException, GeneralSecurityException {
        Freshness fresh = to.freshness();
        if (fresh.by() != this) {
            throw Check.refuse(4, "no_evidence", "this checker has not checked the key");
        }
        if (fresh.root() != root.generation()) {
            throw Check.refuse(4, "sigstore_root_changed", "the Sigstore root changed while the key was checked");
        }
        requireHolding(to, machine.now());
        T made = start.make();
        requireHolding(to, machine.now());
        return made;
    }

    /** Every rule that time can change, on the evidence that the check selected. */
    private void requireHolding(CheckedRecipient to, long now) throws SealingKeyException {
        Freshness fresh = to.freshness();
        requireNewest(fresh, now);
        fresh.times().check(now);
        fresh.list().checkClock(now);
        EpochDocument.checkSealWindow(to.choice().epoch(), now);
    }

    /**
     * The newest list, chosen again: a list that was issued more than 5 minutes ahead of the check's clock can
     * be within its times a moment later. It then becomes the newest known one here, even if the check that
     * follows cannot reach its host.
     */
    private void requireNewest(Freshness fresh, long now) throws SealingKeyException {
        CustodyList chosen = fresh.list();
        for (CustodyList other : fresh.standing()) {
            if (other.sha256().equals(chosen.sha256()) || other.issuedAt() < chosen.issuedAt()
                    || !isWithinItsTimes(other, now)) {
                continue;
            }
            if (other.issuedAt() == chosen.issuedAt()) {
                throw Check.refuse(4, "custody_list_conflict", "the trust hosts' lists differ at one time");
            }
            if (newest != null && other.conflictsWith(newest)) {
                throw Check.refuse(4, "custody_list_conflict", "the accepted list changed");
            }
            if (newest == null || other.issuedAt() > newest.issuedAt()) {
                newest = other;
                throw Check.refuse(4, "custody_list_newer",
                        "a newer custody list that verified is within its times at the decision");
            }
        }
        if (newest == null || !newest.sha256().equals(chosen.sha256())) {
            throw Check.refuse(4, "custody_list_superseded",
                    "a newer custody list was accepted during the check");
        }
    }

    private static boolean isWithinItsTimes(CustodyList list, long now) {
        try {
            list.checkClock(now);
            return true;
        } catch (SealingKeyException refused) {
            return false;
        }
    }
}
