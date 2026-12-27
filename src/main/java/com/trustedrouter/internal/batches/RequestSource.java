package com.trustedrouter.internal.batches;

import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender;
import java.util.Iterator;

/**
 * The requests of a new batch, one after the other, as the caller's own code gives them. That code can wait for long,
 * and a request that it has given can be gone from where it came from. So it is asked for nothing more once the call was
 * ended from outside, and what it gave last is not used then.
 */
final class RequestSource {
    private final Iterator<RequestItem> items;

    /** Goes through the requests once. */
    RequestSource(Iterable<RequestItem> given) throws InternalException {
        SingleSender.requireRunning();
        this.items = given.iterator();
    }

    boolean hasNext() throws InternalException {
        SingleSender.requireRunning();
        boolean more = items.hasNext();
        SingleSender.requireRunning();
        return more;
    }

    RequestItem next() throws InternalException {
        RequestItem item = items.next();
        SingleSender.requireRunning();
        return item;
    }
}
