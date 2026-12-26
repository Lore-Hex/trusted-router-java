package com.trustedrouter.internal.batches;

import com.google.gson.JsonObject;

/**
 * One request of a batch in the form that is sealed: {@code {"custom_id":..,"body":{..}}} in compact JSON. It
 * is written when it is made, so what the caller changes in the body after that changes nothing here. Internal
 * class with no compatibility guarantees.
 */
public final class RequestItem {
    /** The caller's own name for the request. */
    final String customId;
    /** The item in UTF-8, or null for one that JSON cannot say or that no create can hold. */
    final byte[] text;
    /** JSON can say the item, which is longer than a whole create may be. */
    final boolean tooLong;

    /**
     * Writes a request.
     *
     * @param customId the caller's own name for it
     * @param body the endpoint's request body
     */
    public RequestItem(String customId, JsonObject body) {
        JsonObject item = new JsonObject();
        item.addProperty("custom_id", customId);
        item.add("body", body);
        byte[] written = null;
        boolean longer = false;
        try {
            written = JsonText.utf8(item, CreateBody.MAX_BYTES);
        } catch (JsonText.Refused refused) {
            longer = refused.isTooLong();
        }
        this.customId = customId;
        this.text = written;
        this.tooLong = longer;
    }

    /** An item that is written already, and is sealed as it is. The shared vectors have some in other spellings. */
    RequestItem(String customId, byte[] text) {
        this.customId = customId;
        this.text = text;
        this.tooLong = false;
    }

    /**
     * The caller's own name for the request.
     *
     * @return the name
     */
    public String customId() { return customId; }
}
