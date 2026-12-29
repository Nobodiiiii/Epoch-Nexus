package com.nobodiiiii.nexus.gpu;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.Ready;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Descriptor;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Identity;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Offer;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.View;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.protocol.TransportHello;
import com.nobodiiiii.nexus.protocol.WireCodec;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL32C.*;

/** Offline GPU gate. The coordinator owns both anonymous child pipes and their process identities. */
public final class GpuBridgeFixture {
    private static final long TIMEOUT = 15;
    private static final int FRAMES = 324;
    private static final int[] FORMATS = {RGBA8, R32F, RGBA8, RGBA8};
    private static final int WIDTH = 19, HEIGHT = 11;
    private static final String END_OF_PIPE = "<end-of-pipe>";

    public static void main(String[] args) throws Exception {
        if (args[0].equals("worker")) worker(Path.of(args[1]));
        else {
            Path libraries = Path.of(args[0]);
            Path run = Files.createTempDirectory(Path.of(args[1]), "fixture-");
            require(System.getProperty("nexus.fixture.java21") != null, "Java 21 required for the 1.21.1 renderer");
            verify(libraries, run, "3.3.1", "3.3.3");
            verify(libraries, run, "3.3.3", "3.3.1");
        }
    }

    private static void verify(Path libraries, Path run, String from, String to) throws Exception {
        Path pair = Files.createDirectory(run.resolve(from + "-to-" + to));
        try (Peer producer = new Peer(libraries, pair, "producer", from); Peer consumer = new Peer(libraries, pair, "consumer", to)) {
            require(producer.luid == consumer.luid && producer.frequency == consumer.frequency, "Different adapters or QPC frequencies");
            long generation = 1;
            long before = producer.qpc(), other = consumer.qpc(), after = producer.qpc();
            require(before <= other && other <= after, "Cross-JVM QPC is not in the same monotonic clock domain");
            System.out.printf("%s -> %s | renderer=%s | LUID=%016x | QPC=%d Hz%n", from, to, producer.renderer, producer.luid, producer.frequency);
            System.out.printf("  producer %s%n  consumer %s%n", producer.extensions, consumer.extensions);
            System.out.println("  PASS both hidden WGL windows validated the Win32 ABI before probing GPU sharing");
            int common = producer.mask & consumer.mask;
            int extOpen = (common & EXT) != 0 ? connect(producer, consumer, (common & WGL) != 0 ? 0 : EXT, generation++, WIDTH, HEIGHT) : UNSUPPORTED;
            int selected = EXT;
            if (extOpen != OK) {
                System.out.printf("  EXT unsupported (%s)%n", (common & EXT) == 0 ? "required GL extensions or LUID unavailable" : "texture/fence open status " + extOpen);
                selected = WGL;
                int wglOpen = connect(producer, consumer, WGL, generation++, WIDTH, HEIGHT);
                require(wglOpen == OK, "Neither real GPU backend opened, WGL=" + wglOpen);
            }
            long active = generation - 1;
            selected = Integer.parseInt(producer.ask("BACKEND")[0]);
            latencyAndOwnership(producer, consumer, active);
            samples(producer, consumer, active, selected);
            retire(producer, consumer);

            // Exercise WGL even on an EXT-capable machine and rebuild with different dimensions.
            long resized = generation++;
            require(connect(producer, consumer, WGL, resized, WIDTH + 4, HEIGHT + 2) == OK, "WGL copy fallback/resize failed");
            expect(consumer, STALE, "READ", active, 0, 10, 1000);
            int writerFlags = Integer.parseInt(await(() -> producer.ask("FLAGS"), "0")[1]);
            int readerFlags = Integer.parseInt(await(() -> consumer.ask("FLAGS"), "0")[1]);
            require((writerFlags & readerFlags & WGL_COPY) != 0, "WGL private copy flag missing");
            System.out.printf("  WGL direct registration: producer=%s consumer=%s. Private same-adapter copy active.%n",
                (writerFlags & WGL_DIRECT_REGISTERED) != 0, (readerFlags & WGL_DIRECT_REGISTERED) != 0);
            latencyAndOwnership(producer, consumer, resized);
            samples(producer, consumer, resized, WGL);
            retire(producer, consumer);
            expect(producer, WRONG_ADAPTER, "BAD_LUID", WGL, WIDTH, HEIGHT, generation);
            expect(producer, WRONG_ADAPTER, "BAD_NATIVE_LUID", WGL, WIDTH, HEIGHT, generation);

            // A bounded number of native stream cells is available. Reopening beyond that count
            // while running real copies also checks that retire frees both sides' stream cells.
            for (int i = 0; i < 13; i++) {
                long current = generation++;
                require(connect(producer, consumer, WGL, current, WIDTH, HEIGHT) == OK, "WGL stream reopened after retire");
                transfer(producer, consumer, current, 0, 1, 2100 + i);
                retire(producer, consumer);
            }
            long fault = generation++;
            require(connect(producer, consumer, WGL, fault, WIDTH, HEIGHT) == OK, "Device-loss fixture open");
            expectRetry(producer, "BEGIN", 0, 1, 2601);
            expectRetry(producer, "END", 0, 1);
            await(() -> producer.ask("READY", 0), Long.toString(1));
            await(() -> consumer.ask("READ", fault, 0, 1, 2601), "0");
            expect(consumer, DEVICE_LOST, "DEVICE_LOST");
            await(() -> consumer.ask("CLOSED_STREAM"), "1");
            require(consumer.ask("BACKEND")[0].equals("0"), "Injected device failure did not retire GPU sharing");
            retire(producer, consumer);
            long restarted = generation++;
            require(connect(producer, consumer, WGL, restarted, WIDTH, HEIGHT) == OK, "Reopen after device loss failed");
            transfer(producer, consumer, restarted, 1, 1, 2701);
            expectRetry(producer, "BEGIN", 0, 1, 2702);
            expectRetry(producer, "END", 0, 1);
            await(() -> producer.ask("READY", 0), "1");
            await(() -> consumer.ask("READ", restarted, 0, 1, 2702), "0");
            expect(producer, OK, "FAILURE");
            consumer.kill();
            int peerFault = Integer.parseInt(await(() -> producer.ask("FAULTED"), "1")[1]);
            require(peerFault == PEER_GONE || peerFault == DEVICE_LOST || peerFault == DRIVER_ERROR,
                "Unexpected failure after peer exit: " + peerFault);
            await(() -> producer.ask("CLOSED_STREAM"), "1");
            require(producer.ask("BACKEND")[0].equals("0"), "Dead peer did not retire GPU sharing");
            try (Peer replacement = new Peer(libraries, pair, "replacement", to)) {
                long resuming = generation + 1;
                require(connect(producer, replacement, WGL, resuming, WIDTH, HEIGHT) == OK, "Reopen with new peer failed");
                transfer(producer, replacement, resuming, 0, 1, 2801);
                retire(producer, replacement);
                productionPipeline(producer, replacement, common);
            }
            System.out.printf("  PASS resize, stale generation, wrong LUID, WGL copy, 13 reopen cycles, simulated device loss, peer exit/restart (status=%d)%n",
                peerFault);
        }
    }

    private static void productionPipeline(Peer special, Peer main, int common) throws Exception {
        expect(main, OK, "PIPE_SYNC_OPEN");
        String syncOffer = main.ask("PIPE_SYNC_EXPORT", special.pid, special.created)[0];
        expect(special, OK, "PIPE_SYNC_IMPORT", syncOffer);
        expect(main, OK, "PIPE_SYNC_WRITE", 0, 12345);
        expect(special, OK, "PIPE_SYNC_WAIT_READ", 0, 12345);
        expect(special, OK, "PIPE_SYNC_WRITE", 1, 67890);
        expect(main, OK, "PIPE_SYNC_WAIT_READ", 1, 67890);
        expect(special, OK, "PIPE_SYNC_INFLIGHT_SET", 42, 7);
        expect(main, OK, "PIPE_SYNC_INFLIGHT_CHECK", 42, 7);
        expect(special, OK, "PIPE_SYNC_CLOSE");
        expect(main, OK, "PIPE_SYNC_CLOSE");
        System.out.println("  PASS cross-VM SHM + Win32 Event camera/scene wake and atomic in-flight tracking");
        expect(special, OK, "PIPE_START", 1, WIDTH, HEIGHT, 1);
        expect(main, OK, "PIPE_START", 0, WIDTH, HEIGHT, 1);
        int backend = pipeWait(special, main, () -> {
            int writer = Integer.parseInt(special.ask("PIPE_BACKEND")[0]);
            int reader = Integer.parseInt(main.ask("PIPE_BACKEND")[0]);
            return writer != 0 && writer == reader ? writer : 0;
        });
        expect(main, PENDING, "PIPE_READ", 1);
        for (int i = 1; i <= 12; i++) {
            expect(special, OK, "PIPE_WRITE", i);
            final int sample = i;
            pipeWait(special, main, () -> main.ask("PIPE_READ", sample)[0].equals("0") ? 1 : 0);
            if (i == 1) pipeWait(special, main, () -> main.ask("PIPE_PIN", sample)[0].equals("0") ? 1 : 0);
        }
        expect(main, OK, "PIPE_PIN_CHECK", 1);
        // A compositor can hold its previous scene while a window handoff changes the
        // viewport. Reopening the transport must not require a draw on the old viewport.
        expect(special, OK, "PIPE_RESIZE", WIDTH + 4, HEIGHT + 2, 2);
        expect(main, OK, "PIPE_RESIZE", WIDTH + 4, HEIGHT + 2, 2);
        expect(main, PENDING, "PIPE_READ", 12);
        pipeWait(special, main, () -> {
            int writer = Integer.parseInt(special.ask("PIPE_BACKEND")[0]);
            int reader = Integer.parseInt(main.ask("PIPE_BACKEND")[0]);
            return writer != 0 && writer == reader ? writer : 0;
        });
        expect(special, OK, "PIPE_WRITE", 13);
        pipeWait(special, main, () -> main.ask("PIPE_READ", 13)[0].equals("0") ? 1 : 0);
        expect(main, OK, "PIPE_RETIRED", 1);
        expect(main, OK, "PIPE_UNPIN");
        System.out.println("  PASS resized transport delivered a new scene while old scene remained borrowed");
        var prior = special.ask("PIPE_OFFERS")[0];
        // Coalesce the intermediate viewport exactly as the latest-value control stream can.
        expect(main, OK, "PIPE_RESIZE", WIDTH + 8, HEIGHT + 2, 3);
        expectRetry(main,"PIPE_SIZE",WIDTH + 8);
        expect(main, OK, "PIPE_RESIZE", WIDTH + 4, HEIGHT + 2, 2);
        expectRetry(main,"PIPE_SIZE",WIDTH + 4);
        pipeWait(special, main, () -> Integer.parseInt(special.ask("PIPE_BACKEND")[0]) == backend
            && Integer.parseInt(main.ask("PIPE_BACKEND")[0]) == backend ? 1 : 0);
        require(!prior.equals(special.ask("PIPE_OFFERS")[0]),"Reused a one-shot handle after a coalesced viewport change");
        expect(special, OK, "PIPE_WRITE", 14);
        pipeWait(special, main, () -> main.ask("PIPE_READ", 14)[0].equals("0") ? 1 : 0);
        System.out.println("  PASS one-sided resize back to original viewport, fresh offers and no backend downgrade");
        prior = special.ask("PIPE_OFFERS")[0];
        expect(special, OK, "PIPE_STALL");
        require(special.ask("PIPE_BACKEND")[0].equals("0"), "Worker deadline left old lanes active");
        pipeWait(special, main, () -> Integer.parseInt(special.ask("PIPE_BACKEND")[0]) == backend
            && Integer.parseInt(main.ask("PIPE_BACKEND")[0]) == backend ? 1 : 0);
        require(!prior.equals(special.ask("PIPE_OFFERS")[0]), "Timed out worker reused a stale handle");
        expect(main, PENDING, "PIPE_READ", 14);
        expect(special, OK, "PIPE_WRITE", 15);
        pipeWait(special, main, () -> main.ask("PIPE_READ", 15)[0].equals("0") ? 1 : 0);
        System.out.println("  PASS stalled worker retired its lanes, renegotiated and delivered a fresh scene");
        expect(special, OK, "PIPE_CAPS", WGL);
        expect(main, OK, "PIPE_CAPS", WGL);
        pipeWait(special, main, () -> special.ask("PIPE_BACKEND")[0].equals("2") && main.ask("PIPE_BACKEND")[0].equals("2") ? 1 : 0);
        for (int i = 14; i <= 17; i++) {
            expect(special, OK, "PIPE_WRITE", i);
            final int sample = i;
            pipeWait(special, main, () -> main.ask("PIPE_READ", sample)[0].equals("0") ? 1 : 0);
        }
        int generation = 10;
        long playerEpoch = 1;
        for (int selected : new int[]{EXT, WGL}) {
            if ((common & selected) == 0) continue;
            expect(special, OK, "PIPE_CAPS", selected);
            expect(main, OK, "PIPE_CAPS", selected);
            for (int height : new int[]{2001, 2160, 11}) {
                int width = height == 11 ? 19 : 3840;
                // Cover normal scheduling, bounded worker fence waits and returning
                // to asynchronous mode independently for both native backends.
                int budget = height == 2160 ? 2 : 0;
                expect(special, OK, "PIPE_SCENE_WAIT", budget);
                expect(main, OK, "PIPE_SCENE_WAIT", budget);
                expect(special, OK, "PIPE_RESIZE", width, height, generation);
                expect(main, OK, "PIPE_RESIZE", width, height, generation);
                pipeWait(special, main, () -> special.ask("PIPE_BACKEND")[0].equals(Integer.toString(selected))
                    && main.ask("PIPE_BACKEND")[0].equals(Integer.toString(selected)) ? 1 : 0);
                int sceneSample = generation + 3000;
                expect(special, OK, "PIPE_UI_GEOMETRY", generation, 1);
                expect(main, OK, "PIPE_UI_GEOMETRY", generation, 1);
                expect(main, OK, "PIPE_REJECT_SCENE");
                expect(special, OK, "PIPE_WRITE", sceneSample);
                pipeWait(special, main, () -> main.ask("PIPE_LATEST", sceneSample)[0].equals("0") ? 1 : 0);
                expect(special, OK, "PIPE_NATIVE_WRITE", 0, generation);
                final int geometry = generation;
                pipeWait(special, main, () -> main.ask("PIPE_NATIVE_READ", 0, geometry)[0].equals("0") ? 1 : 0);
                var before = List.of(special.ask("PIPE_OFFERS")[0], main.ask("PIPE_OFFERS")[0]);

                expect(special, OK, "PIPE_ROLE", 1, ++playerEpoch);
                expect(main, OK, "PIPE_ROLE", 0, playerEpoch);
                expect(special, OK, "PIPE_REJECT_SCENE");
                expect(main, PENDING, "PIPE_READ", sceneSample);
                expect(special, PENDING, "PIPE_READ", sceneSample);
                expect(main, OK, "PIPE_WRITE", sceneSample + 1);
                pipeWait(main, special, () -> special.ask("PIPE_LATEST", sceneSample + 1)[0].equals("0") ? 1 : 0);
                require(before.equals(List.of(special.ask("PIPE_OFFERS")[0], main.ask("PIPE_OFFERS")[0])),
                    "A player authority change must retain both negotiated stream directions");

                expect(special, OK, "PIPE_UI_GEOMETRY", generation + 1, 3);
                expect(main, OK, "PIPE_UI_GEOMETRY", generation + 1, 3);
                expect(special, PENDING, "PIPE_NATIVE_READ", 0, generation);
                expect(special, PENDING, "PIPE_NATIVE_READ", 1, generation + 1, 2);
                expect(main, OK, "PIPE_NATIVE_WRITE", 1, generation + 1);
                pipeWait(main, special, () -> special.ask("PIPE_NATIVE_READ", 1, geometry + 1)[0].equals("0") ? 1 : 0);
                expect(special, OK, "PIPE_ROLE", 0, ++playerEpoch);
                expect(main, OK, "PIPE_ROLE", 1, playerEpoch);
                System.out.printf("  PASS %s %dx%d both roles, moving SCENE ROI, pixel-exact REMOTE_UI and stale UI/player epochs%n",
                    name(selected), width, height);
                generation += 2;
            }
        }
        expect(special, OK, "PIPE_CAPS", 0);
        expect(main, OK, "PIPE_CAPS", 0);
        pipeWait(special, main, () -> special.ask("PIPE_BACKEND")[0].equals("0") && main.ask("PIPE_BACKEND")[0].equals("0") ? 1 : 0);
        expect(special, OK, "PIPE_NO_GPU");
        expect(main, OK, "PIPE_NO_GPU");
        expect(special, OK, "PIPE_STOP");
        expect(main, OK, "PIPE_STOP");
        System.out.printf("  PASS production %s offer/ack, atomic SCENE without matching early depth, pinned loan through slot rotation, resize, WGL downgrade and no-GPU native path%n",
            name(backend));
    }

    private static int pipeWait(Peer first, Peer second, java.util.function.IntSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
        do {
            var a = first.ask("PIPE_MESSAGE")[0];
            var b = second.ask("PIPE_MESSAGE")[0];
            if (!a.equals("-")) expect(second, OK, "PIPE_ACCEPT", a);
            if (!b.equals("-")) expect(first, OK, "PIPE_ACCEPT", b);
            int result = condition.getAsInt();
            if (result != 0) return result;
            Thread.sleep(2);
        } while (System.nanoTime() < until);
        throw new IllegalStateException("Production GPU pipeline did not progress: " + String.join(" ", first.ask("PIPE_BACKEND"))
            + "/" + String.join(" ", second.ask("PIPE_BACKEND")));
    }

    private static int connect(Peer writer, Peer reader, int backend, long generation, int width, int height) {
        String[] opened = writer.ask("OPEN", backend, width, height, generation);
        int status = Integer.parseInt(opened[0]);
        if (status != OK) return status;
        String[] exported = await(() -> writer.ask("EXPORT", reader.pid, reader.created), "0");
        status = Integer.parseInt(reader.ask("IMPORT", opened[1], width, height, generation, writer.luid, writer.pid, writer.created, exported[1])[0]);
        if (status != OK) retire(writer, reader);
        return status;
    }

    private static void latencyAndOwnership(Peer writer, Peer reader, long generation) throws Exception {
        expectRetry(writer, "BEGIN", 0, 1, 334);
        long started = System.nanoTime();
        var pending = reader.ask("READ", generation, 0, 1, 334);
        long elapsed = System.nanoTime() - started;
        require(Integer.parseInt(pending[0]) == PENDING && elapsed < TimeUnit.MILLISECONDS.toNanos(100), "Consumer waited for the delayed frame");
        Thread.sleep(100);
        expectRetry(writer, "END", 0, 1);
        require(Long.parseLong(await(() -> writer.ask("READY", 0), "1")[1]) > 0, "Missing completion timestamp");
        await(() -> reader.ask("READ", generation, 0, 1, 334), "0");
        expect(writer, BUSY, "BEGIN", 0, 2, 335);
        transfer(writer, reader, generation, 1, 1, 335);
        expectRetry(reader, "RELEASE", 0);
        transfer(writer, reader, generation, 0, 2, 336);
        expectRetry(writer, "BEGIN", 0, 3, 337);
        expectRetry(writer, "END", 0, 0);
        expect(reader, PENDING, "READ", generation, 0, 3, 337);
        expectRetry(writer, "BEGIN", 2, 1, 338);
        expectRetry(writer, "END", 2, 1);
        await(() -> writer.ask("READY", 2), "1");
        await(() -> reader.ask("DROP", generation, 2, 1), "0");
        transfer(writer, reader, generation, 2, 2, 339);
        System.out.printf(Locale.ROOT, "  %s 100 ms delay => PENDING (tryBeginRead %.3f ms, round trip %.3f ms), held slot BUSY, discard/no-publish safe%n",
            name(Integer.parseInt(writer.ask("BACKEND")[0])), Long.parseLong(pending[1]) / 1_000_000.0, elapsed / 1_000_000.0);
    }

    private static void samples(Peer writer, Peer reader, long generation, int backend) {
        long started = writer.qpc();
        for (int base = 0; base < FRAMES; base += SLOTS) {
            for (int slot = 0; slot < SLOTS; slot++) {
                expectRetry(writer, "BEGIN", slot, base + slot + 10, base + slot + 1000);
                expectRetry(writer, "END", slot, 1);
            }
            for (int slot = 0; slot < SLOTS; slot++) consume(writer, reader, generation, slot, base + slot + 10, base + slot + 1000);
        }
        String[] written = await(() -> writer.ask("STATS"), "0"), consumed = await(() -> reader.ask("STATS"), "0");
        require(Long.parseLong(written[1]) >= FRAMES && Long.parseLong(consumed[2]) >= FRAMES, "Insufficient real GPU completions");
        checkWglCopies(backend, written, consumed, FRAMES);
        System.out.printf("  %s %d new slots, all four SCENE planes verified (%d ms)%n", name(backend), FRAMES,
            (writer.qpc() - started) * 1000 / writer.frequency);
    }

    private static void transfer(Peer writer, Peer reader, long generation, int slot, long cycle, int marker) {
        expectRetry(writer, "BEGIN", slot, cycle, marker);
        expectRetry(writer, "END", slot, 1);
        consume(writer, reader, generation, slot, cycle, marker);
    }

    private static void consume(Peer writer, Peer reader, long generation, int slot, long cycle, int marker) {
        await(() -> writer.ask("READY", slot), Long.toString(cycle));
        await(() -> reader.ask("READ", generation, slot, cycle, marker), "0");
        expectRetry(reader, "RELEASE", slot);
    }

    private static void checkWglCopies(int backend, String[] written, String[] consumed, int frames) {
        long out = Long.parseLong(written[3]), in = Long.parseLong(consumed[3]);
        if (backend == WGL) require(out >= 3L * frames && in >= 3L * frames, "WGL did not copy the three real planes");
        else require(out == 0 && in == 0, "EXT unexpectedly copied through WGL");
    }

    private static void retire(Peer writer, Peer reader) {
        // Dispose both generations before offering new handles. The writer observes the
        // last release while both processes and their devices are still alive.
        expect(reader, OK, "RETIRE");
        await(() -> reader.ask("CLOSED_STREAM"), "1");
        expect(writer, OK, "RETIRE");
        await(() -> writer.ask("CLOSED_STREAM"), "1");
    }

    private static void expect(Peer peer, int status, Object... command) {
        String[] answer = peer.ask(command);
        require(answer[0].equals(Integer.toString(status)), String.join(" ", answer) + " from " + List.of(command) + ", expected " + status);
    }

    private static void expectRetry(Peer peer, Object... command) { await(() -> peer.ask(command), "0"); }

    private static String[] await(Supplier<String[]> command, String expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
        do {
            String[] answer = command.get();
            if (answer[0].equals(expected)) return answer;
            require(Long.parseLong(answer[0]) >= 0, "GPU operation failed while polling: " + String.join(" ", answer));
            try { Thread.sleep(1); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("GPU operation did not reach " + expected);
    }

    private static String name(int backend) { return backend == EXT ? "EXT" : "WGL"; }

    /** Match SDL's separate window and GL threads. Only query this fixture's hidden drawable. */
    private static void verifyWindowOwner(long root, NativeGpuBridge.WindowInfo info) throws Exception {
        var queue = new LinkedBlockingQueue<FutureTask<Void>>();
        glfwMakeContextCurrent(0);
        try {
            require(NativeGpuBridge.windowInfo() == null, "No window without context or dispatch");
            NativeGpuBridge.windowThread(action -> {
                var task = new FutureTask<Void>(action, null);
                queue.add(task);
                try { task.get(TIMEOUT, TimeUnit.SECONDS); }
                catch (Exception failed) { throw new AssertionError(failed); }
            });
            var render = new FutureTask<Boolean>(() -> {
                glfwMakeContextCurrent(root);
                try {
                    return NativeGpuBridge.onWindowThread(() -> info.equals(NativeGpuBridge.windowInfo()));
                } finally { glfwMakeContextCurrent(0); }
            });
            var worker = new Thread(render, "Fixture GL thread");
            worker.setDaemon(true);
            worker.start();
            var request = queue.poll(TIMEOUT, TimeUnit.SECONDS);
            require(request != null, "Missing window dispatch");
            require(java.util.concurrent.CompletableFuture.supplyAsync(NativeGpuBridge::windowInfo)
                .get(TIMEOUT, TimeUnit.SECONDS) == null, "The delegate must be the window owner");
            request.run();
            require(render.get(TIMEOUT, TimeUnit.SECONDS), "Owner must resolve the render drawable");
            require(NativeGpuBridge.windowInfo() == null, "The delegate must expire on return");
        } finally {
            NativeGpuBridge.windowThread(null);
            glfwMakeContextCurrent(root);
        }
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new IllegalStateException(detail);
    }

    private static final class Peer implements AutoCloseable {
        final Process process;
        final PrintWriter input;
        final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<>();
        final long pid, created, luid, frequency;
        final int mask;
        final String renderer, extensions;
        boolean killed;
        boolean crashed;

        Peer(Path libraries, Path pair, String role, String version) throws Exception {
            Path home = Files.createDirectory(pair.resolve(role));
            String separator = System.getProperty("path.separator");
            var classpath = new ArrayList<String>();
            classpath.add(System.getProperty("java.class.path"));
            for (String group : List.of("lwjgl", "lwjgl-glfw", "lwjgl-opengl")) {
                for (String suffix : List.of(".jar", "-natives-windows.jar")) {
                    Path jar = libraries.resolve("org/lwjgl/" + group + "/" + version + "/" + group + "-" + version + suffix);
                    require(Files.isRegularFile(jar), "Missing offline LWJGL runtime " + jar);
                    classpath.add(jar.toString());
                }
            }
            String java = System.getProperty(version.equals("3.3.3") ? "nexus.fixture.java21" : "nexus.fixture.java");
            process = new ProcessBuilder(java, "-Djava.io.tmpdir=" + home,
                "-XX:ErrorFile=" + home.resolve("hs_err_pid%p.log"), "-XX:-CreateCoredumpOnCrash",
                "-Dorg.lwjgl.system.SharedLibraryExtractPath=" + home.resolve("lwjgl"), "-cp", String.join(separator, classpath),
                GpuBridgeFixture.class.getName(), "worker", home.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            input = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8);
            Thread reader = new Thread(() -> {
                try (var lines = process.inputReader(StandardCharsets.UTF_8)) {
                    for (String line; (line = lines.readLine()) != null;) {
                        if (line.startsWith("#")) System.err.println(line);
                        output.add(line);
                    }
                } catch (IOException broken) { System.err.println(broken); }
                finally { output.add(END_OF_PIPE); }
            }, "nexus-fixture-" + role);
            reader.setDaemon(true);
            reader.start();
            try {
                String[] hello = answer();
                require(hello[0].equals("HELLO"), "Unexpected GPU worker greeting " + String.join(" ", hello));
                pid = Long.parseLong(hello[1]);
                created = Long.parseLong(hello[2]);
                luid = Long.parseLong(hello[3]);
                frequency = Long.parseLong(hello[4]);
                mask = Integer.parseInt(hello[5]);
                renderer = hello[6];
                extensions = hello[7];
                require(pid == process.pid() && hello[8].startsWith(version), "Child process/version mismatch: " + hello[8]);
            } catch (RuntimeException failure) {
                kill();
                throw failure;
            }
        }

        String[] ask(Object... command) {
            var fields = new ArrayList<String>(command.length);
            for (Object field : command) fields.add(field.toString());
            input.println(String.join("\t", fields));
            try { return answer(); }
            catch (RuntimeException failure) { throw new IllegalStateException("GPU worker command " + command[0], failure); }
        }

        private String[] answer() {
            try {
                String response = output.poll(TIMEOUT, TimeUnit.SECONDS);
                require(response != null && !response.equals(END_OF_PIPE), "GPU worker did not respond (PID " + process.pid() + ")");
                if (response.startsWith("#")) {
                    crashed = true;
                    process.waitFor(TIMEOUT, TimeUnit.SECONDS);
                    throw new IllegalStateException("GPU worker JVM failed (PID " + process.pid() + ")");
                }
                return response.split("\t");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }

        long qpc() { return Long.parseLong(ask("QPC")[0]); }

        void kill() throws InterruptedException {
            process.destroyForcibly();
            require(process.waitFor(TIMEOUT, TimeUnit.SECONDS), "Fixture worker did not exit");
            killed = true;
        }

        @Override public void close() throws InterruptedException {
            try {
                if (!killed && !crashed && process.isAlive()) {
                    expect(this, OK, "QUIT");
                    require(process.waitFor(TIMEOUT, TimeUnit.SECONDS), "GPU worker exit timed out, PID " + pid);
                    require(process.exitValue() == 0, "GPU worker PID " + pid + " exited with " + process.exitValue());
                }
            } finally {
                input.close();
                if (process.isAlive()) kill();
            }
        }
    }

    private static void worker(Path home) throws Exception {
        require(!GpuBridgeLoader.load(home, false).available(), "Non-client may not load the bridge");
        var load = GpuBridgeLoader.load(home, true);
        require(load.available(), "GPU DLL load failed: " + load.detail());
        try (var errors = GLFWErrorCallback.createPrint(System.err)) {
            errors.set();
            require(glfwInit(), "GLFW initialization failed");
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 5);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            long root = glfwCreateWindow(1, 1, "Epoch Nexus GPU fixture", 0, 0);
            require(root != 0, "Hidden fixture context unavailable");
            glfwMakeContextCurrent(root);
            var info = NativeGpuBridge.windowInfo();
            require(info != null && info.pid() == NativeGpuBridge.identity().pid() && !info.visible() && !info.foreground()
                && info.right() > info.left() && info.bottom() > info.top(), "A hidden drawable reports its Win32 client rectangle before GPU probe");
            require(!NativeGpuBridge.windowTransfer(info, NativeGpuBridge.WINDOW_RAISE), "Reject a same-process target");
            verifyWindowOwner(root, info);
            var context = new OffscreenContext(new GlfwWorker(root));
            context.started().get(TIMEOUT, TimeUnit.SECONDS);
            var fixture = new Endpoint(context);
            glfwMakeContextCurrent(root);
            GL.createCapabilities();
            try (var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                 var output = new PrintWriter(System.out, true, StandardCharsets.UTF_8)) {
                output.println(context.submit(fixture::hello).get(TIMEOUT, TimeUnit.SECONDS));
                for (String line; (line = lines.readLine()) != null;) {
                    if (line.equals("QUIT")) {
                        fixture.bridge.closeAsync().get(TIMEOUT, TimeUnit.SECONDS);
                        output.println("0");
                        break;
                    }
                    String[] fields = line.split("\t");
                    if (fields[0].startsWith("PIPE_")) output.println(fixture.pipe(fields));
                    else output.println(context.submit(() -> fixture.command(fields)).get(TIMEOUT, TimeUnit.SECONDS));
                }
            } finally {
                fixture.stopPipe();
                fixture.bridge.closeAsync().get(TIMEOUT, TimeUnit.SECONDS);
                context.release().get(TIMEOUT, TimeUnit.SECONDS);
                context.destroyWindow();
                GL.setCapabilities(null);
                glfwMakeContextCurrent(0);
                glfwDestroyWindow(root);
                glfwTerminate();
                glfwSetErrorCallback(null);
            }
        }
    }

    private static final class Endpoint {
        private final OffscreenContext context;
        final GpuFrameTransport bridge;
        final View[] views = new View[SLOTS];
        private ByteBuffer rgba;
        private FloatBuffer depth;
        private int width, height;
        private ZoneGpuFrames pipeline;
        private int pipeWidth, pipeHeight;
        private int pipeMask = EXT | WGL;
        private long pipeResource, pipeUi, pipePlayer = 1;
        private boolean pipeActive;
        private int pipeScreen;

        private ZoneGpuFrames.Image pinned;
        private long fastSync;
        private long[] fastSeq = new long[2];

        Endpoint(OffscreenContext context) {
            this.context = context;
            bridge = new GpuFrameTransport(context);
        }

        String pipe(String[] args) throws Exception {
            return switch (args[0]) {
                case "PIPE_SYNC_OPEN" -> {
                    fastSync = NativeGpuBridge.syncOpen();
                    fastSeq[0] = fastSeq[1] = 0;
                    yield fastSync > 0 ? "0" : Long.toString(fastSync);
                }
                case "PIPE_SYNC_EXPORT" -> {
                    var res = NativeGpuBridge.syncExport(fastSync, new Identity(num(args, 1), value(args, 2)));
                    require(res.status() == OK && res.data() != null, "syncExport failed: " + res.status());
                    yield Base64.getEncoder().encodeToString(res.data().encode());
                }
                case "PIPE_SYNC_IMPORT" -> {
                    var offer = NativeGpuBridge.SyncOffer.decode(Base64.getDecoder().decode(args[1]));
                    fastSync = NativeGpuBridge.syncImport(offer);
                    fastSeq[0] = fastSeq[1] = 0;
                    yield fastSync > 0 ? "0" : Long.toString(fastSync);
                }
                case "PIPE_SYNC_WRITE" -> {
                    int ch = num(args, 1);
                    int marker = num(args, 2);
                    var buf = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
                    buf.putInt(marker).putLong(marker * 31L);
                    yield NativeGpuBridge.syncWrite(fastSync, ch, buf, 12) > 0 ? "0" : "-1";
                }
                case "PIPE_SYNC_WAIT_READ" -> {
                    int ch = num(args, 1);
                    int marker = num(args, 2);
                    int mask = NativeGpuBridge.syncWait(fastSync, 50);
                    require((mask & (1 << ch)) != 0, "Expected sync event mask for channel " + ch + ", got " + mask);
                    var buf = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN);
                    long seq = NativeGpuBridge.syncRead(fastSync, ch, fastSeq[ch], buf);
                    require(seq > fastSeq[ch] && buf.getInt(0) == 12 && buf.getInt(4) == marker && buf.getLong(8) == marker * 31L,
                        "Mismatched SHM sync payload");
                    fastSeq[ch] = seq;
                    yield "0";
                }
                case "PIPE_SYNC_INFLIGHT_SET" -> Integer.toString(NativeGpuBridge.syncWriteInFlight(fastSync, value(args, 1), value(args, 2)));
                case "PIPE_SYNC_INFLIGHT_CHECK" -> {
                    long[] pair = new long[2];
                    require(NativeGpuBridge.syncReadInFlight(fastSync, pair) && pair[0] == value(args, 1) && pair[1] == value(args, 2),
                        "Mismatched SHM in-flight state");
                    yield "0";
                }
                case "PIPE_SYNC_CLOSE" -> {
                    int st = NativeGpuBridge.syncClose(fastSync);
                    fastSync = 0;
                    yield Integer.toString(st);
                }
                case "PIPE_START" -> {
                    int side = num(args, 1);
                    pipeActive = side == 0;
                    pipeline = new ZoneGpuFrames(side, context, () -> {}, () -> {});
                    resizePipe(num(args, 2), num(args, 3), value(args, 4));
                    yield "0";
                }
                case "PIPE_RESIZE" -> { resizePipe(num(args, 1), num(args, 2), value(args, 3)); yield "0"; }
                case "PIPE_MESSAGE" -> {
                    var message = pipeline.message();
                    if (message != null) {
                        message = message.deepCopy();
                        var hello = WireCodec.decodeTransportHello(Base64.getDecoder().decode(message.get("hello").getAsString()));
                        message.addProperty("hello", Base64.getEncoder().encodeToString(WireCodec.encode(
                            new TransportHello(hello.controlVersion, hello.frameVersion, hello.backendMask & pipeMask, hello.frameBudget))));
                    }
                    yield message == null ? "-" : Base64.getEncoder().encodeToString(message.toString().getBytes(StandardCharsets.UTF_8));
                }
                case "PIPE_CAPS" -> { pipeMask = num(args, 1); yield "0"; }
                case "PIPE_SCENE_WAIT" -> { pipeline.sceneWaitBudget(num(args, 1) * 1_000_000L); yield "0"; }
                case "PIPE_STALL" -> {
                    context.submit(() -> { Thread.sleep(750); return null; }).get(TIMEOUT, TimeUnit.SECONDS);
                    yield "0";
                }
                case "PIPE_ACCEPT" -> {
                    pipeline.accept(JsonParser.parseString(new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8)).getAsJsonObject());
                    yield "0";
                }
                case "PIPE_BACKEND" -> join(pipeline.backend(pipeWidth, pipeHeight));
                case "PIPE_SIZE" -> pipeline.message().get("width").getAsInt()==num(args,1) ? "0" : "1";
                case "PIPE_WRITE" -> {
                    int marker = num(args, 1);
                    size(pipeWidth, pipeHeight);
                    var crop = sceneArea(marker);
                    int[] planes = {texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE), texture(GL_R32F, GL_RED, GL_FLOAT),
                        0, 0, 0, 0, texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE)};
                    for (int i = 2; i < 6; i++)
                        planes[i] = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width / 2, height / 2);
                    int[] buffers = {framebuffer(planes[0]), framebuffer(planes[1]),
                        layerBuffer(planes[2], planes[3]), layerBuffer(planes[4], planes[5]), framebuffer(planes[6])};
                    try {
                        writePixels(planes, marker);
                        require(pipeline.submit(Lane.DEPTH, pipeStamp(10000 + marker), crop, ColorSpace.UNSPECIFIED,
                            new int[]{buffers[1]}, width, height), "Stage early depth with a different sample");
                        if (marker == 1) {
                            require(!pipeline.submit(Lane.SCENE, pipeStamp(marker), crop, ColorSpace.LINEAR,
                                java.util.Arrays.copyOf(buffers, 4), width, height), "Reject incomplete SCENE descriptor");
                            int[] missingList = buffers.clone();
                            missingList[4] = 0;
                            require(!pipeline.submit(Lane.SCENE, pipeStamp(marker), crop, ColorSpace.LINEAR_FRAGMENTS,
                                missingList, width, height), "A sparse scene cannot publish without its list");
                        }
                        require(pipeline.submit(Lane.SCENE, pipeStamp(marker), crop, ColorSpace.LINEAR_FRAGMENTS, buffers, width, height),
                            "Stage all four scene planes together");
                    } finally { glDeleteFramebuffers(buffers); glDeleteTextures(planes); }
                    yield "0";
                }
                case "PIPE_OFFERS" -> {
                    var offers = new java.util.StringJoiner(",");
                    for (var lane : pipeline.message().getAsJsonArray("lanes")) {
                        var value = lane.getAsJsonObject();
                        if (value.has("offer")) offers.add(value.get("offer").getAsString());
                    }
                    yield offers.toString();
                }
                case "PIPE_ROLE" -> {
                    pipeActive = num(args, 1) == 1;
                    pipePlayer = value(args, 2);
                    configurePipe();
                    yield "0";
                }
                case "PIPE_REJECT_SCENE" -> {
                    require(!pipeline.submit(Lane.SCENE, pipeStamp(1), sceneArea(1), ColorSpace.LINEAR, new int[]{1, 1, 1, 1, 1},
                        pipeWidth, pipeHeight), "The ACTIVE endpoint may not publish SCENE");
                    yield "0";
                }
                case "PIPE_LATEST" -> {
                    int marker = num(args, 1);
                    try (var scene = pipeline.acquireLatest(Lane.SCENE, pipeStamp(marker), id -> id >= marker)) {
                        if (scene == null) yield "1";
                        verifyScene(scene, marker);
                    }
                    yield "0";
                }
                case "PIPE_READ" -> {
                    int marker = num(args, 1);
                    try (var scene = pipeline.acquire(Lane.SCENE, pipeStamp(marker), sceneArea(marker))) {
                        if (scene == null) yield "1";
                        verifyScene(scene, marker);
                        require(!pipeline.contains(Lane.DEPTH, pipeStamp(marker), sceneArea(marker)), "Early depth must be independent");
                        require(!pipeline.contains(Lane.SCENE, pipeStamp(marker), pipeArea()), "Wrong crop cannot borrow the slot");
                    }
                    yield "0";
                }
                case "PIPE_PIN" -> {
                    int sample = num(args, 1);
                    pinned = pipeline.acquire(Lane.SCENE, pipeStamp(sample), sceneArea(sample));
                    yield pinned == null ? "1" : "0";
                }
                case "PIPE_PIN_CHECK" -> { verifyScene(pinned, num(args, 1)); yield "0"; }
                case "PIPE_RETIRED" -> {
                    int marker = num(args,1);
                    require(pinned != null && pinned.stamp().cameraSampleId()==marker
                        && pinned.stamp().width()!=pipeWidth,"Expected a loan from the retired viewport");
                    size(pinned.stamp().width(),pinned.stamp().height());
                    try {
                        checkPixels(new int[]{pinned.texture(0), pinned.texture(1), pinned.texture(2), pinned.texture(3)}, marker, pinned.area());
                    } finally { size(pipeWidth,pipeHeight); }
                    yield "0";
                }
                case "PIPE_UNPIN" -> { pinned.close(); pinned = null; yield "0"; }
                case "PIPE_NO_GPU" -> {
                    require(pipeline.backend(pipeWidth, pipeHeight) == 0
                        && pipeline.acquire(Lane.SCENE, pipeStamp(1), sceneArea(1)) == null
                        && !pipeline.submit(Lane.SCENE, pipeStamp(2), sceneArea(2), ColorSpace.LINEAR, new int[]{1, 1, 1, 1, 1}, pipeWidth, pipeHeight),
                        "Unavailable extensions leave the local world to the native drawing path");
                    yield "0";
                }
                case "PIPE_UI_GEOMETRY" -> {
                    pipeUi = value(args, 1);
                    pipeScreen = num(args, 2);
                    configurePipe();
                    yield "0";
                }
                case "PIPE_NATIVE_WRITE" -> {
                    int kind = num(args, 1);
                    var stamp = nativeStamp(kind, value(args, 2), pipeScreen, pipeWidth, pipeHeight);
                    size(pipeWidth, pipeHeight);
                    int texture = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE);
                    int fbo = framebuffer(texture);
                    try {
                        writeNativePixels(texture, kind);
                        require(pipeline.submit(Lane.FINAL, stamp, pipeArea(), ColorSpace.LINEAR, new int[]{fbo}, width, height),
                            "Could not stage native UI lane " + kind);
                    } finally { glDeleteFramebuffers(fbo); glDeleteTextures(texture); }
                    yield "0";
                }
                case "PIPE_NATIVE_READ" -> {
                    int kind = num(args, 1);
                    int revision = args.length == 4 ? num(args, 3) : pipeScreen;
                    var stamp = nativeStamp(kind, value(args, 2), revision, pipeWidth, pipeHeight);
                    try (var image = pipeline.acquire(Lane.FINAL, stamp, pipeArea())) {
                        if (image == null) yield "1";
                        size(pipeWidth, pipeHeight);
                        checkNativePixels(image.texture(0), kind);
                    }
                    yield "0";
                }
                case "PIPE_STOP" -> { stopPipe(); yield "0"; }
                default -> throw new IllegalArgumentException(args[0]);
            };
        }

        private void resizePipe(int width, int height, long epoch) {
            pipeWidth = width;
            pipeHeight = height;
            pipeResource = epoch;
            pipeUi = epoch;
            pipeScreen = 0;
            configurePipe();
        }

        private void configurePipe() {
            pipeline.configure(pipeWidth, pipeHeight, pipeResource, pipeUi, pipePlayer, 1, 7, true, pipeScreen, pipeActive);
        }

        private Stamp nativeStamp(int kind, long ui, int screen, int w, int h) {
            return new Stamp(ZoneScreenWire.sample(screen, kind + 1), ui, pipePlayer, 1, w, h);
        }

        private Stamp pipeStamp(long sample) { return new Stamp(sample, pipeResource, pipePlayer, 1, pipeWidth, pipeHeight); }
        private Area pipeArea() { return new Area(0, 0, pipeWidth, pipeHeight); }
        private Area sceneArea(int marker) {
            int shift = marker % 3;
            return new Area(1 + shift, 2 + shift, pipeWidth - 1, pipeHeight - 1);
        }

        private void verifyScene(ZoneGpuFrames.Image image, int marker) {
            require(image != null && image.stamp().equals(pipeStamp(marker)) && image.area().equals(sceneArea(marker))
                && image.colorSpace() == ColorSpace.LINEAR_FRAGMENTS, "Scene stamp, ROI and all textures are from one borrowed slot");
            size(pipeWidth, pipeHeight);
            checkPixels(new int[]{image.texture(0), image.texture(1), image.texture(2), image.texture(3)}, marker, image.area());
        }

        void stopPipe() throws Exception {
            if (pipeline == null) return;
            if (pinned != null) { pinned.close(); pinned = null; }
            pipeline.releaseRenderObjects();
            pipeline.close();
            pipeline.closed().get(TIMEOUT, TimeUnit.SECONDS);
            pipeline = null;
        }

        String hello() {
            var id = NativeGpuBridge.identity();
            var caps = NativeGpuBridge.probe();
            var gl = GL.getCapabilities();
            String extensions = "memory=" + gl.GL_EXT_memory_object_win32 + " semaphore=" + gl.GL_EXT_semaphore_win32
                + " keyed=" + gl.GL_EXT_win32_keyed_mutex + " probe=" + caps.status() + " mask=" + caps.data().backends();
            return join("HELLO", id.pid(), id.created(), caps.data().luid(), caps.data().frequency(), caps.data().backends(),
                glGetString(GL_RENDERER), extensions, org.lwjgl.Version.getVersion());
        }

        String command(String[] args) throws Exception {
            return switch (args[0]) {
                case "QPC" -> join(NativeGpuBridge.clock().qpc());
                case "OPEN", "BAD_LUID" -> {
                    int selected = num(args, 1);
                    long adapter = args[0].equals("BAD_LUID") ? NativeGpuBridge.probe().data().luid() ^ 1 : 0;
                    int status = bridge.openProducer(desc(args, adapter));
                    yield join(status, bridge.nativeBackend());
                }
                case "BAD_NATIVE_LUID" -> join(NativeGpuBridge.openProducer(desc(args, NativeGpuBridge.probe().data().luid() ^ 1)));
                case "EXPORT" -> {
                    var result = bridge.exportTo(new Identity(num(args, 1), value(args, 2)));
                    yield result.status() == OK ? join(OK, Base64.getEncoder().encodeToString(result.data().encode())) : join(result.status());
                }
                case "IMPORT" -> join(bridge.openConsumer(desc(args, value(args, 5)), Offer.decode(Base64.getDecoder().decode(args[8])),
                    new Identity(num(args, 6), value(args, 7))));
                case "BEGIN" -> {
                    int slot = num(args, 1);
                    var result = bridge.tryBeginWrite(slot, value(args, 2));
                    if (result.status() == OK) {
                        views[slot] = result.data();
                        size(bridge.descriptor().width(), bridge.descriptor().height());
                        writePixels(result.data().textures(), num(args, 3));
                    }
                    yield join(result.status());
                }
                case "END", "RELEASE" -> {
                    int slot = num(args, 1);
                    int status = args[0].equals("END") ? bridge.endWrite(views[slot], num(args, 2) != 0) : bridge.endRead(views[slot]);
                    if (status == OK) views[slot] = null;
                    yield status < 0 ? join(status, args[0], slot, bridge.failure(), bridge.timedOut(), bridge.failureHresult())
                        : join(status);
                }
                case "READY" -> {
                    Ready ready = bridge.ready(num(args, 1));
                    yield ready == null ? join(bridge.failure(), Integer.toHexString(bridge.failureHresult())) : join(ready.cycle(), ready.observedQpc());
                }
                case "READ" -> {
                    int slot = num(args, 2);
                    long started = System.nanoTime();
                    var result = bridge.tryBeginRead(new Ready(value(args, 1), slot, value(args, 3), 0));
                    long elapsed = System.nanoTime() - started;
                    if (result.status() == OK) {
                        views[slot] = result.data();
                        size(bridge.descriptor().width(), bridge.descriptor().height());
                        checkPixels(result.data().textures(), num(args, 4), new Area(0, 0, width, height));
                    }
                    yield join(result.status(), elapsed);
                }
                case "DROP" -> join(bridge.drop(new Ready(value(args, 1), num(args, 2), value(args, 3), 0)));
                case "STATS" -> {
                    var stats = bridge.stats();
                    if (stats.status() == OK) yield join(OK, stats.data().ready(), stats.data().consumed(), stats.data().bridgeCopies());
                    yield join(stats.status());
                }
                case "FLAGS" -> {
                    var completion = bridge.completion();
                    yield completion.status() == OK ? join(OK, completion.data().flags()) : join(completion.status());
                }
                case "RETIRE" -> { bridge.retire(); yield "0"; }
                case "DEVICE_LOST" -> join(bridge.fail(DEVICE_LOST));
                case "FAILURE" -> join(bridge.failure());
                case "FAULTED" -> join(bridge.failure() < 0 ? 1 : 0, bridge.failure());
                case "BACKEND" -> join(bridge.nativeBackend());
                case "CLOSED_STREAM" -> bridge.descriptor() == null ? "1" : "0";
                default -> throw new IllegalArgumentException(args[0]);
            };
        }

        private void size(int w, int h) {
            if (width == w && height == h) return;
            if (rgba != null) {
                MemoryUtil.memFree(rgba);
                MemoryUtil.memFree(depth);
            }
            width = w;
            height = h;
            rgba = MemoryUtil.memAlloc(width * height * 4).order(ByteOrder.BIG_ENDIAN);
            depth = MemoryUtil.memAllocFloat(width * height);
        }

        private Descriptor desc(String[] command, long luid) {
            return new Descriptor(num(command, 1), SCENE, num(command, 2), num(command, 3), FORMATS, luid, value(command, 4));
        }

        private void writePixels(int[] textures, int marker) {
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                rgba.putInt((y * width + x) * 4, opaque(x, y, marker));
            glBindTexture(GL_TEXTURE_2D, textures[0]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                depth.put(y * width + x, ramp(x, y, marker));
            glBindTexture(GL_TEXTURE_2D, textures[1]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RED, GL_FLOAT, depth);
            if (textures.length == FORMATS.length) writeNativePixels(textures[2], marker);
            else for (int tile = 0; tile < 4; tile++) {
                for (int y = 0; y < height / 2; y++) for (int x = 0; x < width / 2; x++)
                    rgba.putInt((y * (width / 2) + x) * 4, tilePixel(x, y, marker, tile));
                glBindTexture(GL_TEXTURE_2D, textures[tile + 2]);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width / 2, height / 2, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            }
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                rgba.putInt((y * width + x) * 4, solidPixel(x, y, marker));
            glBindTexture(GL_TEXTURE_2D, textures[textures.length - 1]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, 0);
            require(glGetError() == GL_NO_ERROR, "OpenGL plane upload failed");
        }

        private void checkPixels(int[] textures, int marker, Area area) {
            glBindTexture(GL_TEXTURE_2D, textures[0]);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, textures[1]);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RED, GL_FLOAT, depth);
            int bottom = height - area.bottom(), top = height - area.top();
            for (int y = bottom; y < top; y++) for (int x = area.left(); x < area.right(); x++) {
                int i = y * width + x;
                if (rgba.getInt(4 * i) != opaque(x, y, marker) || depth.get(i) != ramp(x, y, marker))
                    throw new IllegalStateException("Color/depth for scene " + marker + " differ at " + x + "," + y);
            }
            glBindTexture(GL_TEXTURE_2D, textures[2]);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, 0);
            if (area.width() == width && area.height() == height) {
                // Raw bridge ABI tests copy an arbitrary full-size third plane.
                for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                    if (rgba.getInt((y * width + x) * 4) != nativePixel(x, y, marker))
                        throw new IllegalStateException("Raw plane for scene " + marker + " differs at " + x + "," + y);
            } else {
                int w = area.width() / 2, h = area.height() / 2;
                for (int tile = 0; tile < 4; tile++) {
                    int u = area.left() + (tile % 2) * w, v = bottom + (tile / 2) * h;
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
                        if (rgba.getInt(4 * ((y + v) * width + x + u)) != tilePixel(area.left() / 2 + x, bottom / 2 + y, marker, tile))
                            throw new IllegalStateException("Scene " + marker + " tile " + tile + " differs at " + x + "," + y);
                }
            }
            glBindTexture(GL_TEXTURE_2D, textures[3]);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, 0);
            for (int y = bottom; y < top; y++) for (int x = area.left(); x < area.right(); x++) {
                if (rgba.getInt((y * width + x) * 4) != solidPixel(x, y, marker))
                    throw new IllegalStateException("Solid RGB/log-depth for scene " + marker + " differs at " + x + "," + y);
            }
            require(glGetError() == GL_NO_ERROR, "OpenGL scene read failed");
        }

        private static int solidPixel(int x, int y, int marker) {
            // Include sky with nonzero RGB to catch accidental alpha blending or premultiplication.
            int code = (x + 3 * y + marker) & 255;
            return ((marker ^ 127) & 255) << 24 | ((y + 91) & 255) << 16 | ((x ^ y) & 255) << 8 | code;
        }

        private static int tilePixel(int x, int y, int marker, int tile) {
            return (x & 255) << 24 | (y & 255) << 16 | (marker & 255) << 8 | (x + 3 * y + 41 * tile & 255);
        }

        private static int opaque(int x, int y, int marker) {
            return (marker & 255) << 24 | (marker >>> 8 & 255) << 16 | ((3 * y + x) & 255) << 8 | 255;
        }

        private static float ramp(int x, int y, int marker) { return marker / 16.0f + (32 * (y & 31) + (x & 31)) / 1024.0f; }

        private static int nativePixel(int x, int y, int kind) {
            int glyph = (x + 3 * y + kind) & 31;
            int alpha = glyph == 0 || x % 173 == 172 ? 255 : glyph == 1 ? 128 : 0;
            return (alpha * (x & 255) / 255 << 24) | (alpha * (y & 255) / 255 << 16)
                | (alpha * ((x ^ y ^ kind) & 255) / 255 << 8) | alpha;
        }

        private void writeNativePixels(int texture, int kind) {
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                rgba.putInt((y * width + x) * 4, nativePixel(x, y, kind));
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, 0);
        }

        private void checkNativePixels(int texture, int kind) {
            glBindTexture(GL_TEXTURE_2D, texture);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glBindTexture(GL_TEXTURE_2D, 0);
            require(glGetError() == GL_NO_ERROR, "Native lane texture read failed");
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++)
                if (rgba.getInt((y * width + x) * 4) != nativePixel(x, y, kind))
                    throw new IllegalStateException("Native lane " + kind + " differs at " + x + "," + y);
        }

        private static int layerBuffer(int color, int depth) {
            int fbo = framebuffer(color);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, depth, 0);
            require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "Layer framebuffer incomplete");
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            return fbo;
        }

        private int texture(int internal, int format, int type) {
            return texture(internal, format, type, width, height);
        }

        private int texture(int internal, int format, int type, int width, int height) {
            int texture = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexImage2D(GL_TEXTURE_2D, 0, internal, width, height, 0, format, type, 0L);
            glBindTexture(GL_TEXTURE_2D, 0);
            return texture;
        }

        private static int framebuffer(int texture) {
            int frame = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, frame);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "Fixture framebuffer incomplete");
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            return frame;
        }
    }

    private static long value(String[] args, int index) { return Long.parseLong(args[index]); }
    private static int num(String[] args, int index) { return Integer.parseInt(args[index]); }

    private static String join(Object... fields) {
        var text = new ArrayList<String>(fields.length);
        for (Object field : fields) text.add(field.toString());
        return String.join("\t", text);
    }

    private GpuBridgeFixture() {}
}
