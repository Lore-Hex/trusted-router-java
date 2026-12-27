package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.SingleSender.Message;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.util.Map;

/** The gateway of a client, on the client's own connections. */
final class LiveGateway implements Gateway {
    static final String BATCHES = "/api/beta/batches";
    /**
     * An eighth of the memory that this process may use. A read is there more than once until it has been checked: as it
     * comes and as one array, then as that array and as its values, then as its values and as the bytes of its answers.
     * With the quarter that the values may take ({@link StrictJson#MAX_MEMORY}), that leaves room for the rest of the work.
     */
    private static final int READ_LIMIT = (int) Math.min(Runtime.getRuntime().maxMemory() / 8, Integer.MAX_VALUE - 64);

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
    public long readMemory() {
        return StrictJson.MAX_MEMORY;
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
