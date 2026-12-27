package com.trustedrouter.internal.batches;

import java.io.IOException;

/** Fetches the evidence of steps 2 and 4 of the sealing key's check. */
interface TrustFetch {
    /**
     * {@code GET url}: the body of a 200 answer of at most {@code limit} bytes, or null for anything else.
     * It throws only when the call that asks for it was ended from outside.
     */
    byte[] get(String url, int limit) throws IOException;
}
