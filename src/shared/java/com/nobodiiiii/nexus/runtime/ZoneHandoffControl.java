package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.protocol.InputEdge;
import com.nobodiiiii.nexus.protocol.InputState;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** A session-authenticated control stream with an independent, bounded writer. */
public final class ZoneHandoffControl {
    public static final UUID PROCESS = UUID.randomUUID();
    private static final int MESSAGE_BYTES = ZonePreparedHandoff.SNAPSHOT_BYTES + 128 * 1024;
    public static final int QUEUE_SIZE = 16;
    public enum Type { WARM, MOTION, COMMAND, REPLY, CROSS_ACTION, UI_STATE, UI_INPUT, CROSS_RETURNED }
    public enum Action { WARM, SEAL, PREPARE, DEMOTE, PROMOTE, READY }

    public record Message(Type type, UUID crossing, UUID request, JsonObject body) {
        public Message {
            Objects.requireNonNull(type);
            Objects.requireNonNull(crossing);
            Objects.requireNonNull(request);
            Objects.requireNonNull(body);
        }
    }

    /** Handoff tasks are never entered by the native event loop's general-purpose task pump. */
    public static final class SafePoint<S> {
        /** Native packets own buffers which must also be released when their server shuts down. */
        public interface Cancellable extends Runnable { void discard(); }
        private record Pending<S>(S owner, Runnable action) {
            void discard() { if (action instanceof Cancellable task) task.discard(); }
            boolean discardFor(S match) {
                if (owner != match) return false;
                discard();
                return true;
            }
        }
        private final ArrayBlockingQueue<Pending<S>> handoffs = new ArrayBlockingQueue<>(QUEUE_SIZE);
        private final ArrayBlockingQueue<Pending<S>> pending = new ArrayBlockingQueue<>(QUEUE_SIZE);
        private final ThreadLocal<Boolean> draining = new ThreadLocal<>();

        public boolean enqueue(S owner, Thread thread, Runnable action) {
            return enqueue(pending, owner, thread, action);
        }

        public boolean enqueueHandoff(S owner, Thread thread, Runnable action) {
            return enqueue(handoffs, owner, thread, action);
        }

        public boolean hasPending(S owner) {
            for (var task : pending) if (task.owner == owner) return true;
            return false;
        }

        private boolean enqueue(ArrayBlockingQueue<Pending<S>> queue, S owner, Thread thread, Runnable action) {
            if (!queue.offer(new Pending<>(owner, action))) return false;
            LockSupport.unpark(thread);
            return true;
        }

        public BooleanSupplier condition(BooleanSupplier original, S owner, Thread thread, BooleanSupplier running) {
            return () -> {
                if (original.getAsBoolean()) return true;
                if (handoffs.isEmpty() && pending.isEmpty()) return false;
                drain(owner, thread, running);
                return original.getAsBoolean();
            };
        }

        public void drain(S owner, Thread thread, BooleanSupplier running) {
            if (Thread.currentThread() != thread || draining.get() != null) return;
            draining.set(true);
            try {
                long budgetStart = System.nanoTime();
                for (int i = 0; i < 4; i++) {
                    var task = handoffs.poll();
                    if (task == null) task = pending.poll();
                    if (task == null) return;
                    if (task.owner == owner && running.getAsBoolean()) task.action.run();
                    else task.discard();
                    if (System.nanoTime() - budgetStart >= 2_000_000) return;
                }
            } finally {
                draining.remove();
            }
        }

        /** LaunchWrapper servers sleep between ticks. Waking for an input must
         * not advance the simulation clock, even on a spurious unpark. */
        public void waitBetweenTicks(S owner, Thread thread, BooleanSupplier running, long millis)
                throws InterruptedException {
            waitBetweenTicks(owner,thread,running,millis,null);
        }

        public void waitBetweenTicks(S owner,Thread thread,BooleanSupplier running,long millis,Runnable capabilities)
                throws InterruptedException {
            if (thread != Thread.currentThread() || millis <= 0 || draining.get() != null) {
                Thread.sleep(millis);
                return;
            }
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
            while (true) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (capabilities!=null) capabilities.run();
                long left = deadline - System.nanoTime();
                if (left <= 0) return;
                if (pending.isEmpty() && handoffs.isEmpty()) LockSupport.parkNanos(this, left);
                else drain(owner, thread, running);
            }
        }

        public void discard(S owner) {
            handoffs.removeIf(task -> task.discardFor(owner));
            pending.removeIf(task -> task.discardFor(owner));
        }
    }

    public static final class Link implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream input;
        private final DataOutputStream output;
        private final ArrayBlockingQueue<Message> handoffs = new ArrayBlockingQueue<>(QUEUE_SIZE);
        // Leave room for a screen fault/close and a loan return behind its
        // ordered inputs. Never let a closure jump ahead of admitted clicks.
        private final ArrayBlockingQueue<Message> pending = new ArrayBlockingQueue<>(QUEUE_SIZE + 2);
        private final Semaphore writable = new Semaphore(0);
        private final Thread writer;
        private final BooleanSupplier hubLease;
        private volatile boolean closed;

        Link(Socket socket, DataInputStream input, DataOutputStream output, BooleanSupplier hubLease) {
            this.socket = socket;
            this.hubLease = hubLease;
            this.input = input;
            this.output = output;
            writer = daemon(this::write, "Epoch Nexus handoff control writer");
        }

        public boolean open() { return !closed && (hubLease==null || hubLease.getAsBoolean()); }

        public boolean send(Message message) {
            if (!open()) return false;
            var queue = switch (message.type()) {
                case WARM, MOTION, COMMAND, REPLY -> handoffs;
                default -> pending;
            };
            if (message.type() == Type.UI_INPUT && queue.remainingCapacity() <= 2) return false;
            if (!queue.offer(message)) return false;
            writable.release();
            return true;
        }

        public void start(Consumer<Message> receiver) {
            daemon(() -> read(receiver), "Epoch Nexus handoff control reader").start();
        }

        void read(Consumer<Message> receiver) {
            writer.start();
            try {
                while (open()) {
                    int length = input.readInt();
                    if (length < 2 || length > MESSAGE_BYTES) throw new IOException("Handoff message exceeds byte budget");
                    byte[] bytes = new byte[length];
                    input.readFully(bytes);
                    JsonObject packet = parse(bytes).getAsJsonObject();
                    receiver.accept(new Message(Type.valueOf(string(packet, "type")), UUID.fromString(string(packet, "crossing")),
                        UUID.fromString(string(packet, "request")), packet.getAsJsonObject("body")));
                }
            } catch (IOException | RuntimeException closed) {
                // A missing receipt is resolved by the durable player authority.
            } finally {
                close();
            }
        }

        private void write() {
            try {
                while (open()) {
                    writable.acquire();
                    // Drain only already-queued inputs. Never wait to form a batch
                    // or delay a priority handoff behind later interaction messages.
                    for (int more=writable.drainPermits(); more>=0; more--) {
                        Message message = handoffs.poll();
                        boolean priority=message!=null;
                        if (!priority) message = pending.poll();
                        if (message==null) throw new IOException("Missing queued handoff message");
                        byte[] bytes = encode(object("type", message.type.name(), "crossing", message.crossing.toString(),
                            "request", message.request.toString(), "body", message.body));
                        if (bytes.length > MESSAGE_BYTES) throw new IOException("Handoff message exceeds byte budget");
                        output.writeInt(bytes.length);
                        output.write(bytes);
                        if (priority || more==0) output.flush();
                    }
                }
            } catch (IOException | InterruptedException | RuntimeException closed) {
                close();
            }
        }

        @Override public void close() {
            closed=true;
            try { socket.close(); } catch (IOException ignored) {}
            writer.interrupt();
        }
    }

    /** Watermarks are advanced only for the current authority, after the caller applies the operation. */
    public static final class InputCursor {
        private long epoch = -1, cut = -1, state = -1, edge = -1;

        public void clear() { epoch = cut = state = edge = -1; }

        public void arm(long playerEpoch, long finalInputSeq) {
            if (playerEpoch < epoch || playerEpoch == epoch && finalInputSeq <= cut) return;
            if (playerEpoch != epoch) state = edge = finalInputSeq;
            epoch = playerEpoch;
            cut = finalInputSeq;
        }

        public boolean accepts(InputState input) {
            return input.playerEpoch == epoch && input.inputSeq > Math.max(cut, state);
        }

        public boolean accepts(InputEdge input, long through) {
            return input.playerEpoch == epoch && input.inputSeq > Math.max(cut, edge) && input.inputSeq <= through;
        }

        public void applied(InputState input) {
            if (!accepts(input)) throw new IllegalArgumentException("Stale held-state input");
            state = input.inputSeq;
        }

        public void applied(InputEdge input, long through) {
            if (!accepts(input, through)) throw new IllegalArgumentException("Stale or out-of-order input edge");
            edge = input.inputSeq;
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread worker = new Thread(task, name);
        worker.setDaemon(true);
        return worker;
    }

    private ZoneHandoffControl() {}
}
