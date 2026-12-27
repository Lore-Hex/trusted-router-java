package com.trustedrouter.internal.batches;

import dev.sigstore.KeylessVerifier;
import dev.sigstore.VerificationOptions;
import dev.sigstore.VerificationOptions.CertificateMatcher;
import dev.sigstore.bundle.Bundle;
import dev.sigstore.strings.StringMatcher;
import dev.sigstore.trustroot.CertificateAuthority;
import dev.sigstore.trustroot.SigstoreTrustedRoot;
import dev.sigstore.tuf.SigstoreTufClient;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The optional library {@code dev.sigstore:sigstore-java}, in the one class that uses it. Only {@link Sigstore#load}
 * names this class, so everything else works in an application without that library.
 */
final class SigstoreLibrary implements Sigstore {
    /** Made with the object, so that a library that is not there shows at once. */
    private final VerificationOptions ours = signedBy(CustodyBundle.SIGNER);

    /**
     * This signer and our issuer, both to the letter. The rest is what the library asks for when nothing is said:
     * an entry in a certificate log, and one in a signature log. Neither is ever turned off here.
     */
    static VerificationOptions signedBy(String signer) {
        return VerificationOptions.builder().addCertificateMatchers(CertificateMatcher.fulcio()
                .subjectAlternativeName(StringMatcher.string(signer))
                .issuer(StringMatcher.string(CustodyBundle.ISSUER))
                .build()).build();
    }

    // --- the root ---------------------------------------------------------------------------------------------------

    @Override
    public Root updatedRoot() throws Exception {
        return updatedRoot(SigstoreTufClient.builder().usePublicGoodInstance());
    }

    /**
     * The library trusts the root file that it finds in its folder, so each update has a new folder, and starts at
     * the file that comes with the library. It looks for that one through the thread's class loader, which can be one
     * that does not know the library.
     */
    Root updatedRoot(SigstoreTufClient.Builder updates) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        Path folder = Files.createTempDirectory("trustedrouter-sigstore-");
        try {
            thread.setContextClassLoader(SigstoreTufClient.class.getClassLoader());
            SigstoreTufClient client = updates.tufCacheLocation(folder).build();
            client.forceUpdate();
            return new Trusted(client.getSigstoreTrustedRoot(), ours);
        } finally {
            thread.setContextClassLoader(before);
            remove(folder);
        }
    }

    private static void remove(Path folder) {
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path each : all.sorted(Comparator.reverseOrder()).toList()) { Files.delete(each); }
        } catch (IOException | UncheckedIOException left) {
            // What cannot be removed stays. No later update looks at it.
            return;
        }
    }

    // --- a bundle ---------------------------------------------------------------------------------------------------

    /** One trusted root, and what a bundle must hold under it. */
    static final class Trusted implements Root {
        private final List<CertificateAuthority> authorities;
        private final KeylessVerifier verifier;
        private final VerificationOptions options;

        Trusted(SigstoreTrustedRoot root, VerificationOptions options) throws Exception {
            this.authorities = root.getCAs();
            this.verifier = KeylessVerifier.builder().trustedRootProvider(() -> root).build();
            this.options = options;
        }

        @Override
        public Signed verify(String json, byte[] sha256) throws Exception {
            Bundle bundle = Bundle.from(new StringReader(json));
            verifier.verify(sha256, bundle, options);
            // The bundle's form was checked before: one certificate, and one log entry with the log's promise.
            long logTime = bundle.getEntries().get(0).getIntegratedTime();
            requireChain(bundle.getCertPath(), Instant.ofEpochSecond(logTime));
            return new Signed((X509Certificate) bundle.getCertPath().getCertificates().get(0), logTime);
        }

        /**
         * The library checks the chain, and that its authority was one, for the moment at which the signer's
         * certificate begins. The signature was made later, so both are checked for the log's time too. The one
         * form of a bundle that is taken has the signer's certificate alone, so the rest of the chain is the
         * authority's.
         */
        private void requireChain(CertPath signer, Instant logTime) throws GeneralSecurityException {
            CertificateFactory certificates = CertificateFactory.getInstance("X.509");
            GeneralSecurityException failure = new CertificateException("no authority at the log's time");
            for (CertificateAuthority authority : CertificateAuthority.find(authorities, logTime)) {
                List<Certificate> chain = new ArrayList<>(signer.getCertificates());
                chain.addAll(authority.getCertPath().getCertificates());
                PKIXParameters rules = new PKIXParameters(Set.of(authority.asTrustAnchor()));
                rules.setRevocationEnabled(false); // as in the library: a signer's certificate lasts for minutes
                rules.setDate(Date.from(logTime));
                try {
                    CertPathValidator.getInstance("PKIX").validate(certificates.generateCertPath(chain), rules);
                    return;
                } catch (CertPathValidatorException refused) {
                    failure = refused; // another authority may have signed it
                }
            }
            throw failure;
        }
    }
}
