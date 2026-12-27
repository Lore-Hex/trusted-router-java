package com.trustedrouter.internal.batches;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A program of the tests in a process of its own. */
final class OwnProcess {
    private OwnProcess() {}

    /** Starts it, with everything that it says in a file that a failure shows. */
    static Process start(Path said, List<String> options, Class<?> program, String... given) throws IOException {
        List<String> line = new ArrayList<>();
        line.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        line.addAll(options);
        line.add(program.getName());
        line.addAll(List.of(given));
        ProcessBuilder process = new ProcessBuilder(line);
        // Too long for a command line on Windows.
        process.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        // They would bring options of their own, and a line that says so.
        process.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"));
        return process.redirectErrorStream(true).redirectOutput(said.toFile()).start();
    }
}
