package com.trustedrouter.internal.batches;

import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * A stand-in for the library that verifies Sigstore bundles, for the rules around a signature, which must be
 * tested where the library is not there. A bundle verifies when one of the authorities that the root names made
 * it for these bytes. Whether a certificate, a log entry or a proof is right it cannot say.
 */
final class StandInSigstore implements Sigstore {
    /** Gives the updated root, or throws as an update that failed. */
    Callable<Root> update;
    int updates;

    StandInSigstore(Callable<Root> update) {
        this.update = update;
    }

    static StandInSigstore of(Authority... authorities) {
        return new StandInSigstore(() -> rootOf(authorities));
    }

    @Override
    public Root updatedRoot() throws Exception {
        updates++;
        return update.call();
    }

    static Root rootOf(Authority... authorities) {
        return (text, sha256) -> {
            JsonObject bundle = Vectors.parse(text);
            String named = bundle.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest").get("digest")
                    .getAsString();
            // The bundle that the library is given has the digest of the list itself, in its usual spelling.
            if (!named.equals(Bytes.base64(sha256))) { throw new AssertionError("another digest was handed on"); }
            String certificate = Authority.certificateIn(bundle).get("rawBytes").getAsString();
            for (Authority authority : List.of(authorities)) {
                Authority.Made made = authority.made.get(certificate);
                if (made != null && Arrays.equals(Bytes.sha256(made.covered()), sha256)) {
                    return new Signed(read(certificate),
                            Authority.entryIn(bundle).get("integratedTime").getAsLong());
                }
            }
            throw new IllegalStateException("it does not verify: " + text);
        };
    }

    static X509Certificate read(String certificate) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(Vectors.b64(certificate)));
    }
}
