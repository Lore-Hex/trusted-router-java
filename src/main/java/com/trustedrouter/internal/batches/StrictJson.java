package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads JSON (RFC 8259) from bytes, for what the rules of sealed batches go by.
 *
 * <p>Gson's own parsers take more than JSON (single quotes, comments, names without quotes, text after
 * the end), and they do not say that a member was given twice. This one takes one JSON text and nothing
 * else, in valid UTF-8, no deeper than {@link #MAX_DEPTH}, and with no more values than it is allowed, nor
 * with more memory for them. It uses no recursion, so no input can end the stack. It never quotes what it read.
 *
 * <p>The values are Gson's. A number keeps its spelling. Of a member given twice the last one counts,
 * as in ordinary JSON, and {@link Document#duplicate} says that there was one.
 */
final class StrictJson {
    /** How many arrays and objects may be open at one time. */
    static final int MAX_DEPTH = 1000;
    /**
     * How many values a text may have, other than an answer that has been opened. No read needs more than half of
     * them: a Pool order with 50,000 requests, each answered by a run of its own, has six for each answer, and three
     * for each run that its summary names.
     */
    static final int MAX_VALUES = 1_000_000;
    /** How many bytes of memory the values of a text may take, by the estimate below: a quarter of what the process may use. */
    static final long MAX_MEMORY = Runtime.getRuntime().maxMemory() / 4;
    /**
     * What Gson and the JDK take at most, in bytes: for any value, more for one that holds others, and for a member
     * with its name. A value in a list can be spelled with two bytes, so this is what bounds it, and not the length of
     * the text. The bytes of a string or a number come on top. While a string is made that has an escape, or a
     * character outside ASCII, it is there several times over. So it counts for U+007F too, which job files spell as an
     * escape: read again from our own spelling, no text takes more than it did before. In a heap over 32 GB, where
     * references are longer, some values take up to a seventh more.
     */
    private static final int VALUE = 100;
    private static final int CONTAINER = 100;
    private static final int MEMBER = 200;
    private static final int DECODED_BYTE = 8;

    /** One JSON text that was read. */
    static final class Document {
        /** Its value, which is Gson's {@link JsonNull} for {@code null}. */
        final JsonElement value;
        /** An object, at any depth, gives a member twice (names after escapes). */
        final boolean duplicate;
        private final byte[] raw;
        private final Map<String, int[]> members;

        private Document(JsonElement value, boolean duplicate, byte[] raw, Map<String, int[]> members) {
            this.value = value;
            this.duplicate = duplicate;
            this.raw = raw;
            this.members = members;
        }

        /** The exact bytes of a member's value in the outermost object, or null when it has none. */
        byte[] spelled(String member) {
            int[] place = members.get(member);
            return place == null ? null : Arrays.copyOfRange(raw, place[0], place[1]);
        }
    }

    /** The text is not JSON. It says nothing of what it was. */
    static class NotJson extends Exception {
        private static final long serialVersionUID = 1L;

        private NotJson() {
            this("not JSON");
        }

        private NotJson(String message) {
            super(message, null, false, false);
        }
    }

    /** The text is over a limit of this reader, which has not looked at all of it. */
    static final class TooMuch extends NotJson {
        private static final long serialVersionUID = 1L;
        /** Serialized limit: what the text has too much of, as the rest of a sentence about it. */
        final String limit;
        /** Serialized flag: a process with more memory reads the text. The other limits are the same everywhere. */
        private final boolean isMemory;

        private TooMuch(String limit, boolean isMemory) {
            super(limit);
            this.limit = limit;
            this.isMemory = isMemory;
        }
    }

    private static final class Open {
        private final JsonElement container;
        private String name;
        private int start;

        private Open(JsonElement container) {
            this.container = container;
        }
    }

    private final byte[] raw;
    private final int maxValues;
    private final long maxMemory;
    private final Map<String, int[]> members = new HashMap<>();
    private final Map<String, String> names = new HashMap<>();
    private final List<Open> open = new ArrayList<>();
    private int at;
    /** Where the last value that was finished ends. */
    private int end;
    /** The last value is a container that has just been opened. */
    private boolean opened;
    private int values;
    private long memory;
    private boolean duplicate;

    private StrictJson(byte[] raw, int maxValues, long maxMemory) {
        this.raw = raw;
        this.maxValues = maxValues;
        this.maxMemory = maxMemory;
    }

    /** The document, or null when the bytes are not one JSON text in UTF-8, or are over a limit. */
    static Document read(byte[] raw) {
        return read(raw, MAX_VALUES, MAX_MEMORY);
    }

    /** The same with a number of values and a memory of its own. */
    static Document read(byte[] raw, int maxValues, long maxMemory) {
        try {
            return parse(raw, maxValues, maxMemory);
        } catch (NotJson refused) {
            return null;
        }
    }

    /**
     * The same within a memory of its own, and a text that takes more is told from one that nobody can read: for that
     * alone this throws, since a process with more memory reads it.
     */
    static Document within(byte[] raw, long maxMemory) throws TooMuch {
        try {
            return parse(raw, MAX_VALUES, maxMemory);
        } catch (TooMuch over) {
            if (over.isMemory) { throw over; }
            return null;
        } catch (NotJson refused) {
            return null;
        }
    }

    /** The same for whom it matters which of the two it was: this throws {@link TooMuch} for a text over a limit. */
    static Document parse(byte[] raw, int maxValues, long maxMemory) throws NotJson {
        if (!Bytes.isUtf8(raw)) { throw new NotJson(); }
        StrictJson reader = new StrictJson(raw, maxValues, maxMemory);
        JsonElement value = reader.document();
        return new Document(value, reader.duplicate, raw, reader.members);
    }

    /** Whether the text is a number as JSON spells it, and nothing else. */
    static boolean isNumber(String text) {
        if (!Bytes.isAscii(text) || text.isEmpty()) { return false; }
        StrictJson reader = new StrictJson(Bytes.ascii(text), 1, Long.MAX_VALUE);
        try {
            reader.number();
            return reader.at == reader.raw.length;
        } catch (NotJson refused) {
            return false;
        }
    }

    /** Counts what is about to be made. */
    private void take(long bytes) throws TooMuch {
        memory += bytes;
        if (memory > maxMemory) {
            throw new TooMuch("has values that would take more than " + maxMemory + " bytes of memory", true);
        }
    }

    private JsonElement document() throws NotJson {
        white();
        JsonElement value = value();
        while (!open.isEmpty()) { value = step(value); }
        white();
        if (at != raw.length) { throw new NotJson(); }
        return value;
    }

    /**
     * One step in the innermost open container. {@code value} is what was read last: the container
     * itself, when it has just been opened, or a finished value that belongs into it. It gives what
     * comes next: the next value in it, or the container when it is finished.
     */
    private JsonElement step(JsonElement value) throws NotJson {
        Open inner = open.get(open.size() - 1);
        boolean isObject = inner.container instanceof JsonObject;
        char closing = isObject ? '}' : ']';
        boolean isNew = opened;
        opened = false;
        if (!isNew) { put(inner, value); }
        white();
        if (isNew ? !isNext(closing) : isNext(',')) {
            if (!isNew) {
                at++;
                white();
            }
            return isObject ? member(inner) : value();
        }
        expect(closing);
        end = at;
        open.remove(open.size() - 1);
        return inner.container;
    }

    private void put(Open inner, JsonElement value) {
        if (inner.container instanceof JsonArray list) {
            list.add(value);
        } else if (inner.container instanceof JsonObject object) {
            if (object.has(inner.name)) { duplicate = true; }
            object.add(inner.name, value);
            if (open.size() == 1) { members.put(inner.name, new int[] {inner.start, end}); }
        }
    }

    private JsonElement member(Open inner) throws NotJson {
        if (!isNext('"')) { throw new NotJson(); }
        take(MEMBER);
        String name = string();
        String known = names.putIfAbsent(name, name);
        inner.name = known == null ? name : known;
        white();
        expect(':');
        white();
        inner.start = at;
        return value();
    }

    /** A value that has no other inside it, or a container that has just been opened. */
    private JsonElement value() throws NotJson {
        if (at >= raw.length) { throw new NotJson(); }
        if (++values > maxValues) { throw new TooMuch("has more than " + maxValues + " values", false); }
        take(VALUE);
        byte first = raw[at];
        JsonElement value;
        if (first == '{' || first == '[') {
            if (open.size() >= MAX_DEPTH) { throw new TooMuch("has more than " + MAX_DEPTH + " nested levels", false); }
            take(CONTAINER);
            at++;
            value = first == '{' ? new JsonObject() : new JsonArray();
            open.add(new Open(value));
            opened = true;
            return value;
        }
        if (first == '"') {
            value = new JsonPrimitive(string());
        } else if (first == 't') {
            value = literal("true", new JsonPrimitive(true));
        } else if (first == 'f') {
            value = literal("false", new JsonPrimitive(false));
        } else if (first == 'n') {
            value = literal("null", JsonNull.INSTANCE);
        } else {
            value = number();
        }
        end = at;
        return value;
    }

    private JsonElement literal(String word, JsonElement value) throws NotJson {
        for (int place = 0; place < word.length(); place++) { expect(word.charAt(place)); }
        return value;
    }

    private JsonElement number() throws NotJson {
        int start = at;
        if (isNext('-')) { at++; }
        if (isNext('0')) {
            at++;
        } else {
            digits();
        }
        if (isNext('.')) {
            at++;
            digits();
        }
        if (isNext('e') || isNext('E')) {
            at++;
            if (isNext('+') || isNext('-')) { at++; }
            digits();
        }
        take(at - start);
        return new JsonPrimitive(new SpelledNumber(
                new String(raw, start, at - start, StandardCharsets.US_ASCII)));
    }

    private void digits() throws NotJson {
        int start = at;
        while (at < raw.length && raw[at] >= '0' && raw[at] <= '9') { at++; }
        if (at == start) { throw new NotJson(); }
    }

    /** The string whose opening quotation mark is at {@code at}. */
    private String string() throws NotJson {
        int start = ++at;
        StringBuilder text = null;
        boolean plain = true;
        while (at < raw.length) {
            byte next = raw[at];
            if (next == '"') {
                take(plain ? at - start : (long) DECODED_BYTE * (at - start));
                String rest = new String(raw, start, at - start, StandardCharsets.UTF_8);
                at++;
                return text == null ? rest : text.append(rest).toString();
            }
            // A byte of a character outside ASCII is negative here.
            if (next >= 0 && next < 0x20) { throw new NotJson(); }
            if (next < 0 || next == '\\' || next == 0x7f) { plain = false; }
            if (next != '\\') {
                at++;
                continue;
            }
            take((long) DECODED_BYTE * (at - start + 1)); // with the character that the escape stands for
            if (text == null) { text = new StringBuilder(); }
            text.append(new String(raw, start, at - start, StandardCharsets.UTF_8));
            at++;
            text.append(escaped());
            start = at;
        }
        throw new NotJson();
    }

    private char escaped() throws NotJson {
        if (at >= raw.length) { throw new NotJson(); }
        char letter = (char) raw[at++];
        if (letter == 'u') {
            int unit = 0;
            for (int place = 0; place < 4; place++) {
                int digit = at < raw.length ? Character.digit((char) raw[at], 16) : -1;
                if (digit < 0 || raw[at] < 0) { throw new NotJson(); }
                unit = unit << 4 | digit;
                at++;
            }
            return (char) unit;
        }
        int place = "\"\\/bfnrt".indexOf(letter);
        if (place < 0) { throw new NotJson(); }
        return "\"\\/\b\f\n\r\t".charAt(place);
    }

    private void white() {
        while (isNext(' ') || isNext('\t') || isNext('\n') || isNext('\r')) { at++; }
    }

    private boolean isNext(char wanted) {
        return at < raw.length && raw[at] == wanted;
    }

    private void expect(char wanted) throws NotJson {
        if (!isNext(wanted)) { throw new NotJson(); }
        at++;
    }
}
