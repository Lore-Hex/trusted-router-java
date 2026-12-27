package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;
import java.util.List;

/** The terms of a Pool order. One that the order leaves to its default is null. */
final class PoolTerms {
    static final List<String> FIELDS = List.of("max_price", "finish_within", "on_deadline", "min_privacy");

    final String maxPrice;
    final String finishWithin;
    final String onDeadline;
    final String minPrivacy;

    PoolTerms(String maxPrice, String finishWithin, String onDeadline, String minPrivacy)
            throws SealedFormatException {
        this.maxPrice = check(maxPrice, "max_price");
        this.finishWithin = check(finishWithin, "finish_within");
        this.onDeadline = onDeadline == null ? null : check(onDeadline, "on_deadline");
        this.minPrivacy = minPrivacy == null ? null : check(minPrivacy, "min_privacy");
    }

    private static String check(String value, String name) throws SealedFormatException {
        return Values.text(value, "pool." + name, Values.MAX_POOL_TEXT_BYTES);
    }

    /** A create's {@code pool}, with no field but its own. */
    static PoolTerms read(JsonElement value) throws SealedFormatException {
        if (!(value instanceof JsonObject pool)) { throw Values.invalid("pool must be an object"); }
        if (!FIELDS.containsAll(pool.keySet())) {
            throw new SealedFormatException("invalid_fields", "pool has an unknown field", null);
        }
        for (String name : List.of("max_price", "finish_within")) {
            if (!pool.has(name)) {
                throw new SealedFormatException("invalid_fields", "pool." + name + " is required", null);
            }
        }
        return new PoolTerms(Json.text(pool.get("max_price")), Json.text(pool.get("finish_within")),
                optional(pool, "on_deadline"), optional(pool, "min_privacy"));
    }

    private static String optional(JsonObject pool, String name) throws SealedFormatException {
        return pool.has(name) ? check(Json.text(pool.get(name)), name) : null;
    }

    /** The terms with each default in its place, as the header and the gateway have them. */
    PoolTerms expanded() throws SealedFormatException {
        return new PoolTerms(maxPrice, finishWithin, onDeadline == null ? "spot" : onDeadline,
                minPrivacy == null ? "confidential" : minPrivacy);
    }

    /** The block of the header. It names every term. */
    byte[] headerBlock() throws SealedFormatException {
        PoolTerms all = expanded();
        return Canonical.canonical("header-pool", Bytes.ascii(all.maxPrice), Bytes.ascii(all.finishWithin),
                Bytes.ascii(all.onDeadline), Bytes.ascii(all.minPrivacy));
    }

    /** The create's {@code pool}. A term that was left out stays out: only the header names defaults. */
    JsonObject asSent() {
        JsonObject pool = new JsonObject();
        pool.addProperty("max_price", maxPrice);
        pool.addProperty("finish_within", finishWithin);
        if (onDeadline != null) { pool.addProperty("on_deadline", onDeadline); }
        if (minPrivacy != null) { pool.addProperty("min_privacy", minPrivacy); }
        return pool;
    }
}
