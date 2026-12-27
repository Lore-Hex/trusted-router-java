package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** Looks at JSON values without turning one kind into another. */
final class Json {
    /** Every whole number that the formats use is at most this one, 2^53. */
    static final long MAX_INTEGER = 1L << 53;

    private Json() {}

    /** A member of an object, or null when there is no such object or member. */
    static JsonElement member(JsonElement document, String name) {
        return document instanceof JsonObject object ? object.get(name) : null;
    }

    /** The object that a value is, or null for anything else. */
    static JsonObject object(JsonElement value) {
        return value instanceof JsonObject object ? object : null;
    }

    /** The value, or null when there is none or it is JSON's {@code null}. */
    static JsonElement present(JsonElement value) {
        return value instanceof JsonNull ? null : value;
    }

    /** The text of a JSON string, or null for anything else. */
    static String text(JsonElement value) {
        return (value instanceof JsonPrimitive primitive && primitive.isString()) ? primitive.getAsString() : null;
    }

    /** True or false, or null for anything else. */
    static Boolean flag(JsonElement value) {
        return (value instanceof JsonPrimitive primitive && primitive.isBoolean()) ? primitive.getAsBoolean() : null;
    }

    static boolean isTrue(JsonElement value) {
        return Boolean.TRUE.equals(flag(value));
    }

    static boolean isText(JsonElement value, String expected) {
        return expected.equals(text(value));
    }

    /** The spelling of a JSON number, or null for anything else. */
    static String number(JsonElement value) {
        return (value instanceof JsonPrimitive primitive && primitive.isNumber()) ? primitive.getAsString() : null;
    }

    /**
     * A number that is spelled as an integer, from 0 to 2^53, or null for anything else: {@code 1.0} and
     * {@code 1e0} are none.
     */
    static Long integer(JsonElement value) {
        String spelling = number(value);
        if (spelling == null || spelling.length() > 17) { return null; } // 2^53 has 16 digits
        for (int at = spelling.charAt(0) == '-' ? 1 : 0; at < spelling.length(); at++) {
            if (spelling.charAt(at) < '0' || spelling.charAt(at) > '9') { return null; }
        }
        long number = Long.parseLong(spelling);
        return number >= 0 && number <= MAX_INTEGER ? number : null;
    }

    /**
     * The whole number from 0 to 2^53 that a number's binary64 value is, or null for anything else.
     * Every JSON parser of the SDKs gives that value: {@code 1.0}, {@code 10e-1} and
     * {@code 1.0000000000000001} are 1.
     */
    static Long whole(JsonElement value) {
        String spelling = number(value);
        if (spelling == null) { return null; }
        double number = Double.parseDouble(spelling);
        return number >= 0 && number <= MAX_INTEGER && Math.rint(number) == number ? (long) number : null;
    }
}
