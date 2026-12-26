package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;

/** The stand-in gateway of a {@link World} behind a server of its own, for tests over real connections. */
final class StandInServer implements AutoCloseable {
    /** Where another process finds the key set of the stand-in for Google. */
    static final String KEYS = "GET /unit/keys";
    private static final String READ = "GET /api/beta/batches/";

    private final MockWebServer server = new MockWebServer();
    private final World world;
    private final List<RecordedRequest> requests = new ArrayList<>();
    /** Answers instead of the gateway where it gives something. */
    volatile Function<RecordedRequest, MockResponse> instead = request -> null;

    StandInServer(World world) throws IOException {
        this.world = world;
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                synchronized (requests) { requests.add(request); }
                MockResponse other = instead.apply(request);
                try {
                    return other != null ? other : response(answer(request));
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        });
        server.start();
    }

    @Override
    public void close() throws IOException { server.close(); }

    /** The base URL of a client. */
    String url() { return server.url("/v1").toString(); }

    static String line(RecordedRequest request) { return request.getMethod() + " " + request.getPath(); }

    /** The requests that have come. */
    List<RecordedRequest> requests() {
        synchronized (requests) { return List.copyOf(requests); }
    }

    List<String> lines() { return requests().stream().map(StandInServer::line).toList(); }

    private Reply answer(RecordedRequest request) throws IOException {
        String line = line(request);
        StandInGateway gateway = world.gateway;
        if (line.equals(KEYS)) { return Reply.answer(200, null, world.keySet.get()); }
        if (line.equals(StandInGateway.KEY)) { return gateway.sealingKey(); }
        if (line.equals(StandInGateway.CREATE)) { return gateway.create(request.getBody().clone().readByteArray()); }
        for (StandInGateway.Job job : List.copyOf(gateway.jobs.values())) {
            // It takes nothing for a read but what the read itself brings.
            if (line.equals(READ + job.view.batchId)
                    && request.getHeaders().values("TR-Sealed-Header").equals(List.of(Bytes.base64(job.view.header)))
                    && request.getHeaders().values("TR-Sealed-Enc").equals(List.of(Bytes.base64(job.view.enc)))) {
                return gateway.read(job.view);
            }
        }
        return StandInGateway.refuse(404, "not_found");
    }

    private static MockResponse response(Reply reply) {
        if (!reply.isAnswer()) { return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST); }
        return new MockResponse().setResponseCode(reply.status()).setBody(new Buffer().write(reply.body()));
    }
}
