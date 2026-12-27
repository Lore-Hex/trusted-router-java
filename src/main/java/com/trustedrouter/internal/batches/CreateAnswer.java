package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;

/**
 * What an answer to a create says, and with it what the client does next. Only {@link Kind#ACCEPTED} and
 * {@link Kind#REFUSED} rest on something that the epoch signed.
 *
 * @param kind what it says
 * @param reason the short stable word for it. For a refusal that is the signed reason
 * @param detail the answer in a few words that quote nothing of it
 * @param signed the receipt or the refusal in base64, as the job file holds it, or null
 * @param param what the answer names of the create: the model, the pool or one of its terms, or null
 */
record CreateAnswer(Kind kind, String reason, String detail, String signed, String param) {
    enum Kind {
        /** With a receipt that verifies. */
        ACCEPTED,
        /** With a refusal that verifies. */
        REFUSED,
        /** The gateway says that a request is not valid. Whether it signed that is still to be looked at. */
        REJECTED,
        /** The {@code seal} block is an unknown field to the instance that answered. */
        NOT_TAKEN,
        /** The instance that answered takes no sealed Pool orders from this account now. */
        POOL_NOT_TAKEN,
        /** Nothing is settled. The same bytes go again while there is time. */
        UNCERTAIN,
        /** The gateway said no, in an answer that nothing signs. */
        STOPPED,
        /** The same, with a 410. */
        GONE
    }

    /** 429 and every 5xx: the gateway cannot answer now. Of no other answer the hint for the next request counts. */
    static boolean isBusy(int status) {
        return status == 429 || status >= 500;
    }

    @Override
    public String toString() { return "CreateAnswer[" + kind + ']'; }

    static CreateAnswer of(Reply reply, BatchView view) throws IOException {
        if (!reply.isAnswer()) { return uncertain("no_answer", Codes.describe(reply)); }
        int status = reply.status();
        if (status == 200 || status == 202) { return accepted(reply, view); }
        if (status == 409) { return conflict(reply, view); }
        if (status == 400) { return badRequest(reply); }
        String code = Codes.of(reply);
        String detail = Codes.describe(reply);
        if (status == 410) { return new CreateAnswer(Kind.GONE, code == null ? "gone" : code, detail, null, null); }
        String reason = code == null ? Integer.toString(status) : code;
        return isBusy(status) ? uncertain(reason, detail) : stopped(reason, detail, null);
    }

    private static CreateAnswer uncertain(String reason, String detail) {
        return new CreateAnswer(Kind.UNCERTAIN, reason, detail, null, null);
    }

    private static CreateAnswer stopped(String reason, String detail, String param) {
        return new CreateAnswer(Kind.STOPPED, reason, detail, null, param);
    }

    private static CreateAnswer accepted(Reply reply, BatchView view) throws IOException {
        try {
            Evidence signed = Evidence.ofCreate(view, reply.status(), reply.body());
            return new CreateAnswer(Kind.ACCEPTED, "accepted", "", signed.receipt, null);
        } catch (SealedFormatException refused) {
            return uncertain("receipt_unverified", "a " + reply.status() + " without a receipt that verifies ("
                    + refused.getReason() + ")");
        }
    }

    private static CreateAnswer conflict(Reply reply, BatchView view) throws IOException {
        String code = Codes.of(reply, ApiAnswers.MAX_REFUSAL_BYTES);
        if ("sealing_key_expired".equals(code)) {
            try {
                Evidence signed = Evidence.ofCreate(view, reply.status(), reply.body());
                return new CreateAnswer(Kind.REFUSED, signed.refusalReason, "", signed.refusal, null);
            } catch (SealedFormatException refused) {
                return uncertain("refusal_unverified", "409 sealing_key_expired without a refusal that verifies ("
                        + refused.getReason() + ")");
            }
        }
        // Another instance may hold the key.
        boolean unsettled = code == null || code.equals("sealing_key_unknown");
        String reason = code == null ? "conflict" : code;
        return unsettled ? uncertain(reason, Codes.describe(reply)) : stopped(reason, Codes.describe(reply), null);
    }

    private static CreateAnswer badRequest(Reply reply) throws IOException {
        int most = ApiAnswers.MAX_REJECTED_BYTES;
        if (reply.body().length > most) {
            return stopped(ApiAnswers.TOO_LARGE, "400 with an answer over " + most + " bytes", null);
        }
        String code = Codes.of(reply, most);
        if ("sealed_request_rejected".equals(code)) { return new CreateAnswer(Kind.REJECTED, code, "", null, null); }
        JsonElement document = Codes.unlessRefused(() -> ApiAnswers.read(reply.body(), most, "answer"));
        String named = Json.text(Json.member(Json.member(document, "error"), "param"));
        // An unknown field is answered so, with its name.
        if ("bad_request".equals(code) && "seal".equals(named)) {
            return new CreateAnswer(Kind.NOT_TAKEN, code, "", null, null);
        }
        // Nothing else that the answer names is shown.
        String param = named != null && (named.equals("pool") || CreateErrors.isTerm(named)) ? named : null;
        String detail = Codes.describe(reply) + (param == null ? "" : ", param " + param);
        if ("sealed_pool_unavailable".equals(code) && "pool".equals(param)) {
            return new CreateAnswer(Kind.POOL_NOT_TAKEN, code, detail, null, param);
        }
        return stopped(code == null ? "bad_request" : code, detail, param);
    }
}
