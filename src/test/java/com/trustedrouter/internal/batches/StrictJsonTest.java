package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The strict reader and the writer of JSON, on odd input of every kind. */
class StrictJsonTest {
    private static StrictJson.Document read(String text) {
        return StrictJson.read(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String spelled(StrictJson.Document document, String member) {
        return new String(document.spelled(member), StandardCharsets.UTF_8);
    }

    @Test
    void whatIsNotJsonIsNotRead() {
        for (String text : List.of("", " ", "{", "}", "[", "]", "{\"a\":1}x", "{\"a\":1}{", "NaN", "{\"a\":Infinity}", "-",
                "+1", ".5", "1.", "1.e1", "01", "-01", "1e", "1e+", "0x1", "1 2", "[1,]", "[,1]", "[1 2]", "{,}", "{\"a\"}",
                "{\"a\":}", "{\"a\":1,}", "{a:1}", "{'a':1}", "{1:1}", "'a'", "tru", "True", "nul", "nulll", "\ufeff{}",
                "\"a", "\"a\nb\"", "\"\t\"", "\"\u0000\"", "\"\\", "\"\\\"", "\"\\x\"", "\"\\u12\"", "\"\\u12", "\"\\u12G4\"",
                "\"\\U0041\"", "\"\\u\uff11234\"", "/* a */1", "1//", "{\"a\":1]", "[1}", "[\"a\":1]", "\u00a01", "\f1",
                "undefined", "{\"a\":1;\"b\":2}", "{\"a\"=1}")) {
            assertThat(read(text)).as(text).isNull();
        }
        assertThat(read("null").value).isEqualTo(JsonNull.INSTANCE);
        assertThat(read(" \t\r\n[ ] ").value).isEqualTo(new JsonArray());
        assertThat(Json.text(read("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041\\uD83D\\ude00\"").value))
                .isEqualTo("\"\\/\b\f\n\r\tA\ud83d\ude00");
    }

    @Test
    void bytesThatAreNotUtf8AreNotRead() {
        for (String hex : List.of("80", "c0af", "c1bf", "e08080", "eda080", "edbfbf", "f08080af", "f4908080", "f5808080",
                "ff", "c3", "e282", "f09f98")) {
            byte[] raw = Bytes.concat(Bytes.ascii("\""), Bytes.fromHex(hex), Bytes.ascii("\""));
            assertThat(StrictJson.read(raw)).as(hex).isNull();
            assertThat(Bytes.isUtf8(raw)).as(hex).isFalse();
        }
        for (String text : List.of("\u007f", "\u0080", "\u07ff", "\u0800", "\ud7ff", "\ue000", "\uffff", "\ud800\udc00",
                "\udbff\udfff", "\ufffd")) {
            assertThat(Json.text(read("\"" + text + "\"").value)).isEqualTo(text);
        }
        // A character that stands across the decoder's chunks is one character.
        assertThat(Bytes.isUtf8(("a".repeat(4095) + "\ud83d\ude00" + "\u20ac".repeat(5000))
                .getBytes(StandardCharsets.UTF_8))).isTrue();
    }

    @Test
    void membersAndDuplicatesAtAnyDepth() {
        StrictJson.Document document = read("{\"a\": {\"b\":[1, 2]} , \"c\":\"}\\\",\" , \"d\":-0,\"e\":true, \"\\u0066\":[ ] }");
        assertThat(document.duplicate).isFalse();
        assertThat(spelled(document, "a")).isEqualTo("{\"b\":[1, 2]}");
        assertThat(spelled(document, "c")).isEqualTo("\"}\\\",\"");
        assertThat(spelled(document, "d")).isEqualTo("-0");
        assertThat(spelled(document, "e")).isEqualTo("true");
        assertThat(spelled(document, "f")).isEqualTo("[ ]");
        assertThat(document.spelled("b")).isNull();
        assertThat(read("[{\"a\":1}]").spelled("a")).isNull();
        assertThat(read("{\"a\":1,\"b\":{\"a\":1}}").duplicate).isFalse();
        assertThat(read("[{\"a\":1},{\"a\":1}]").duplicate).isFalse();
        for (String text : List.of("{\"a\":1,\"a\":1}", "{\"a\":1,\"\\u0061\":2}", "[0,{\"x\":[{\"k\":1 , \"k\" : 2}]}]",
                "{\"\\\\\":1,\"\\\\\":2}", "{\"\":1,\"\":2}")) {
            assertThat(read(text).duplicate).as(text).isTrue();
        }
        StrictJson.Document twice = read("{\"a\":1,\"b\":3,\"a\":[2]}");
        assertThat(twice.value).isEqualTo(JsonParser.parseString("{\"a\":[2],\"b\":3}"));
        assertThat(spelled(twice, "a")).isEqualTo("[2]");
    }

    @Test
    void depthAndTheNumberOfValuesAreBounded() {
        String deep = "[".repeat(StrictJson.MAX_DEPTH) + "]".repeat(StrictJson.MAX_DEPTH);
        assertThat(read(deep)).isNotNull();
        assertThat(read("[" + deep + "]")).isNull();
        assertThat(read("{\"a\":".repeat(StrictJson.MAX_DEPTH) + "1" + "}".repeat(StrictJson.MAX_DEPTH))).isNotNull();
        // Millions deep, and nothing but a refusal comes of it.
        assertThat(read("[".repeat(5_000_000))).isNull();
        assertThat(read("{\"a\":".repeat(1_000_000))).isNull();
        assertThat(StrictJson.read(Bytes.ascii("[1,2,3]"), 4, Long.MAX_VALUE)).isNotNull();
        assertThat(StrictJson.read(Bytes.ascii("[1,2,3]"), 3, Long.MAX_VALUE)).isNull();
        // As many values as a text may have, whatever memory there is for them here, and one more.
        byte[] most = Bytes.ascii("[" + "1,".repeat(StrictJson.MAX_VALUES - 2) + "1]");
        assertThat(StrictJson.read(most, StrictJson.MAX_VALUES, Long.MAX_VALUE)).isNotNull();
        assertThat(read("[" + "1,".repeat(StrictJson.MAX_VALUES - 1) + "1]")).isNull();
    }

    /** With this much memory a text is read, and with one byte less it is not. */
    private static void takes(long memory, String text) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        assertThat(StrictJson.read(raw, Integer.MAX_VALUE, memory)).as(text).isNotNull();
        assertThat(StrictJson.read(raw, Integer.MAX_VALUE, memory - 1)).as(text).isNull();
    }

    @Test
    void theMemoryThatTheValuesTakeIsBounded() {
        takes(100, "true");
        takes(103, "-17");
        takes(503, "[0,0,0]");
        takes(600, "[[],[]]");
        takes(702, "[{\"a\":0}]");
        takes(1005, "{\"one\":{},\"to\":[]}");
        takes(105, "\"plain\"");
        // A text with an escape, or with a character outside ASCII, is there several times over while it is made.
        takes(100 + 8 * 5, "\"a\\nbc\\t\"");
        takes(100 + 8 * 3, "\"a\u00e9\"");
        // The library writes U+007F as an escape, so it counts as much where it is given as it is.
        takes(100 + 8 * 3, "\"a\u007fb\"");
        takes(100 + 8 * 3, "\"a\\u007fb\"");
        // Where nothing else is said, this is the limit: here one text would take more while it is made, and much less in the end.
        assertThat(StrictJson.MAX_MEMORY).isEqualTo(Runtime.getRuntime().maxMemory() / 4);
        byte[] text = new byte[Math.toIntExact(StrictJson.MAX_MEMORY / 8) + 4];
        Arrays.fill(text, (byte) 'x');
        System.arraycopy(Bytes.ascii("\"\\n"), 0, text, 0, 3);
        text[text.length - 1] = '"';
        assertThat(StrictJson.read(text)).isNull();
        assertThat(StrictJson.read(text, 1, StrictJson.MAX_MEMORY + 200)).isNotNull();
    }

    @Test
    void aFewHundredThousandNumbersAreRead() {
        assertThat(read("[" + "0,".repeat(300_000) + "0]").value.getAsJsonArray()).hasSize(300_001);
    }

    private static void tooMuch(String limit, String text, int values, long memory) {
        assertThatThrownBy(() -> StrictJson.parse(Bytes.ascii(text), values, memory))
                .isInstanceOfSatisfying(StrictJson.TooMuch.class, over -> assertThat(over.limit).isEqualTo(limit));
    }

    private static void noJson(byte[] raw) {
        assertThatThrownBy(() -> StrictJson.parse(raw, 4, 503)).isExactlyInstanceOf(StrictJson.NotJson.class)
                .hasMessage("not JSON");
    }

    /** Nobody knows of the first whether it is JSON to its end. */
    @Test
    void aTextOverALimitIsToldFromOneThatIsNoJson() {
        tooMuch("has more than 1000 nested levels", "[".repeat(StrictJson.MAX_DEPTH + 1), 2000, Long.MAX_VALUE);
        tooMuch("has more than 3 values", "[0,0,0]", 3, Long.MAX_VALUE);
        tooMuch("has values that would take more than 502 bytes of memory", "[0,0,0]", 4, 502);
        for (String text : List.of("", "[0,0", "[0,0,]", "[0,0,0]x", "\ufeff[]")) {
            noJson(text.getBytes(StandardCharsets.UTF_8));
        }
        noJson(new byte[] {'"', (byte) 0xff, '"'});
    }

    /** A process with more memory reads the first of these, and no process any other. */
    @Test
    void aTextThatNeedsMoreMemoryIsToldFromOneThatNobodyReads() throws Exception {
        byte[] three = Bytes.ascii("[0,0,0]");
        assertThat(StrictJson.within(three, 503).value).hasToString("[0,0,0]");
        assertThatThrownBy(() -> StrictJson.within(three, 502)).isInstanceOf(StrictJson.TooMuch.class)
                .hasMessage("has values that would take more than 502 bytes of memory");
        for (String text : List.of("[".repeat(StrictJson.MAX_DEPTH + 1), "[" + "0,".repeat(StrictJson.MAX_VALUES) + "0]", "[0")) {
            assertThat(StrictJson.within(Bytes.ascii(text), Long.MAX_VALUE)).isNull();
        }
    }

    /** So 1000 levels is the same for a text that is read and for a value that is written, whatever the innermost holds. */
    @Test
    void anEmptyListOrObjectIsALevelToo() throws Exception {
        for (String empty : List.of("[]", "{}")) {
            for (String[] around : new String[][] {{"[", "]"}, {"{\"a\":", "}"}}) {
                String most = around[0].repeat(999) + empty + around[1].repeat(999);
                JsonElement value = read(most).value;
                assertThat(written(value)).isEqualTo(most);
                assertThat(read(around[0] + most + around[1])).isNull();
                JsonArray list = new JsonArray();
                list.add(value);
                JsonObject object = new JsonObject();
                object.add("a", value);
                for (JsonElement deeper : List.of(list, object)) {
                    assertThatThrownBy(() -> JsonText.utf8(deeper, 1 << 20)).hasMessage("not JSON");
                    assertThatThrownBy(() -> JsonText.ascii(deeper)).hasMessage("not JSON");
                }
            }
        }
    }

    @Test
    void aNumberKeepsItsSpelling() {
        String half = "0.10e+2";
        JsonPrimitive number = read(half).value.getAsJsonPrimitive();
        assertThat(number.isNumber()).isTrue();
        assertThat(number.getAsString()).isEqualTo(half);
        assertThat(number.getAsBigDecimal()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(number.getAsInt()).isEqualTo(10);
        assertThat(read("9223372036854775807").value.getAsLong()).isEqualTo(Long.MAX_VALUE);
        assertThat(read("17").value).isEqualTo(new JsonPrimitive(17)).hasSameHashCodeAs(read("17").value);
        assertThat(read("[" + half + "]").value.toString()).isEqualTo("[" + half + "]");
        assertThat(number.getAsNumber().floatValue()).isEqualTo(10f);
        assertThat(number.getAsNumber()).isEqualTo(read(half).value.getAsNumber()).isNotEqualTo(new SpelledNumber("10"));
    }

    @Test
    void anIntegerIsSpelledAsOneAndIsAtMostTwoToThe53() {
        for (String text : List.of("0", "1", "-0", "17", "9007199254740992")) {
            assertThat(Json.integer(read(text).value)).as(text).isEqualTo(Long.parseLong(text));
        }
        for (String text : List.of("1.0", "1e0", "10E-1", "-1", "9007199254740993", "99999999999999999",
                "123456789012345678901234567890", "\"1\"", "true", "null", "[1]", "0.5")) {
            assertThat(Json.integer(read(text).value)).as(text).isNull();
        }
        assertThat(Json.integer(null)).isNull();
        // An answer of the API is read by the value that every JSON parser gives.
        for (Map.Entry<String, Long> entry : Map.of("1.0", 1L, "10e-1", 1L, "-0", 0L, "-0.0", 0L, "1.0000000000000001", 1L,
                "9007199254740993", 1L << 53, "9.007199254740992e15", 1L << 53, "1e-400", 0L).entrySet()) {
            assertThat(Json.whole(read(entry.getKey()).value)).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        for (String text : List.of("0.5", "-1", "9007199254740994", "1e400", "-1e400", "\"1\"", "{}", "false")) {
            assertThat(Json.whole(read(text).value)).as(text).isNull();
        }
    }

    @Test
    void oneKindOfValueIsNotTakenForAnother() {
        JsonElement value = read("{\"s\":\"true\",\"b\":true,\"n\":1,\"l\":[],\"o\":{},\"z\":null}").value;
        assertThat(Json.text(Json.member(value, "s"))).isEqualTo("true");
        assertThat(Json.isTrue(Json.member(value, "b"))).isTrue();
        assertThat(Json.isTrue(Json.member(value, "s"))).isFalse();
        for (String name : List.of("b", "n", "l", "o", "z", "none")) {
            assertThat(Json.text(Json.member(value, name))).as(name).isNull();
        }
        for (String name : List.of("s", "n", "l", "o", "z", "none")) {
            assertThat(Json.flag(Json.member(value, name))).as(name).isNull();
        }
        assertThat(Json.member(read("[]").value, "s")).isNull();
        assertThat(Json.member(null, "s")).isNull();
        assertThat(Json.isText(null, "s")).isFalse();
    }

    // --- writing ---------------------------------------------------------------------------------------

    private static String written(JsonElement value) throws Exception {
        return new String(JsonText.utf8(value, 1 << 20), StandardCharsets.UTF_8);
    }

    @Test
    void theSpellingIsThatOfTheOtherClients() throws Exception {
        JsonObject value = new JsonObject();
        value.addProperty("text", "a\"\\/\b\f\n\r\t\u0001\u001f\u007f<>&'=\u00e9\u2028\ud83d\ude00");
        value.add("none", JsonNull.INSTANCE);
        value.addProperty("yes", true);
        JsonArray list = new JsonArray();
        list.add(7);
        list.add(1.5);
        list.add(new BigDecimal("1E+3"));
        list.add(new JsonArray());
        list.add(new JsonObject());
        value.add("list", list);
        assertThat(written(value)).isEqualTo("{\"text\":\"a\\\"\\\\/\\b\\f\\n\\r\\t\\u0001\\u001f\u007f<>&'=\u00e9\u2028"
                + "\ud83d\ude00\",\"none\":null,\"yes\":true,\"list\":[7,1.5,1E+3,[],{}]}");
        assertThat(new String(JsonText.ascii(value), StandardCharsets.US_ASCII)).isEqualTo(
                "{\"text\":\"a\\\"\\\\/\\b\\f\\n\\r\\t\\u0001\\u001f\\u007f<>&'=\\u00e9\\u2028\\ud83d\\ude00\","
                        + "\"none\":null,\"yes\":true,\"list\":[7,1.5,1E+3,[],{}]}");
        assertThat(written(new JsonPrimitive("a"))).isEqualTo("\"a\"");
        // Only the ASCII form has a spelling for half of a surrogate pair.
        assertThat(new String(JsonText.ascii(new JsonPrimitive("\ud800x\udc00")), StandardCharsets.US_ASCII))
                .isEqualTo("\"\\ud800x\\udc00\"");
    }

    /** A job file is written like this when its batch may exist, and a small process has no room for a second copy then. */
    @Test
    void anAsciiTextIsWrittenOnceIntoBytesOfItsLength() throws Exception {
        JsonObject value = new JsonObject();
        value.addProperty("long", "x".repeat(3 << 20));
        value.addProperty("escaped", "\n\u00e9".repeat(100_000) + "x");
        JsonArray list = new JsonArray();
        for (int at = 0; at < 2000; at++) { list.add("id-" + at); }
        value.add("list", list);
        ThreadMXBean thread = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = thread.getCurrentThreadAllocatedBytes();
        byte[] text = JsonText.ascii(value);
        long taken = thread.getCurrentThreadAllocatedBytes() - before;
        // Gson has no such form, but this text has no other character that the two write differently.
        assertThat(new String(text, StandardCharsets.US_ASCII)).isEqualTo(value.toString().replace("\u00e9", "\\u00e9"));
        assertThat(taken).isBetween((long) text.length, text.length * 5L / 4);
    }

    @Test
    void whatJsonCannotSayIsNotWritten() {
        JsonObject self = new JsonObject();
        JsonArray list = new JsonArray();
        list.add(self);
        self.add("self", list);
        Number odd = new Number() {
            private static final long serialVersionUID = 1L;
            @Override public int intValue() { return 1; }
            @Override public long longValue() { return 1; }
            @Override public float floatValue() { return 1; }
            @Override public double doubleValue() { return 1; }
            @Override public String toString() { return "1,\"more\":2"; }
        };
        JsonObject named = new JsonObject();
        named.addProperty("a\udc00", 1);
        for (JsonElement value : List.of(self, new JsonPrimitive(Double.NaN), new JsonPrimitive(Double.NEGATIVE_INFINITY),
                new JsonPrimitive(odd), new JsonPrimitive("\ud800"), new JsonPrimitive("\ude00\ud83d"), named)) {
            assertThatThrownBy(() -> JsonText.utf8(value, 1 << 20)).isInstanceOfSatisfying(JsonText.Refused.class,
                    refused -> assertThat(refused.isTooLong()).isFalse()).hasMessage("not JSON");
        }
    }

    @Test
    void whatIsTooLongIsNotWrittenToItsEnd() throws Exception {
        JsonArray many = new JsonArray();
        for (int at = 0; at < 100; at++) { many.add("abcdefgh"); }
        assertThat(JsonText.utf8(many, 1101)).hasSize(1101);
        for (JsonElement value : List.of(many, new JsonPrimitive("a".repeat(1099)), new JsonPrimitive("\u20ac".repeat(400)))) {
            assertThatThrownBy(() -> JsonText.utf8(value, 1100)).isInstanceOfSatisfying(JsonText.Refused.class,
                    refused -> assertThat(refused.isTooLong()).isTrue());
        }
        assertThat(JsonText.utf8(new JsonPrimitive("a".repeat(1098)), 1100)).hasSize(1100);
        assertThat(JsonText.ascii(many, 1101)).hasSize(1101);
        assertThatThrownBy(() -> JsonText.ascii(many, 1100)).hasMessage("too long");
        // The length of a text is looked at before the text itself, and that of a number before its form.
        assertThatThrownBy(() -> JsonText.utf8(new JsonPrimitive("a".repeat(1101) + "\ud800"), 1100)).hasMessage("too long");
        for (String digits : List.of("1".repeat(1101), "1".repeat(1100) + "x")) {
            assertThatThrownBy(() -> JsonText.ascii(new JsonPrimitive(new SpelledNumber(digits)), 1100)).hasMessage("too long");
        }
        assertThat(JsonText.ascii(new JsonPrimitive(new SpelledNumber("1".repeat(1100))), 1100)).hasSize(1100);
        // Nothing is looked at that comes after the last byte that fits.
        AtomicInteger asked = new AtomicInteger();
        many.add(new JsonPrimitive(new Number() {
            private static final long serialVersionUID = 1L;
            @Override public int intValue() { return 1; }
            @Override public long longValue() { return 1; }
            @Override public float floatValue() { return 1; }
            @Override public double doubleValue() { return 1; }
            @Override public String toString() { return "" + asked.incrementAndGet(); }
        }));
        assertThatThrownBy(() -> JsonText.utf8(many, 1050)).isInstanceOf(JsonText.Refused.class);
        assertThat(asked).hasValue(0);
        assertThat(JsonText.utf8(many, 1200)).hasSize(1103);
    }

    // --- texts made at random, each with its facts known from how it was made --------------------------

    private static final class Maker {
        private static final List<String> NAMES = List.of("a", "b", "status", "", "\\", "\"", "\u00e9", "{", "}:,[", "1", "\ud83d\ude00");
        private final Random random = new Random(20_261_224);
        private boolean duplicate;
        private Map<String, String> members;

        private <T> T pick(List<T> from) { return from.get(random.nextInt(from.size())); }

        private String space() { return pick(List.of("", "", "", " ", "\n", "\t \r\n")); }

        private String spell(String text) throws JsonText.Refused {
            if (random.nextInt(3) > 0) {
                return new String(JsonText.utf8(new JsonPrimitive(text), 1 << 20), StandardCharsets.UTF_8);
            }
            StringBuilder out = new StringBuilder("\"");
            for (char c : text.toCharArray()) { out.append(String.format("\\u%04x", (int) c)); }
            return out.append('"').toString();
        }

        private String value(int depth) throws JsonText.Refused {
            switch (random.nextInt(depth > 3 ? 5 : 8)) {
                case 0: return pick(List.of("true", "false", "null"));
                case 1: return spell(pick(NAMES));
                case 2: return pick(List.of("0", "-0", "17", "-9007199254740993"));
                case 3: return pick(List.of("1.0", "-0.5", "1e3", "2E-7", "0.10e+2"));
                case 4: return pick(List.of("[]", "{}", "[ ]", "{ }"));
                case 5:
                    List<String> items = new ArrayList<>();
                    for (int count = 1 + random.nextInt(3); count > 0; count--) { items.add(space() + value(depth + 1) + space()); }
                    return "[" + String.join(",", items) + "]";
                default:
                    return object(depth);
            }
        }

        private String object(int depth) throws JsonText.Refused {
            Set<String> seen = new HashSet<>();
            List<String> parts = new ArrayList<>();
            for (int count = 1 + random.nextInt(4); count > 0; count--) {
                String name = pick(NAMES);
                if (!seen.add(name)) { duplicate = true; }
                String text = value(depth + 1);
                if (depth == 0) { members.put(name, text); }
                parts.add(space() + spell(name) + space() + ":" + space() + text + space());
            }
            return "{" + String.join(",", parts) + "}";
        }

        private String next() throws JsonText.Refused {
            duplicate = false;
            members = new LinkedHashMap<>();
            return space() + value(0) + space();
        }
    }

    @Test
    void theReaderAgreesWithTenThousandTextsAndWithGson() throws Exception {
        Maker maker = new Maker();
        int duplicates = 0;
        int members = 0;
        for (int round = 0; round < 10_000; round++) {
            String text = maker.next();
            StrictJson.Document document = read(text);
            assertThat(document).as(text).isNotNull();
            assertThat(document.duplicate).as(text).isEqualTo(maker.duplicate);
            for (Map.Entry<String, String> member : maker.members.entrySet()) {
                assertThat(spelled(document, member.getKey())).as(text).isEqualTo(member.getValue());
                assertThat(Json.member(document.value, member.getKey())).isEqualTo(read(member.getValue()).value);
            }
            // Gson's strict parser takes the same text for the same value, but for a member given twice.
            if (!maker.duplicate) {
                assertThat(document.value).as(text).isEqualTo(JsonParser.parseString(text));
            }
            assertThat(read(written(document.value)).value).isEqualTo(document.value);
            assertThat(StrictJson.read(JsonText.ascii(document.value)).value).isEqualTo(document.value);
            duplicates += maker.duplicate ? 1 : 0;
            members += maker.members.size();
            // One character less or more, and it is read as another text or not at all. It never fails otherwise.
            int at = maker.random.nextInt(text.length());
            read(text.substring(0, at) + text.substring(at + 1));
            read(text.substring(0, at) + maker.pick(List.of("\"", "\\", "{", "]", ",", "\u0000", "1", "\ud800")) + text.substring(at));
        }
        assertThat(duplicates).isGreaterThan(300);
        assertThat(members).isGreaterThan(5000);
    }
}
