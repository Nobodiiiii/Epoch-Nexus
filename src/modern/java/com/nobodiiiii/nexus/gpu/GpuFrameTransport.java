package com.nobodiiiii.nexus.gpu;

import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Completion;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Descriptor;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Identity;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Offer;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Result;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.Stats;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.View;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;

import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;

/** One negotiated native texture lane. */
public final class GpuFrameTransport {
    public enum State { FREE, WRITING, GPU_PENDING, READY, READING, RELEASE_PENDING }

    /** Send only over the authenticated frame control path, after both ready prerequisites. */
    public record Ready(long generation, int slot, long cycle, long observedQpc) {}

    public static final class OffscreenContext {
        private final ExecutorService gl = Executors.newSingleThreadExecutor(task -> daemon(task, "nexus-gpu-gl"));
        private final long window;
        private volatile Thread thread;
        private final CompletableFuture<Void> started;

        /** Call on the GLFW owner with the game context as the share window. */
        public OffscreenContext(long shareWindow) {
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            window = GLFW.glfwCreateWindow(1, 1, "Epoch Nexus GPU worker", 0, shareWindow);
            if (window == 0) {
                gl.shutdown();
                throw new IllegalStateException("Offscreen GL context unavailable");
            }
            started = submit(() -> {
                GLFW.glfwMakeContextCurrent(window);
                GL.createCapabilities();
                return null;
            });
        }

        public CompletableFuture<Void> started() { return started; }

        public <T> CompletableFuture<T> submit(Callable<T> action) {
            var result = new CompletableFuture<T>();
            gl.execute(() -> {
                thread = Thread.currentThread();
                try { result.complete(action.call()); }
                catch (Exception | LinkageError failure) { result.completeExceptionally(failure); }
            });
            return result;
        }

        public CompletableFuture<Void> release() {
            var released = submit(() -> {
                GL.setCapabilities(null);
                GLFW.glfwMakeContextCurrent(0);
                return (Void) null;
            });
            gl.shutdown();
            return released;
        }

        /** Destroy on the GLFW owner after release has completed. */
        public void destroyWindow() { GLFW.glfwDestroyWindow(window); }

        private void checkThread() {
            if (Thread.currentThread() != thread) throw new IllegalStateException("GPU operation requires the offscreen GL context");
        }
    }

    private static final class Slot {
        State state = State.FREE;
        long cycle;
        long pendingSince;
        boolean publish;
    }

    private record Stream(long handle, Descriptor descriptor, boolean writer, ProcessHandle peer) {}

    private static final long STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long STARTUP_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long FILETIME_UNIX_MILLIS = 11_644_473_600_000L;
    private final OffscreenContext worker;
    private final Slot[] slots = {new Slot(), new Slot(), new Slot()};
    private final AtomicReferenceArray<Ready> ready = new AtomicReferenceArray<>(SLOTS);
    private final AtomicLong collectQueued = new AtomicLong();
    private final ScheduledExecutorService observer = Executors.newSingleThreadScheduledExecutor(task -> daemon(task, "nexus-gpu-fences"));
    private volatile Stream stream;
    private volatile int failure;
    private volatile int failureHresult;
    private volatile boolean retire;
    private volatile boolean closing;
    private volatile boolean opening;
    private volatile boolean transferred;
    private long generation;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();

    public GpuFrameTransport(OffscreenContext worker) {
        this.worker = worker;
        observer.scheduleWithFixedDelay(this::observe, 1, 2, TimeUnit.MILLISECONDS);
    }

    public int nativeBackend() {
        Stream current = stream;
        return current == null || retire || closing ? 0 : current.descriptor.backend();
    }

    public int failure() { return failure; }
    public int failureHresult() { return failureHresult; }
    public Descriptor descriptor() { Stream current = stream; return current == null ? null : current.descriptor; }
    public Ready ready(int slot) { return retire || closing ? null : ready.get(slot); }

    public int openProducer(Descriptor request) {
        worker.checkThread();
        opening = true;
        try { return selectProducer(request); }
        finally { opening = false; }
    }

    private int selectProducer(Descriptor request) {
        int status = canOpen(request);
        if (status != OK) return status;
        var probe = NativeGpuBridge.probe();
        if (probe.status() != OK) return fail(probe.status());
        long adapter = request.luid() == 0 ? probe.data().luid() : request.luid();
        if (adapter != probe.data().luid()) return fail(WRONG_ADAPTER);
        if (request.backend() != 0) return openProducer(request.backend(request.backend(), adapter), probe.data().backends());
        int first = openProducer(request.backend(EXT, adapter), probe.data().backends());
        if (first == OK || first == BUSY) return first;
        return openProducer(request.backend(WGL, adapter), probe.data().backends());
    }

    private int openProducer(Descriptor desc, int capabilities) {
        if ((capabilities & desc.backend()) == 0) return fail(UNSUPPORTED);
        long handle = NativeGpuBridge.openProducer(desc);
        return handle > BUSY ? install(new Stream(handle, desc, true, null)) : fail((int) handle);
    }

    public Result<Offer> exportTo(Identity peer) {
        worker.checkThread();
        Stream current = stream;
        if (current == null || retire) return new Result<>(STALE, null);
        var offered = NativeGpuBridge.exportTo(current.handle, peer);
        if (offered.status() < 0) fail(offered.status());
        return offered;
    }

    /** Source identity and descriptor come from the same authenticated session as the offer. */
    public int openConsumer(Descriptor desc, Offer offer, Identity source) {
        worker.checkThread();
        opening = true;
        try { return importConsumer(desc, offer, source); }
        finally { opening = false; }
    }

    private int importConsumer(Descriptor desc, Offer offer, Identity source) {
        int status = canOpen(desc);
        if (status != OK) return status;
        if (!offer.matches(desc, NativeGpuBridge.identity())) return BAD_ARGUMENT;
        ProcessHandle peer = ProcessHandle.of(source.pid()).orElse(null);
        Instant started = Instant.ofEpochMilli(source.created() / 10_000 - FILETIME_UNIX_MILLIS);
        if (peer == null || peer.info().startInstant().filter(started::equals).isEmpty()) return fail(PEER_GONE);
        long handle = NativeGpuBridge.openConsumer(desc, offer);
        return handle > BUSY ? install(new Stream(handle, desc, false, peer)) : fail((int) handle);
    }

    private int canOpen(Descriptor desc) {
        if (closing || !GpuBridgeLoader.available()) return UNSUPPORTED;
        if (stream != null) return BUSY;
        return desc.generation() > generation ? OK : STALE;
    }

    private synchronized int install(Stream opened) {
        generation = opened.descriptor.generation();
        for (int i = 0; i < SLOTS; i++) {
            slots[i] = new Slot();
            ready.set(i, null);
        }
        failure = OK;
        failureHresult = 0;
        transferred = false;
        retire = closing;
        stream = opened;
        return OK;
    }

    public Result<View> tryBeginWrite(int index, long cycle) { return begin(index, cycle, true); }

    public Result<View> tryBeginRead(Ready frame) {
        worker.checkThread();
        Stream current = stream;
        if (current == null || current.descriptor.generation() != frame.generation()) return new Result<>(STALE, null);
        return begin(frame.slot(), frame.cycle(), false);
    }

    private Result<View> begin(int index, long cycle, boolean writer) {
        worker.checkThread();
        Stream current = stream;
        if (current == null || retire || closing || current.writer != writer) return new Result<>(STALE, null);
        Slot slot = slots[index];
        if (cycle <= slot.cycle) return new Result<>(STALE, null);
        if (slot.state != State.FREE) return new Result<>(writer ? BUSY : PENDING, null);
        var result = NativeGpuBridge.begin(current.handle, index, cycle, writer);
        if (result.status() == OK) {
            transferred = true;
            slot.state = writer ? State.WRITING : State.READING;
            slot.cycle = cycle;
        } else if (result.status() == DRIVER_ERROR || result.status() == DEVICE_LOST || result.status() == PEER_GONE) {
            fail(result.status());
        }
        return !writer && result.status() == BUSY ? new Result<>(PENDING, null) : result;
    }

    public int endWrite(View view, boolean publish) { return end(view, true, publish); }
    public int endRead(View view) { return end(view, false, false); }

    private int end(View view, boolean writer, boolean publish) {
        worker.checkThread();
        Stream current = stream;
        if (current == null || retire || current.writer != writer || current.descriptor.generation() != view.generation()) return STALE;
        Slot slot = slots[view.slot()];
        if (slot.cycle != view.cycle() || slot.state != (writer ? State.WRITING : State.READING)) return STALE;
        int status = NativeGpuBridge.end(current.handle, view.slot(), view.cycle(), writer, publish);
        if (status == OK) {
            slot.publish = publish;
            slot.state = writer ? State.GPU_PENDING : State.RELEASE_PENDING;
            slot.pendingSince = System.nanoTime();
        } else if (status == DEVICE_LOST || status == DRIVER_ERROR) fail(status);
        return status;
    }

    public int drop(Ready frame) {
        worker.checkThread();
        Stream current = stream;
        if (current == null || retire || current.writer || current.descriptor.generation() != frame.generation()) return STALE;
        Slot slot = slots[frame.slot()];
        if (frame.cycle() <= slot.cycle) return STALE;
        if (slot.state != State.FREE) return BUSY;
        int status = NativeGpuBridge.drop(current.handle, frame.slot(), frame.cycle());
        if (status == OK) {
            transferred = true;
            slot.cycle = frame.cycle();
            slot.state = State.RELEASE_PENDING;
            slot.pendingSince = System.nanoTime();
        } else if (status == DEVICE_LOST || status == DRIVER_ERROR || status == PEER_GONE) fail(status);
        return status;
    }

    public Result<Stats> stats() {
        Stream current = stream;
        return current == null ? new Result<>(STALE, null) : NativeGpuBridge.stats(current.handle);
    }

    public Result<Completion> completion() {
        Stream current = stream;
        return current == null ? new Result<>(STALE, null) : NativeGpuBridge.poll(current.handle, false);
    }

    public void retire() { retire = true; }

    public CompletableFuture<Void> closeAsync() {
        closing = true;
        retire = true;
        return closed;
    }

    // Used by the offscreen fault fixture and by the real poll/GL error paths.
    synchronized int fail(int status) {
        if (status < 0) {
            if (failure == OK) failure = status;
            retire = true;
        }
        return status;
    }

    private synchronized void fail(Stream current, int status) {
        if (stream == current) fail(status);
    }

    private void observe() {
        Stream current = stream;
        if (current == null) {
            if (closing && !opening && stream == null) {
                observer.shutdown();
                closed.complete(null);
            }
            return;
        }
        if (!retire && current.peer != null && !current.peer.isAlive()) fail(current, PEER_GONE);
        if (!retire) {
            int status = NativeGpuBridge.observeDevice(current.handle);
            if (status < 0) fail(current, status);
        }
        long now = System.nanoTime(), queued = collectQueued.get();
        if (queued != 0) {
            // An unused lane can queue behind the driver's initialization of another lane.
            if (!retire && now - queued > (transferred ? STALL_NANOS : STARTUP_NANOS)) fail(current, DRIVER_ERROR);
            return;
        }
        if (collectQueued.compareAndSet(0, now)) worker.submit(() -> {
            try { if (stream == current) collect(current); }
            finally { collectQueued.set(0); }
            return null;
        });
    }

    private void collect(Stream current) {
        if (retire || closing) {
            NativeGpuBridge.retire(current.handle);
            int status = NativeGpuBridge.closeGl(current.handle);
            if (status == OK || status == STALE) stream = null;
            return;
        }
        Result<Completion> result = NativeGpuBridge.poll(current.handle, true);
        if (result.status() < 0) {
            var diagnostic = NativeGpuBridge.stats(current.handle);
            if (diagnostic.status() == OK) failureHresult = diagnostic.data().hresult();
            fail(result.status());
            return;
        }
        Completion completion = result.data();
        if (completion == null || completion.generation() != current.descriptor.generation()) return;
        for (int i = 0; i < SLOTS; i++) {
            Slot slot = slots[i];
            long cycle = slot.cycle;
            if (slot.state == State.GPU_PENDING && slot.publish && completion.ready()[i] == cycle) {
                slot.state = State.READY;
                ready.set(i, new Ready(completion.generation(), i, cycle, completion.qpc()));
            }
            if (slot.state == State.GPU_PENDING && !slot.publish && result.status() == OK
                || (slot.state == State.READY || slot.state == State.RELEASE_PENDING) && completion.released()[i] >= cycle) {
                ready.set(i, null);
                slot.state = State.FREE;
            }
            if ((slot.state == State.GPU_PENDING || slot.state == State.RELEASE_PENDING)
                && System.nanoTime() - slot.pendingSince > STALL_NANOS) fail(DRIVER_ERROR);
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
