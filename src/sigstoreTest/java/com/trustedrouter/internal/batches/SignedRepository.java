package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;

/**
 * A small signed repository on this machine, in the form of the one that Sigstore's root is updated from (The Update
 * Framework): a root file that names one key, and under that key's signature the way to two files.
 */
final class SignedRepository implements AutoCloseable {
    private static final String KEY = "unit";
    private final KeyPair pair;
    private final MockWebServer server = new MockWebServer();
    /** What it serves, by the path. */
    final Map<String, byte[]> files = new ConcurrentHashMap<>();
    /** The path of the trusted root in it. */
    final String trusted;
    /** The root file that an update starts at. */
    final String root;

    SignedRepository(JsonObject trustedRoot) throws GeneralSecurityException, IOException {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        JsonObject targets = new JsonObject();
        trusted = target(targets, "trusted_root.json", Holder.json(trustedRoot));
        target(targets, "signing_config.v0.2.json", Vectors.utf8("{\"mediaType\":"
                + "\"application/vnd.dev.sigstore.signingconfig.v0.2+json\",\"rekorTlogConfig\":{\"selector\":\"ANY\"},"
                + "\"tsaConfig\":{\"selector\":\"ANY\"}}"));
        files.put("/1.targets.json", signed("targets", "targets", targets));
        files.put("/1.snapshot.json", signed("snapshot", "meta", Vectors.parse("{\"targets.json\":{\"version\":1}}")));
        files.put("/timestamp.json", signed("timestamp", "meta", Vectors.parse("{\"snapshot.json\":{\"version\":1}}")));
        root = Vectors.string(root());
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                byte[] file = files.get(request.getPath());
                return file == null ? new MockResponse().setResponseCode(404)
                        : new MockResponse().setBody(new Buffer().write(file));
            }
        });
        server.start();
    }

    URI address() {
        return server.url("/").uri();
    }

    @Override
    public void close() throws IOException {
        server.shutdown();
    }

    private String target(JsonObject targets, String name, byte[] content) {
        String digest = Bytes.hex(Bytes.sha256(content));
        targets.add(name, Vectors.parse("{\"hashes\":{\"sha256\":\"" + digest + "\"},\"length\":" + content.length + "}"));
        String path = "/targets/" + digest + "." + name;
        files.put(path, content);
        return path;
    }

    private byte[] root() throws GeneralSecurityException {
        byte[] encoded = pair.getPublic().getEncoded();
        JsonObject key = Vectors.parse("{\"keytype\":\"ed25519\",\"scheme\":\"ed25519\",\"keyval\":{}}");
        key.getAsJsonObject("keyval").addProperty("public",
                Bytes.hex(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)));
        JsonObject signed = new JsonObject();
        signed.addProperty("consistent_snapshot", true);
        signed.add("keys", new JsonObject());
        signed.getAsJsonObject("keys").add(KEY, key);
        signed.add("roles", new JsonObject());
        for (String role : List.of("root", "timestamp", "snapshot", "targets")) {
            signed.getAsJsonObject("roles").add(role, Vectors.parse("{\"keyids\":[\"" + KEY + "\"],\"threshold\":1}"));
        }
        return signed("root", signed);
    }

    private byte[] signed(String role, String name, JsonObject value) throws GeneralSecurityException {
        JsonObject signed = new JsonObject();
        signed.add(name, value);
        return signed(role, signed);
    }

    private byte[] signed(String role, JsonObject signed) throws GeneralSecurityException {
        signed.addProperty("_type", role);
        signed.addProperty("spec_version", "1.0");
        signed.addProperty("version", 1);
        signed.addProperty("expires", "2100-01-01T00:00:00Z");
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(pair.getPrivate());
        signature.update(Holder.json(sorted(signed)));
        JsonObject by = new JsonObject();
        by.addProperty("keyid", KEY);
        by.addProperty("sig", Bytes.hex(signature.sign()));
        JsonArray signatures = new JsonArray();
        signatures.add(by);
        JsonObject whole = new JsonObject();
        whole.add("signatures", signatures);
        whole.add("signed", signed);
        return Holder.json(whole);
    }

    /** With the members of every object by their names, which is how the text is spelled that is signed. */
    private static JsonElement sorted(JsonElement value) {
        if (!(value instanceof JsonObject object)) { return value; }
        JsonObject sorted = new JsonObject();
        for (String name : new TreeSet<>(object.keySet())) { sorted.add(name, sorted(object.get(name))); }
        return sorted;
    }
}
