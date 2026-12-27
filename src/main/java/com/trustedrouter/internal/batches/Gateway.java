package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;

/**
 * What a sealed call can ask of the gateway. Each is one request that goes out once, so that whether it is
 * sent again is decided here and nowhere else. An answer is signed by nobody.
 */
interface Gateway {
    /** The API key that every create and every read goes with, or null. */
    String apiKey();

    /** How many bytes of a read's body are taken at most. A longer one is refused. */
    int readLimit();

    /** How much memory the values of a read may take, by the estimate of {@link StrictJson}. */
    long readMemory();

    /** {@code GET /sealing-key}, with nothing of the client's. */
    Reply sealingKey() throws IOException;

    /** A create, with a body that is sent byte for byte. */
    Reply create(byte[] body) throws IOException;

    /** A read of a batch by its id, with its header and its encapsulation. */
    Reply read(BatchView view) throws IOException;
}
