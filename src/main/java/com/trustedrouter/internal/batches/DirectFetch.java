package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.OwnThread;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okio.BufferedSource;

/**
 * A trust fetch takes nothing from the client, and nothing from the settings of the process or of its
 * environment: its certificates are checked against the authorities that come with the Java runtime, no proxy
 * is used, no redirect is followed, no credential and no cookie is sent. It has 10 seconds in all, from the
 * name lookup to the end of the body, on a connection of its own. A process that was held up can see the end
 * of the body before its timer, so the time is looked at there too. Whatever goes wrong is null, with nothing
 * of the answer.
 */
final class DirectFetch implements TrustFetch {
    static final long PATIENCE_MILLIS = 10_000L;

    /** Sockets that no proxy setting of the process applies to. */
    static class DirectSockets extends SocketFactory {
        @Override
        public Socket createSocket() {
            return new Socket(Proxy.NO_PROXY);
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            throw new SocketException("not used");
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress from, int fromPort) throws IOException {
            throw new SocketException("not used");
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            throw new SocketException("not used");
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress from, int fromPort) throws IOException {
            throw new SocketException("not used");
        }
    }

    private final OkHttpClient client;
    private final Machine machine;
    private final long patience;

    /** With other authorities, sockets, names or a shorter time, for a test. */
    DirectFetch(X509TrustManager authorities, SocketFactory sockets, Dns names, Machine machine, long patience)
            throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {authorities}, null);
        this.machine = machine;
        this.patience = patience;
        this.client = new OkHttpClient.Builder()
                .sslSocketFactory(context.getSocketFactory(), authorities)
                .socketFactory(sockets)
                .dns(names)
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .protocols(List.of(Protocol.HTTP_1_1))
                .connectionSpecs(List.of(ConnectionSpec.MODERN_TLS))
                .connectionPool(new ConnectionPool(0, 1L, TimeUnit.SECONDS))
                .callTimeout(patience, TimeUnit.MILLISECONDS)
                .connectTimeout(patience, TimeUnit.MILLISECONDS)
                // The time of the whole call is the only one: with a time for each read, the runtime waits that
                // long for a silent host's last word when it closes a TLS connection.
                .readTimeout(0L, TimeUnit.MILLISECONDS)
                .writeTimeout(0L, TimeUnit.MILLISECONDS)
                .build();
    }

    /** What production fetches with. */
    static DirectFetch ofThisRuntime() throws SealingKeyException {
        try {
            File store = new File(new File(System.getProperty("java.home", "")), "lib/security/cacerts");
            return new DirectFetch(authoritiesIn(store), new DirectSockets(), Dns.SYSTEM, Machine.REAL,
                    PATIENCE_MILLIS);
        } catch (GeneralSecurityException | IOException missing) {
            throw Check.refuse(2, "trust_client_unavailable", "the certificate authorities that come with the Java "
                    + "runtime were not found, and no others are used for the evidence of the sealing key");
        }
    }

    /** The authorities in the runtime's own file, whatever {@code javax.net.ssl.trustStore} names. */
    static X509TrustManager authoritiesIn(File store) throws GeneralSecurityException, IOException {
        // A runtime without a home must not lead to a file under the working directory.
        if (!store.isAbsolute() || !store.isFile()) { throw new GeneralSecurityException("no such file"); }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(KeyStore.getInstance(store, (char[]) null));
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager authorities && authorities.getAcceptedIssuers().length > 0) {
                return authorities;
            }
        }
        throw new GeneralSecurityException("no certificate authority");
    }

    @Override
    public byte[] get(String url, int limit) throws IOException {
        machine.requireRunning();
        Call call = client.newCall(new Request.Builder().url(url)
                .header("User-Agent", "trustedrouter-java")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "identity")
                .header("Connection", "close")
                .build());
        long begun = machine.elapsed();
        OwnThread<byte[]> exchange = new OwnThread<>("trustedrouter-trust-fetch", () -> body(call, limit));
        exchange.start();
        try {
            byte[] body = exchange.await(patience);
            return machine.elapsed() - begun <= patience ? body : null;
        } catch (InternalException ended) {
            call.cancel();
            throw ended;
        } catch (ExecutionException | TimeoutException failed) {
            call.cancel();
            return null;
        }
    }

    private static byte[] body(Call call, int limit) throws IOException {
        try (Response response = call.execute()) {
            List<String> codings = response.headers("Content-Encoding");
            boolean asItIs = codings.isEmpty()
                    || (codings.size() == 1 && "identity".equalsIgnoreCase(codings.get(0).trim()));
            if (response.code() != 200 || !asItIs) { return null; }
            BufferedSource source = response.body().source();
            // A body that is cut short ends in an error, never here.
            return source.request(limit + 1L) ? null : source.readByteArray();
        }
    }
}
