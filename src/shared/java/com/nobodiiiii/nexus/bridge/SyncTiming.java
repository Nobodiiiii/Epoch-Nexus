package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.Features;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;

/** Process-local durations only. A round trip already contains the peer's work.
 * Each stage has its own denominator (in particular timeouts have no reply). */
public enum SyncTiming {
    PICK_ITEM, MOTION, POSITION, ENTITY_RAY, WORLD_RAY, BLOCK, PORT, ACTOR, CHILD, WINDOW, QUERY_QUEUE;

    public enum Stage {
        prepare, requestEncode, requestFrame, requestQueue, requestWrite,
        requestDecode, ownerQueue, expiredQueue, dispatch, authorize, targetRead, nativeCall, nativeSelf, capture,
        replyEncode, replyFrame, replyQueue, replyWrite, replyDecode, callerWake, materialize,
        roundTrip, timeout, cancelled, admission, admissionDenied, release, budgetPending
    }

    private final Bucket[] stages;

    SyncTiming() {
        stages=Features.DETAILS ? new Bucket[Stage.values().length] : null;
        if (stages!=null) for (int i=0;i<stages.length;i++) stages[i]=new Bucket();
    }

    public static long now() { return Features.DETAILS ? System.nanoTime() : 0; }

    public void finish(Stage stage,long start) {
        if (Features.DETAILS) record(stage,System.nanoTime()-start);
    }

    /** The clock argument is evaluated before the codec, with no lambda allocation. */
    public <T> T measured(Stage stage,long start,T value) {
        finish(stage,start);
        return value;
    }

    public void record(Stage stage,long nanos) {
        if (!Features.DETAILS || nanos<0) return;
        stages[stage.ordinal()].add(nanos);
    }

    /** Microsecond histogram. No shared monitor with the status writer or
     * between the socket reader, writer, client and simulation threads. */
    private static final class Bucket {
        private static final int[] US={1,2,5,10,20,50,100,200,500,1000,2000,5000,10000,20000,50000,100000};
        private final AtomicLongArray counters=new AtomicLongArray(3+US.length);
        void add(long ns) {
            int bin=0;
            while (bin<US.length && ns>1000L*US[bin]) bin++;
            counters.incrementAndGet(2+bin);
            counters.addAndGet(0,ns);
            long max=counters.get(1);
            while (ns>max && !counters.compareAndSet(1,max,ns)) max=counters.get(1);
        }
        Map<String,Object> snapshot() {
            long n=0;
            var bins=new long[US.length+1];
            for (int i=0;i<bins.length;i++) {
                bins[i]=counters.get(2+i);
                n+=bins[i];
            }
            long total=counters.get(0), sum=0;
            int p=0;
            while (p<US.length && (sum+=bins[p])*100<n*95) p++;
            return Map.of("count",n,"totalMs",total/1e6,"meanUs",total/1e3/Math.max(1,n),
                "maxUs",counters.get(1)/1e3,"p95UpperUs",p==US.length ? ">100000" : US[p]);
        }
    }

    public static Map<String,Object> snapshot() {
        var result=new LinkedHashMap<String,Object>();
        if (Features.DETAILS) for (var kind:values()) {
            var row=new LinkedHashMap<String,Object>();
            for (var stage:Stage.values()) {
                var bucket=kind.stages[stage.ordinal()];
                if (bucket.counters.get(0)!=0 || bucket.counters.get(2)!=0) row.put(stage.name(),bucket.snapshot());
            }
            if (!row.isEmpty()) result.put(kind.name(),row);
        }
        return result;
    }
}
