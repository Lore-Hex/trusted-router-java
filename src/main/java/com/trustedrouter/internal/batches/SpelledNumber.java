package com.trustedrouter.internal.batches;

/** A number of a JSON text, in the spelling that it has there. */
final class SpelledNumber extends Number {
    private static final long serialVersionUID = 1L;

    /** Serialized spelling. */
    private final String spelling;

    /** {@code spelling} is a number as RFC 8259 has it. */
    SpelledNumber(String spelling) {
        this.spelling = spelling;
    }

    @Override
    public int intValue() {
        return (int) longValue();
    }

    @Override
    public long longValue() {
        try {
            return Long.parseLong(spelling);
        } catch (NumberFormatException notSpelledAsOne) {
            return (long) doubleValue();
        }
    }

    @Override
    public float floatValue() {
        return (float) doubleValue();
    }

    @Override
    public double doubleValue() {
        return Double.parseDouble(spelling);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SpelledNumber number && spelling.equals(number.spelling);
    }

    @Override
    public int hashCode() {
        return spelling.hashCode();
    }

    /** The spelling. */
    @Override
    public String toString() {
        return spelling;
    }
}
