package com.nobodiiiii.nexus.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** Real thread wakeup, no Minecraft or renderer needed. */
public final class InteractionWakeTest {
    public static void main(String[] args) throws Exception {
        var tasks = new ZoneHandoffControl.SafePoint<Object>();
        var key = new Object();
        var calls = new AtomicInteger();
        var owner = new CompletableFuture<Thread>();
        var handled = new CompletableFuture<Boolean>();
        var run = new FutureTask<Long>(() -> {
            Thread thread = Thread.currentThread();
            owner.complete(thread);
            long start = System.nanoTime();
            tasks.waitBetweenTicks(key, thread, () -> true, 400);
            return System.nanoTime() - start;
        });
        var server = new Thread(run);
        server.setDaemon(true);
        server.start();
        Thread thread = owner.get(2,TimeUnit.SECONDS);
        check(tasks.enqueue(key,thread,() -> {
            calls.incrementAndGet();
            tasks.drain(key,thread,() -> true);
            handled.complete(Thread.currentThread() == thread);
        }));
        check(handled.get(2,TimeUnit.SECONDS) && !run.isDone());
        LockSupport.unpark(thread);
        check(run.get(2,TimeUnit.SECONDS) >= 400_000_000L && calls.get()==1);
        check(tasks.enqueue(key,Thread.currentThread(),calls::incrementAndGet));
        tasks.discard(key);
        tasks.drain(key,Thread.currentThread(),() -> true);
        check(calls.get()==1);
        Thread.currentThread().interrupt();
        try {
            tasks.waitBetweenTicks(key,Thread.currentThread(),() -> true,100);
            throw new AssertionError("Lost interruption");
        } catch (InterruptedException expected) { check(!Thread.interrupted()); }
        System.out.println("PASS interaction wake on owner, unchanged tick deadline, stop and interrupt");
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
