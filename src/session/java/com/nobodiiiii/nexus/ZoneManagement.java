package com.nobodiiiii.nexus;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * One owner of the command mailboxes and mutable session state. The coordinator
 * hands off at a pump boundary, so a long native wait never holds its event loop.
 * The only permitted successor of a running change is its explicit cancellation.
 */
final class ZoneManagement implements AutoCloseable {
    private final Executor coordinator;
    private final ExecutorService operations = new ThreadPoolExecutor(0, 1, 20, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2), task -> {
            Thread thread = new Thread(task, "Epoch Nexus zone operation");
            thread.setDaemon(true);
            return thread;
        });
    private volatile CompletableFuture<?> current;
    private volatile Probe<?> waiting;
    private CompletableFuture<?> cancelling;
    private boolean closed;

    ZoneManagement(Executor coordinator) { this.coordinator = coordinator; }

    /** One outstanding observation, at the operation's original cadence. Only
     * nonblocking reads belong here. The owner resumes the same call stack
     * after a result, without reissuing any of its native commands. */
    private static final class Probe<T> {
        final long period;
        final Callable<T> observe;
        final CompletableFuture<T> result = new CompletableFuture<>();
        volatile long due;
        Probe(int millis, Callable<T> observe) {
            period = TimeUnit.MILLISECONDS.toNanos(millis);
            due = System.nanoTime() + period;
            this.observe = observe;
        }
        void advance() {
            if (result.isDone() || System.nanoTime() - due < 0) return;
            try {
                T value = observe.call();
                if (value != null) result.complete(value);
                else due = System.nanoTime() + period;
            } catch (Throwable failed) { result.completeExceptionally(failed); }
        }
    }

    boolean advance() {
        if (current == null) return false;
        var probe = waiting;
        if (probe != null) probe.advance();
        return true;
    }

    <T> T observeAfter(int millis, Callable<T> observe) throws Exception {
        if (current == null || waiting != null) throw new IllegalStateException("没有独占管理操作或存在嵌套等待");
        var probe = new Probe<>(millis,observe);
        waiting = probe;
        try { return probe.result.get(); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw failed;
        } finally { waiting = null; }
    }

    synchronized <T> CompletableFuture<T> submit(Supplier<T> action, Runnable signalCancel) {
        if (closed) return CompletableFuture.failedFuture(new IOException("时区会话已关闭"));
        if (current != null && (signalCancel == null || cancelling != null))
            return CompletableFuture.failedFuture(new IOException("另一个时区操作正在进行，请等待其完成或取消创建"));
        var result = new CompletableFuture<T>();
        if (signalCancel != null) {
            cancelling = result;
            signalCancel.run();
            var probe = waiting;
            if (probe != null) probe.due = System.nanoTime();
        }
        if (current == null) current = result;
        // Enqueue from this serial executor, never directly from a relay/server thread.
        coordinator.execute(() -> {
            synchronized (this) {
                if (!closed) operations.execute(() -> run(action, result));
            }
        });
        return result;
    }

    private <T> void run(Supplier<T> action, CompletableFuture<T> result) {
        T value = null;
        Throwable failure = null;
        try { value = action.get(); }
        catch (Throwable failed) { failure = failed; }
        synchronized (this) {
            if (cancelling == result) cancelling = null;
            current = cancelling;
        }
        if (failure == null) result.complete(value);
        else result.completeExceptionally(failure);
    }

    @Override public void close() {
        CompletableFuture<?> running, cancel;
        synchronized (this) {
            closed = true;
            running = current;
            cancel = cancelling;
            operations.shutdownNow();
        }
        var stopped = new IOException("时区会话已关闭");
        if (running != null) running.completeExceptionally(stopped);
        if (cancel != null) cancel.completeExceptionally(stopped);
    }
}
