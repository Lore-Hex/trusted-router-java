package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.errors.InvalidResponseException;
import com.trustedrouter.errors.TrustedRouterException;
import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.Transport;
import com.trustedrouter.internal.WireShape;
import java.io.ByteArrayOutputStream;

/** Batches that are not sealed. They go the way of the client's other calls, and no file is written. */
final class PlainBatches {
    private final Transport transport;

    PlainBatches(Transport transport) {
        this.transport = transport;
    }

    JsonObject create(String endpoint, String model, Iterable<RequestItem> requests, JsonObject pool)
            throws TrustedRouterException {
        return answer("POST", LiveGateway.BATCHES, body(endpoint, model, requests, pool));
    }

    JsonObject retrieve(String batchId) throws TrustedRouterException {
        if (!Values.isBatchId(batchId)) { throw new IllegalArgumentException("not a batch id"); }
        return answer("GET", LiveGateway.BATCHES + "/" + batchId, null);
    }

    private JsonObject answer(String method, String path, byte[] body) throws TrustedRouterException {
        JsonElement answer = Transport.decodeJson(transport.executeBatch(method, path, body));
        try {
            return WireShape.object(answer);
        } catch (InvalidResponseException error) {
            throw new InternalException(502, error.getMessage(), answer, error);
        }
    }

    /** The body of a create, with each request as it was written when it was made. No more than a create can hold is kept. */
    private static byte[] body(String endpoint, String model, Iterable<RequestItem> requests, JsonObject pool)
            throws InternalException {
        JsonObject before = new JsonObject();
        before.addProperty("endpoint", endpoint);
        before.addProperty("model", model);
        if (pool != null) { before.add("pool", pool); }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] start = written(before);
        // The object goes on after its last member.
        out.write(start, 0, start.length - 1);
        out.writeBytes(Bytes.ascii(",\"requests\":["));
        int index = 0;
        for (RequestItem item : requests) {
            SingleSender.requireRunning(); // the caller's own code can have taken long to give it
            if (item == null) { throw refused(index, " is null"); }
            if (item.text == null && !item.tooLong) { throw refused(index, " has a body that JSON cannot say"); }
            if (item.tooLong || out.size() + (index == 0 ? 2L : 3L) + item.text.length > CreateBody.MAX_BYTES) {
                throw refused(index, " does not fit: a create is at most 10 MiB");
            }
            if (index > 0) { out.write(','); }
            out.writeBytes(item.text);
            index++;
        }
        out.writeBytes(Bytes.ascii("]}"));
        return out.toByteArray();
    }

    private static byte[] written(JsonObject value) {
        try {
            return JsonText.utf8(value, CreateBody.MAX_BYTES);
        } catch (JsonText.Refused refused) {
            throw new IllegalArgumentException("the endpoint, the model or the pool cannot be sent as JSON", refused);
        }
    }

    private static IllegalArgumentException refused(int index, String why) {
        return new IllegalArgumentException("requests[" + index + "]" + why);
    }
}
