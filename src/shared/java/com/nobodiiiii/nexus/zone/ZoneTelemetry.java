package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.protocol.TransportHello.Backend;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class ZoneTelemetry {
    public enum Event {
        INTENT, FENCED, PREPARED, COMMITTED, INPUT_ACK, FRAME_SUBMITTED, PRESENT_RETURNED, PRESENTED, DROPPED_FRAME, RECOVERED,
        INPUT_CAPTURED, CROSS_DETECTED, SOURCE_SEALED, TARGET_PREPARED, COMMIT_BEGIN, TARGET_APPLIED,
        INPUT_APPLIED, CAMERA_PUBLISHED, CAMERA_RECEIVED, FRAME_GPU_READY, FRAME_PUBLISHED, DISPLAYED,
        INTERACTION_QUEUED, INTERACTION_STARTED, CELL_RESERVED, INTERACTION_APPLIED, INVENTORY_RETURNED
    }

    public enum ClockKind { JVM_NANO_TIME, COORDINATOR_RECEIPT, WINDOWS_QPC }

    private static final UUID JVM_CLOCK_DOMAIN = UUID.randomUUID();
    private static final long NANO_FREQUENCY = 1_000_000_000L;

    /** A coordinator receipt uses the receiving JVM's clock domain. QPC requires a shared boot-clock domain. */
    public record Clock(ClockKind clockKind, UUID clockDomain, long qpc, long qpcFrequency) {
        public Clock {
            Objects.requireNonNull(clockKind);
            Objects.requireNonNull(clockDomain);
            if (clockKind == ClockKind.WINDOWS_QPC ? qpc < 0 || qpcFrequency <= 0 : qpcFrequency != NANO_FREQUENCY)
                throw new IllegalArgumentException("Invalid timeline clock");
        }

        public static Clock local() {
            return new Clock(ClockKind.JVM_NANO_TIME, JVM_CLOCK_DOMAIN, System.nanoTime(), NANO_FREQUENCY);
        }

        public static Clock coordinatorReceipt() {
            return new Clock(ClockKind.COORDINATOR_RECEIPT, JVM_CLOCK_DOMAIN, System.nanoTime(), NANO_FREQUENCY);
        }
    }

    /** Unknown sequences and epochs use -1. Optional identifiers, backend and reasons may be null. */
    public record Sample(String sessionId, UUID crossingId, String instanceId, String ownerBefore, String ownerAfter,
                         long playerEpoch, long inputSeq, long resourceEpoch, long cameraSampleId, long frameSeq,
                         String lane, Backend backend, Event event, Clock clock, String warmReason, String failureCode) {
        public Sample {
            Objects.requireNonNull(sessionId);
            Objects.requireNonNull(instanceId);
            Objects.requireNonNull(event);
            Objects.requireNonNull(clock);
        }

        public ClockKind clockKind() { return clock.clockKind; }
        public long qpc() { return clock.qpc; }
        public long qpcFrequency() { return clock.qpcFrequency; }
    }

    public static Timeline timeline(String session, String instance) {
        return Features.DETAILS && instance != null ? new Timeline(session, instance) : null;
    }

    /** Bounded history for one instance in one session, in recording order. */
    public static final class Timeline {
        private static final int CAPACITY = 256;
        private final String sessionId, instanceId;
        private final ArrayDeque<Sample> samples = new ArrayDeque<>(CAPACITY);

        public Timeline(String sessionId, String instanceId) {
            this.sessionId = Objects.requireNonNull(sessionId);
            this.instanceId = Objects.requireNonNull(instanceId);
        }

        public synchronized void record(Sample sample) {
            if (!sessionId.equals(sample.sessionId) || !instanceId.equals(sample.instanceId))
                throw new IllegalArgumentException("Timeline sample belongs to a different session or instance");
            if (samples.size() == CAPACITY) samples.removeFirst();
            samples.addLast(sample);
        }

        public void recordFrame(Event event, Clock clock, long playerEpoch, long resourceEpoch,
                                long cameraSampleId, long frameSeq, String lane, Backend backend, String failureCode) {
            record(new Sample(sessionId, null, instanceId, null, null, playerEpoch, -1, resourceEpoch, cameraSampleId,
                frameSeq, lane, backend, event, clock, null, failureCode));
        }

        public void interaction(Event event, UUID id, long epoch, String lane) {
            record(new Sample(sessionId, id, instanceId, null, null, epoch, -1, -1, -1, -1,
                lane, null, event, Clock.local(), null, null));
        }

        public synchronized List<Sample> snapshot() { return List.copyOf(samples); }
    }

    /** A small, session-local window. No inventory or player content goes to diagnostics. */
    public static final class Durations {
        private final long[] times = new long[128];
        private int used, cursor;

        public synchronized String add(long nanos) {
            times[cursor] = Math.max(0,nanos) / 1000;
            cursor = (cursor + 1) % times.length;
            if (used < times.length) used++;
            long[] recent = java.util.Arrays.copyOf(times, used);
            java.util.Arrays.sort(recent);
            return "us n=" + used + " p50=" + recent[(used-1)/2] + " p95=" + recent[(used*95-1)/100]
                + " p99=" + recent[(used*99-1)/100];
        }
    }

    public static double elapsedMillis(Sample first, Sample last) {
        if (!first.sessionId.equals(last.sessionId)) throw new IllegalArgumentException("Different timeline sessions");
        return elapsedMillis(first.clock, last.clock);
    }

    public static double elapsedMillis(Clock first, Clock last) {
        boolean qpc = first.clockKind == ClockKind.WINDOWS_QPC;
        if (!first.clockDomain.equals(last.clockDomain) || first.qpcFrequency != last.qpcFrequency
            || qpc != (last.clockKind == ClockKind.WINDOWS_QPC))
            throw new IllegalArgumentException("Incomparable timeline clocks");
        if (qpc) return elapsedMillis(first.qpc, last.qpc, first.qpcFrequency);
        long nanos = last.qpc - first.qpc;
        if (nanos < 0) throw new IllegalArgumentException("Reversed JVM interval");
        return nanos / 1_000_000.0;
    }

    /** Converts a QPC interval whose endpoints are already known to share a clock. */
    public static double elapsedMillis(long first, long last, long frequency) {
        if (first < 0 || last < first || frequency <= 0) throw new IllegalArgumentException("Invalid QPC interval");
        return (last - first) * 1000.0 / frequency;
    }

    private ZoneTelemetry() {}
}
