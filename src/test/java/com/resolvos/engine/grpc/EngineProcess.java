package com.resolvos.engine.grpc;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The real Python engine in its own process, with its deterministic mock model.
 * Needs RESOLVOS_ENGINE_PYTHON: the Python of a ResolveOS-engine virtual environment.
 */
class EngineProcess implements AutoCloseable {

    static final String PYTHON = "RESOLVOS_ENGINE_PYTHON";

    private final Path directory;
    private final Process process;
    final String target;

    EngineProcess(int callbackPort, String token) throws Exception {
        int port = freePort();
        target = "127.0.0.1:" + port;
        directory = Files.createTempDirectory("resolvos-engine");
        ProcessBuilder builder = new ProcessBuilder(System.getenv(PYTHON), "-m", "resolvos_engine.server.main")
                .directory(directory.toFile()) // no .env file here
                .redirectErrorStream(true).redirectOutput(directory.resolve("engine.log").toFile());
        builder.environment().putAll(Map.of(
                "GRPC_HOST", "127.0.0.1", "GRPC_PORT", String.valueOf(port),
                "BACKEND_CALLBACK_TARGET", "127.0.0.1:" + callbackPort,
                "SERVICE_AUTH_TOKEN", token, "LLM_PROVIDER", "mock",
                "CHECKPOINT_BACKEND", "sqlite", "CHECKPOINT_SQLITE_PATH", directory.resolve("checkpoints.db").toString()));
        process = builder.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!accepts(port)) {
            if (!process.isAlive() || System.nanoTime() > deadline) {
                String log = log();
                close();
                throw new IllegalStateException("The engine did not start:\n" + log);
            }
            Thread.sleep(100);
        }
    }

    private String log() throws IOException {
        return Files.readString(directory.resolve("engine.log"));
    }

    @Override
    public void close() throws Exception {
        // On Windows the interpreter of a virtual environment is a launcher for a child process.
        List<ProcessHandle> all = Stream.concat(process.descendants(), Stream.of(process.toHandle())).toList();
        all.forEach(ProcessHandle::destroy);
        for (ProcessHandle handle : all) {
            handle.onExit().get(15, TimeUnit.SECONDS);
        }
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) delete(file);
        }
        delete(directory);
    }

    /** Windows releases the files of an ended process a moment later. */
    private static void delete(Path file) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.deleteIfExists(file);
                return;
            } catch (IOException e) {
                if (attempt == 50) throw e;
                Thread.sleep(100);
            }
        }
    }

    static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean accepts(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
