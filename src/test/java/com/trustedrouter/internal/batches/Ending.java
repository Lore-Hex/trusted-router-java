package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

/**
 * The disk of a process that ends at one of its steps, on the disk or in front of the gateway. Nothing that would
 * come after that step is done, its own cleaning up included.
 */
final class Ending extends Disk {
    /** Stands for the end of the process in a test that goes on. */
    static final class Ended extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** By a step's number, from 1, and its name. */
    private final BiPredicate<Integer, String> when;
    private final Runnable end;
    private final boolean links;
    final List<String> steps = new ArrayList<>();
    private boolean over;

    /** @param links false on a file system that has no hard links */
    Ending(BiPredicate<Integer, String> when, Runnable end, boolean links) {
        this.when = when;
        this.end = end;
        this.links = links;
    }

    Batches batches(World world, Gateway gateway) {
        world.time.disk = this;
        return new Batches(BatchRuntime.withoutProductionTrust(world.time, around(gateway), world.checker));
    }

    private void step(String name) {
        if (!over) {
            steps.add(name);
            over = when.test(steps.size(), name);
            if (over) { end.run(); }
        }
        if (over) { throw new Ended(); }
    }

    /** The two names of a job as they are, and any private one as {@code temporary}. */
    private static String shown(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".tmp") ? "temporary" : name;
    }

    @Override
    FileChannel create(Path file) throws IOException {
        step("before the file " + shown(file));
        FileChannel made = super.create(file);
        try {
            step("after the file " + shown(file));
        } catch (Ended ended) {
            made.close(); // as the system does
            throw ended;
        }
        return made;
    }

    @Override
    void write(FileChannel file, byte[] data) throws IOException {
        step("before the content");
        file.write(ByteBuffer.wrap(data, 0, data.length / 2));
        step("in the middle of the content");
        file.position(0);
        super.write(file, data);
        step("after the content");
    }

    @Override
    void link(Path name, Path existing) throws IOException {
        if (!links) { throw new FileSystemException(name.toString(), null, "Operation not supported"); }
        super.link(name, existing);
        step("named " + shown(name));
    }

    @Override
    void move(Path from, Path to) throws IOException {
        step("before the move to " + shown(to));
        super.move(from, to);
        step("after the move to " + shown(to));
    }

    @Override
    void removeQuietly(Path file) {
        if (over) { return; }
        super.removeQuietly(file);
        step("without the file " + shown(file));
    }

    @Override
    void syncFolder(FileChannel folder) throws IOException {
        super.syncFolder(folder);
        step("synced");
    }

    private Gateway around(Gateway own) {
        return new Gateway() {
            @Override
            public String apiKey() { return own.apiKey(); }

            @Override
            public int readLimit() { return own.readLimit(); }

            @Override
            public Reply sealingKey() throws IOException {
                Reply reply = own.sealingKey();
                step("with the key's answer");
                return reply;
            }

            @Override
            public Reply create(byte[] body) throws IOException {
                step("before the create");
                Reply reply = own.create(body);
                step("with the create's answer");
                return reply;
            }

            @Override
            public Reply read(BatchView view) throws IOException {
                Reply reply = own.read(view);
                step("with the read's answer");
                return reply;
            }
        };
    }
}
