package com.trustedrouter.batches;

import com.google.gson.JsonObject;

/**
 * One answer, verified and opened. Its text form shows nothing of the request or the answer.
 *
 * <p>{@link #getPlaintext()} has every answer as it opened. The library reads the name, the response and the
 * error from it when it is JSON with 1000 nested levels at most. Of any other answer all three are null. They are
 * null as well when the answer with its values, by a cautious estimate, would take more than a quarter of the memory
 * that this Java process may use. A name that is no text is null too, and so is a response or an error that is not an
 * object: the plaintext has them.
 */
public final class SealedBatchResult {
    private final int index;
    private final String customId;
    private final JsonObject response;
    private final JsonObject error;
    private final String run;
    private final byte[] plaintext;

    /**
     * Creates a SealedBatchResult.
     *
     * @param index the request's position, from 0
     * @param customId the request's own name, or null
     * @param response the response, or null
     * @param error the error, or null
     * @param run the run of a Pool order that gave the answer, or an empty text
     * @param plaintext the answer as it opened
     */
    public SealedBatchResult(int index, String customId, JsonObject response, JsonObject error, String run,
                             byte[] plaintext) {
        this.index = index;
        this.customId = customId;
        this.response = response;
        this.error = error;
        this.run = run;
        this.plaintext = plaintext.clone();
    }

    /**
     * The request's position in the batch, from 0.
     *
     * @return the index
     */
    public int getIndex() { return index; }

    /**
     * The request's own name, as the answer repeats it.
     *
     * @return the {@code custom_id}, or null when the library reads none in the answer
     */
    public String getCustomId() { return customId; }

    /**
     * The response, with its {@code status_code} and {@code body}.
     *
     * @return the response, or null when the library reads none in the answer that is an object
     */
    public JsonObject getResponse() { return response; }

    /**
     * Why there is no response.
     *
     * @return the error, or null when the library reads none in the answer that is an object
     */
    public JsonObject getError() { return error; }

    /**
     * Names the run of a Pool order that gave the answer.
     *
     * @return the run, or an empty text for any other batch
     */
    public String getRun() { return run; }

    /**
     * The answer as it opened, whatever it is.
     *
     * @return a copy of the bytes
     */
    public byte[] getPlaintext() { return plaintext.clone(); }

    @Override
    public String toString() {
        return "SealedBatchResult{index=" + index + ", run=" + run + '}';
    }
}
