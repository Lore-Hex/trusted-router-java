package com.trustedrouter.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The terms of a Pool order. They are sent as you give them. {@link Batches#create(NewSealedBatch)} says which ones a
 * sealed order takes.
 */
public final class BatchPool {
    private final JsonObject terms;

    private BatchPool(Builder builder) {
        terms = copy(builder.terms);
    }

    /** The names, with the same values: a value of the caller's can have any depth, or no end. */
    private static JsonObject copy(JsonObject terms) {
        JsonObject copy = new JsonObject();
        terms.entrySet().forEach(term -> copy.add(term.getKey(), term.getValue()));
        return copy;
    }

    /**
     * Creates a builder for the terms.
     *
     * @return a new builder
     */
    public static Builder builder() { return new Builder(); }

    /**
     * The terms as they are sent.
     *
     * @return a new object with the same values
     */
    public JsonObject toJson() { return copy(terms); }

    /** Builds the terms of a Pool order. */
    public static final class Builder {
        private final JsonObject terms = new JsonObject();

        private Builder() {}

        /**
         * The highest price that the order takes.
         *
         * @param value a percentage from {@code "0.01%"} to {@code "10000%"}
         * @return this builder
         */
        public Builder maxPrice(String value) { terms.addProperty("max_price", value); return this; }

        /**
         * The time that the order has.
         *
         * @param value a time such as {@code "90s"}, {@code "4h"} or {@code "3d"}
         * @return this builder
         */
        public Builder finishWithin(String value) { terms.addProperty("finish_within", value); return this; }

        /**
         * What becomes of the requests that have no answer when the time is over.
         *
         * @param value {@code "cancel"}, say. Left out, it means {@code "spot"}, which a sealed order cannot have
         * @return this builder
         */
        public Builder onDeadline(String value) { terms.addProperty("on_deadline", value); return this; }

        /**
         * The privacy that the order asks for.
         *
         * @param value the level. Left out, it means {@code "confidential"}
         * @return this builder
         */
        public Builder minPrivacy(String value) { terms.addProperty("min_privacy", value); return this; }

        /**
         * A term by its name on the wire. A sealed order refuses one that it does not know.
         *
         * @param name the name
         * @param value the value. It is not copied, so leave an array or an object as it is until the order is made
         * @return this builder
         */
        public Builder parameter(String name, JsonElement value) {
            terms.add(name, value);
            return this;
        }

        /**
         * Builds the terms. Whether an order takes them shows when it is made.
         *
         * @return the terms
         */
        public BatchPool build() { return new BatchPool(this); }
    }
}
