package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;

/**
 * Writes JSON in one compact spelling: no white space, members as they stand, and only the escapes that
 * JSON needs. What a format of sealed batches fixes is the same bytes in every client. The caller's own JSON
 * is written the Java way: a number as it was given ({@code 1.0} stays {@code 1.0}, and one that no double
 * holds stays too), and the members in the caller's order.
 *
 * <p>A value can come from the caller's program, so it can hold a number that JSON does not have, or have
 * no end (an object that holds itself). Such a value is refused, and the refusal says nothing of it. No
 * recursion is used.
 */
final class JsonText {
    /** The value cannot be written. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        /** Serialized flag: the value is JSON, and longer than what was allowed. */
        private final boolean tooLong;

        private Refused(boolean tooLong) {
            super(tooLong ? "too long" : "not JSON", null, false, false);
            this.tooLong = tooLong;
        }

        boolean isTooLong() { return tooLong; }
    }

    private static final class Open {
        private final Iterator<JsonElement> items;
        private final Iterator<Map.Entry<String, JsonElement>> members;
        private boolean any;

        private Open(Iterator<JsonElement> items, Iterator<Map.Entry<String, JsonElement>> members) {
            this.items = items;
            this.members = members;
        }
    }

    private final StringBuilder out = new StringBuilder();
    private final boolean ascii;
    private final int limit;
    private final Deque<Open> open = new ArrayDeque<>();

    private JsonText(boolean ascii, int limit) {
        this.ascii = ascii;
        this.limit = limit;
    }

    /**
     * The value in UTF-8, in at most {@code limit} bytes. UTF-8 has no half of a surrogate pair, so a text
     * with one is refused.
     */
    static byte[] utf8(JsonElement value, int limit) throws Refused {
        return bytes(new JsonText(false, limit).written(value), limit);
    }

    /** The value in ASCII: every character from U+007F on is an escape, in lower case. */
    static byte[] ascii(JsonElement value) throws Refused {
        return ascii(value, Integer.MAX_VALUE);
    }

    /** The same in at most {@code limit} bytes. */
    static byte[] ascii(JsonElement value, int limit) throws Refused {
        return bytes(new JsonText(true, limit).written(value), limit);
    }

    private static byte[] bytes(String written, int limit) throws Refused {
        byte[] text = written.getBytes(StandardCharsets.UTF_8);
        if (text.length > limit) { throw new Refused(true); }
        return text;
    }

    private String written(JsonElement value) throws Refused {
        write(value);
        while (!open.isEmpty()) {
            Open inner = open.peek();
            boolean isObject = inner.members != null;
            if (!(isObject ? inner.members.hasNext() : inner.items.hasNext())) {
                out.append(isObject ? '}' : ']');
                open.pop();
                continue;
            }
            if (inner.any) { out.append(','); }
            inner.any = true;
            if (isObject) {
                Map.Entry<String, JsonElement> member = inner.members.next();
                string(member.getKey());
                out.append(':');
                write(member.getValue());
            } else {
                write(inner.items.next());
            }
            // Each character takes at least one byte.
            if (out.length() > limit) { throw new Refused(true); }
        }
        return out.toString();
    }

    private void write(JsonElement value) throws Refused {
        if (value == null || value instanceof JsonNull) {
            out.append("null");
        } else if (value instanceof JsonObject object) {
            out.append('{');
            open(new Open(null, object.entrySet().iterator()));
        } else if (value instanceof JsonArray list) {
            out.append('[');
            open(new Open(list.iterator(), null));
        } else if (value instanceof JsonPrimitive primitive) {
            primitive(primitive);
        } else {
            throw new Refused(false);
        }
    }

    private void open(Open container) throws Refused {
        if (open.size() >= StrictJson.MAX_DEPTH) { throw new Refused(false); }
        open.push(container);
    }

    private void primitive(JsonPrimitive value) throws Refused {
        if (value.isString()) {
            string(value.getAsString());
        } else if (value.isBoolean()) {
            out.append(value.getAsBoolean());
        } else {
            String spelling = value.getAsString();
            // Of Java's numbers some are none in JSON, and any class of the caller's can be one.
            if (!StrictJson.isNumber(spelling)) { throw new Refused(false); }
            out.append(spelling);
        }
    }

    private void string(String text) throws Refused {
        if (text.length() > limit) { throw new Refused(true); }
        out.append('"');
        for (int at = 0; at < text.length(); at++) {
            char c = text.charAt(at);
            int place = "\"\\\b\f\n\r\t".indexOf(c);
            if (place >= 0) {
                out.append('\\').append("\"\\bfnrt".charAt(place));
            } else if (!ascii && Bytes.isHalf(text, at)) {
                throw new Refused(false);
            } else if (c < 0x20 || (ascii && c >= 0x7f)) {
                out.append("\\u").append(Character.forDigit(c >> 12, 16)).append(Character.forDigit(c >> 8 & 15, 16))
                        .append(Character.forDigit(c >> 4 & 15, 16)).append(Character.forDigit(c & 15, 16));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }
}
