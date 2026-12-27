package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;

/** A gateway that asks another one. A test overrides what is to be different. */
class AnotherGateway implements Gateway {
    private final Gateway own;

    AnotherGateway(Gateway own) { this.own = own; }

    @Override
    public String apiKey() { return own.apiKey(); }

    @Override
    public int readLimit() { return own.readLimit(); }

    @Override
    public long readMemory() { return own.readMemory(); }

    @Override
    public Reply sealingKey() throws IOException { return own.sealingKey(); }

    @Override
    public Reply create(byte[] body) throws IOException { return own.create(body); }

    @Override
    public Reply read(BatchView view) throws IOException { return own.read(view); }
}
