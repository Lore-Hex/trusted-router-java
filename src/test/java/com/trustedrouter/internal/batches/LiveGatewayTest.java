package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.internal.SingleSender.Reply;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The three requests of a sealed batch, as they go out, and how much of each answer is taken. */
class LiveGatewayTest {
    private final MockWebServer server = new MockWebServer();
    private LiveGateway gateway;

    @BeforeEach
    void start() throws IOException {
        server.start();
        gateway = new LiveGateway(new Transport(TrustedRouterOptions.builder().apiKey("unit-caller")
                .baseUrl(server.url("/v1").toString()).build()).singleSender());
    }

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    @Test
    void theSealingKeyIsPublic() throws Exception {
        server.enqueue(new MockResponse().setBody("x".repeat(EpochDocument.MAX_BYTES + 100)));
        assertThat(gateway.sealingKey().body()).hasSize(EpochDocument.MAX_BYTES + 1);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("GET /sealing-key HTTP/1.1");
        assertThat(request.getHeader("Authorization")).isNull();
        server.enqueue(new MockResponse().setResponseCode(503).setBody("said"));
        Reply reply = gateway.sealingKey();
        assertThat(reply.status()).isEqualTo(503);
        assertThat(reply.body()).isEmpty();
    }

    @Test
    void aCreateIsSentAsItIsAndItsAnswerIsShort() throws Exception {
        for (int status : new int[] {200, 202, 409, 500}) {
            server.enqueue(new MockResponse().setResponseCode(status).setBody("x".repeat(100_000)));
            Reply reply = gateway.create(Vectors.utf8("{ \"unit\": 1 }"));
            assertThat(reply.status()).isEqualTo(status);
            assertThat(reply.body()).hasSize(ApiAnswers.MAX_CREATE_REPLY_BYTES + 1);
            RecordedRequest request = server.takeRequest();
            assertThat(request.getRequestLine()).isEqualTo("POST /api/beta/batches HTTP/1.1");
            assertThat(request.getBody().readUtf8()).isEqualTo("{ \"unit\": 1 }");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer unit-caller");
        }
        assertThat(gateway.apiKey()).isEqualTo("unit-caller");
    }

    @Test
    void aReadNamesTheBatchInItsPathAndGivesBothOfItsSealedHeaders() throws Exception {
        Vectors.Case entry = Vectors.cases("gateway/pool-job.json", "cases").get(0);
        BatchView view = Vectors.view(entry.value(), "epoch");
        server.enqueue(new MockResponse().setBody("x".repeat(200_000)));
        assertThat(gateway.read(view).body()).hasSize(200_000);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("GET /api/beta/batches/" + entry.text("batch_id") + " HTTP/1.1");
        assertThat(request.getHeaders().values("TR-Sealed-Header")).containsExactly(entry.text("header_b64"));
        assertThat(request.getHeaders().values("TR-Sealed-Enc")).containsExactly(entry.text("enc_b64"));
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer unit-caller");
        server.enqueue(new MockResponse().setResponseCode(404).setBody("x".repeat(200_000)));
        assertThat(gateway.read(view).body()).hasSize(ApiAnswers.MAX_CREATE_REPLY_BYTES + 1);
        assertThat(gateway.readLimit()).isGreaterThan(1 << 20);
    }
}
