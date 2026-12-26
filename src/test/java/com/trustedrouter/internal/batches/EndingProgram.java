package com.trustedrouter.internal.batches;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;

/** A program that makes a batch, or reads its answers, in a process that ends at one of its steps. */
final class EndingProgram {
    static final int ENDED = 7;
    static final String KEYS = "/unit/keys";

    private EndingProgram() {}

    /** @param given the gateway's base URL, the folder of the job, what to do, and the name of the step that is the last */
    public static void main(String[] given) throws IOException {
        URI base = URI.create(given[0]);
        World world = new World(Path.of(given[1]));
        world.keySet = () -> {
            try (InputStream answer = base.resolve(KEYS).toURL().openStream()) {
                return answer.readAllBytes();
            } catch (IOException missing) {
                throw new UncheckedIOException(missing);
            }
        };
        Ending ending = new Ending((number, name) -> name.equals(given[3]), () -> Runtime.getRuntime().halt(ENDED), true);
        Transport transport = new Transport(TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(given[0]).build());
        Batches batches = ending.batches(world, new LiveGateway(transport.singleSender()));
        if (given[2].equals("create")) {
            batches.create(world.orders().build());
        } else {
            batches.open(world.file()).results().read();
            Runtime.getRuntime().halt(ENDED);
        }
    }
}
