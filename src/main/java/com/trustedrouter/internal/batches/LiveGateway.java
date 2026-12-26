package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.SingleSender.Message;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.util.Map;

/** The gateway of a client, on the client's own connections. */
final class LiveGateway implements Gateway {
    static final String BATCHES = "/api/beta/batches";
    /** A read is held in memory several times over while it is checked: as bytes, as text and decoded. */
    private static final int READ_LIMIT = (int) Math.min(Runtime.getRuntime().maxMemory() / 4, Integer.MAX_VALUE - 64);

    private final SingleSender sender;

    LiveGateway(SingleSender sender) {
        this.sender = sender;
    }

    @Override
    public String apiKey() {
        return sender.apiKey();
    }

    @Override
    public int readLimit() {
        return READ_LIMIT;
    }

    @Override
    public Reply sealingKey() throws IOException {
        return sender.send(Message.anonymousGet("/sealing-key", EpochDocument.MAX_BYTES));
    }

    @Override
    public Reply create(byte[] body) throws IOException {
        return sender.send(Message.post(BATCHES, body, ApiAnswers.MAX_CREATE_REPLY_BYTES));
    }

    @Override
    public Reply read(BatchView view) throws IOException {
        Map<String, String> headers = Map.of("TR-Sealed-Header", Bytes.base64(view.header), "TR-Sealed-Enc",
                Bytes.base64(view.enc));
        return sender.send(Message.get(BATCHES + "/" + view.batchId, headers, READ_LIMIT,
                ApiAnswers.MAX_CREATE_REPLY_BYTES));
    }
}
