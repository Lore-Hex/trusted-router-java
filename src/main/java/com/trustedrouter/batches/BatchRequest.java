package com.trustedrouter.batches;

import com.google.gson.JsonObject;
import com.trustedrouter.internal.batches.RequestItem;

/** One request of a batch: your own name for it, and the endpoint's ordinary request body. */
public final class BatchRequest {
    final RequestItem item;

    private BatchRequest(RequestItem item) {
        this.item = item;
    }

    /**
     * A request. It is written down as it is now: what you change in {@code body} later changes nothing in it.
     *
     * <p>A body that JSON cannot say (a number that is not finite, half of a surrogate pair, an object that
     * holds itself, or one that has 1000 nested levels or more) is refused when the batch is made, by the
     * request's position.
     *
     * @param customId your own name for the request, which its answer carries
     * @param body the endpoint's request body
     * @return the request
     */
    public static BatchRequest of(String customId, JsonObject body) {
        if (customId == null) { throw new NullPointerException("customId"); }
        if (body == null) { throw new NullPointerException("body"); }
        return new BatchRequest(new RequestItem(customId, body));
    }

    /**
     * Your own name for the request.
     *
     * @return the name
     */
    public String getCustomId() { return item.customId(); }
}
