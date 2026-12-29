package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.bridge.SyncTiming.Stage;
import com.nobodiiiii.nexus.box.BoxWire;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.BooleanSupplier;

/** Read-only spatial queries on one authenticated world link. The socket thread only
 * queues requests and completes replies. No entity or world is touched on that thread. */
public final class SpaceMotion {
    private static final int QUERY=32, REPLY=33, RAY=34, HIT=35, POSITION=36, POINT=37;
    private static final int PREVIEW_READY=39; // 38 belongs to SpaceCellViews.
    private static final int PICK_ITEM=40, PICKED_ITEM=41;
    private static final long WAIT_MS=50;
    public static final int HORIZONTAL=1, VERTICAL=2, BELOW=4, STOP_SPRINT=8;
    public record Vector(double x,double y,double z) {
        public static final Vector ZERO=new Vector(0,0,0);
        public Vector {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
                throw new IllegalArgumentException("Invalid movement");
        }
        public void write(DataOutput out) throws IOException {
            out.writeDouble(x); out.writeDouble(y); out.writeDouble(z);
        }
        public static Vector read(DataInput in) throws IOException {
            return new Vector(in.readDouble(),in.readDouble(),in.readDouble());
        }
    }
    public interface Request { long layout(); }
    public interface Answer {}
    /** Support identifies the tracked space. Only BELOW reports a floor contact on this move. */
    public record Query(long layout, ActorBody body, Vector motion, UUID support, Vector inherited, boolean flying) implements Request {}
    public record Result(Vector motion, Vector velocity, int flags, UUID support, Vector inherited) implements Answer {
        public boolean has(int mask) { return (flags&mask)!=0; }
    }
    public enum RayBlock { OUTLINE, COLLIDER, VISUAL, FALLDAMAGE_RESETTING, OUTLINE_COLLIDABLE }
    public enum RayFluid { NONE, ANY, SOURCE_ONLY, WATER }
    /** A world clip may itself carry a collision argument. Only a clip with no
     * argument uses the viewer solely to authorize the read. */
    public record Ray(long layout, ActorBody body, ActorBody.Key viewer, Vector from, Vector to,
                      RayBlock shape, RayFluid fluid, boolean outline, boolean independent) implements Request {
        private static final RayBlock[] SHAPES=RayBlock.values();
        private static final RayFluid[] FLUIDS=RayFluid.values();
        public Ray {
            if ((body==null)==(viewer==null) || viewer!=null && !independent)
                throw new IllegalArgumentException("Missing or ambiguous ray context");
        }
        public boolean fluids() { return fluid!=RayFluid.NONE; }
        private static Ray read(long layout,DataInput in) throws IOException {
            boolean empty=in.readBoolean();
            var body=empty ? null : ActorBody.read(in);
            var viewer=empty ? ActorBody.Key.read(in) : null;
            var from=Vector.read(in);
            var to=Vector.read(in);
            int shape=in.readUnsignedByte(),fluid=in.readUnsignedByte();
            if (shape>=SHAPES.length || fluid>=FLUIDS.length) throw new IOException("Unknown clip mode");
            return new Ray(layout,body,viewer,from,to,SHAPES[shape],FLUIDS[fluid],in.readBoolean(),in.readBoolean());
        }
    }
    /** The hit and the item user's local ray must use the very same logical pose. */
    public record Hit(UUID space, long cell, Vector local, Vector physical, int face, boolean inside,
                      boolean block, Vector localEye, Vector localLook, List<Vector> outline) implements Answer {
        public static final int MAX_VERTICES=(ZoneBoxLink.MAX_PACKET-256)/48*2;
        public Hit {
            outline=List.copyOf(outline);
            if (outline.size()>MAX_VERTICES || (outline.size()&1)!=0 || !block && !outline.isEmpty())
                throw new IllegalArgumentException("Invalid outline");
            if (face<0 || face>=6 || (space!=null)!= (localEye!=null && localLook!=null)
                    || space!=null && !block) throw new IllegalArgumentException("Invalid space hit");
        }
        static Hit read(DataInput in) throws IOException {
            var space=readId(in);
            long cell=in.readLong();
            var local=Vector.read(in);
            var physical=Vector.read(in);
            int face=in.readUnsignedByte();
            boolean inside=in.readBoolean(),block=in.readBoolean();
            var eye=space==null ? null : Vector.read(in);
            var look=space==null ? null : Vector.read(in);
            int count=block ? in.readUnsignedShort() : 0;
            if (count>MAX_VERTICES || (count&1)!=0) throw new IOException("Invalid outline length");
            List<Vector> outline=count==0 ? List.of() : new ArrayList<>(count);
            for (int i=0;i<count;i++) outline.add(Vector.read(in));
            return new Hit(space,cell,local,physical,face,inside,block,eye,look,outline);
        }
    }
    /** Point queries use an owned cell. A free body's centre can be in an unassigned
     * cell of the same grid, and its velocity must use exactly the same pose. */
    public record Position(long layout, UUID space, Long cell, Vector local, Vector velocity) implements Request {
        public Position {
            if ((cell==null)==(velocity==null)) throw new IllegalArgumentException("Missing or ambiguous position context");
        }
        static Position read(long layout,DataInput in) throws IOException {
            var space=readId(in);
            var local=Vector.read(in);
            return in.readBoolean() ? new Position(layout,space,null,local,Vector.read(in))
                : new Position(layout,space,in.readLong(),local,null);
        }
    }
    public record Point(Vector physical, Vector velocity) implements Answer {}
    private record Pending(long id, Request query, long received) {}
    private final ZoneBoxLink link;
    private final AtomicLong serial=new AtomicLong();
    private static final class Response extends CompletableFuture<Answer> {
        final SyncTiming timing;
        long ready; // Published by complete(), consumed after get().
        Response(SyncTiming timing) { this.timing=timing; }
        synchronized void deliver(Answer answer,long decode) {
            if (isDone()) return;
            if (Features.DETAILS) {
                timing.finish(Stage.replyDecode,decode);
                ready=System.nanoTime();
            }
            complete(answer);
        }
        synchronized void disconnect() { complete(null); }
    }
    private final ConcurrentMap<Long,Response> waiting=new ConcurrentHashMap<>();
    private final ArrayBlockingQueue<Pending> priorityQueue=new ArrayBlockingQueue<>(64);
    private final AtomicReference<Pending> entitySlot=new AtomicReference<>(), worldSlot=new AtomicReference<>();
    private boolean worldFirst;
    private volatile Thread owner;
    // Only the owner thread reads this while solving an inbound request.
    private long solving;
    public long solvingId() { return solving; }

    private static SyncTiming timing(Request request) {
        if (request instanceof Query) return SyncTiming.MOTION;
        if (request instanceof TargetItem.Query) return SyncTiming.PICK_ITEM;
        if (request instanceof Ray ray) return ray.independent ? SyncTiming.WORLD_RAY : SyncTiming.ENTITY_RAY;
        return SyncTiming.POSITION;
    }
    public static String kind(Request request) { return timing(request).name(); }

    private static void record(Count counter, long id, Request request) {
        if (!Features.DETAILS) return;
        String kind=kind(request);
        counter.event(kind,kind+" id="+id+" layout="+request.layout()+" budgetMs="+waitMillis(request));
    }
    private record PreviewGate(long layout,boolean ready) {}
    private PreviewGate announced=new PreviewGate(-1,false);
    private volatile PreviewGate peer=new PreviewGate(-1,false);

    // A scheduling hint for the asynchronous picker only. The server still
    // validates every request against the live session, directory and actor.
    public void previewReady(long layout,boolean ready) {
        if (owner!=Thread.currentThread() || layout<announced.layout
                || layout==announced.layout && ready==announced.ready) return;
        // A directory can expire and recover without a layout change. Keep
        // the previous announcement until the ordered send actually succeeds.
        if (link.sendView(ByteBuffer.allocate(10).put((byte)PREVIEW_READY).putLong(layout).put((byte)(ready?1:0)).array()))
            announced=new PreviewGate(layout,ready);
    }

    // One in flight. Distinct segments can be requested between two replies.
    // Never replace another segment's result just because both use the same API.
    private record Preview(Ray ray,int owner,long submitted) {}
    private record Completed(Preview request,Hit hit,PreviewGate gate) {}
    private static final class Previews {
        private static final int LIMIT=16;
        private final ArrayDeque<Preview> pending=new ArrayDeque<>();
        private final ArrayDeque<Completed> answers=new ArrayDeque<>();

        synchronized Hit submit(Preview request,PreviewGate gate) {
            if (request.ray.layout<gate.layout) {
                Count.SPACE_RAY_SUPERSEDED.hit();
                return null;
            }
            discard(request.submitted,request.ray.layout);
            boolean waiting=!gate.ready || request.ray.layout!=gate.layout;
            Hit result=null;
            for (var answer:answers) {
                if (answer.gate!=gate) break;
                var previous=answer.request;
                long age=request.submitted-previous.submitted;
                if (age>75_000_000L) break;
                // A refused preview has no geometry. A native MISS is a non-null hit.
                if (answer.hit==null || previous.owner!=request.owner || !sameSegment(previous.ray,request.ray)) continue;
                if (age<4_000_000L && previous.ray.equals(request.ray)) return answer.hit;
                if (onSegment(request.ray,answer.hit)) result=answer.hit;
                break;
            }
            for (var it=pending.iterator();it.hasNext();) {
                var queued=it.next();
                if (queued.owner!=request.owner || !sameSegment(queued.ray,request.ray)) continue;
                if (waiting) {
                    // Only an unsent preview can be superseded. Use the actual new
                    // eye and segment, keeping the queue in submission order.
                    it.remove();
                    pending.addLast(request);
                }
                return result;
            }
            if (pending.size()==LIMIT) {
                pending.removeFirst();
                Count.SPACE_RAY_EVICTED.hit();
            }
            if (waiting) Count.SPACE_RAY_WAIT_LAYOUT.hit();
            pending.addLast(request);
            return result;
        }

        private void discard(long now,long revision) {
            while (!pending.isEmpty()) {
                var first=pending.peekFirst();
                if (first.ray.layout<revision) Count.SPACE_RAY_SUPERSEDED.hit();
                else if (now-first.submitted>TimeUnit.MILLISECONDS.toNanos(WAIT_MS)) Count.SPACE_RAY_EXPIRED.hit();
                else break;
                pending.removeFirst();
            }
        }
        synchronized Preview take(PreviewGate gate) {
            discard(System.nanoTime(),gate.layout);
            return gate.ready && !pending.isEmpty() && pending.peekFirst().ray.layout==gate.layout ? pending.removeFirst() : null;
        }
        synchronized void complete(Preview request,Hit hit,PreviewGate gate) {
            if (answers.size()==LIMIT) answers.removeLast();
            answers.addFirst(new Completed(request,hit,gate));
        }
        synchronized void clear() { pending.clear(); answers.clear(); }
    }
    private final Previews entityRays=new Previews(),worldRays=new Previews();
    private Previews previews(Ray ray) { return ray.independent ? worldRays : entityRays; }
    private final Thread picker=new Thread(this::pick,"Epoch Nexus ray preview");
    private boolean serverRay;

    SpaceMotion(ZoneBoxLink link) { this.link=link; }

    private static void writeId(DataOutput out,UUID id) throws IOException {
        out.writeBoolean(id!=null);
        if (id!=null) { out.writeLong(id.getMostSignificantBits()); out.writeLong(id.getLeastSignificantBits()); }
    }
    private static UUID readId(DataInput in) throws IOException {
        return in.readBoolean() ? new UUID(in.readLong(),in.readLong()) : null;
    }

    public Result query(Query query) { return exchange(query,Result.class); }

    // One extra server tick for an already tracked client move. Both ends keep
    // the same request alive. Never submit a second solve against a later pose.
    private static long waitMillis(Request request) {
        return request instanceof Query move && move.support!=null && move.body.key().playerEpoch()>0
            ? 2*WAIT_MS : WAIT_MS;
    }

    public Hit clip(Ray ray) {
        // An entity preview must not displace a synchronous entity pick.
        // World picks have a separate receiver slot.
        synchronized (this) { serverRay=true; }
        try { return exchange(ray,Hit.class); }
        finally { synchronized (this) { serverRay=false; } }
    }
    public Point transform(Position pos) { return exchange(pos,Point.class); }
    public TargetItem.Result pickItem(TargetItem.Query request,BooleanSupplier service) {
        return exchange(request,TargetItem.Result.class,false,service);
    }

    public Hit preview(Ray ray,int playerOwner) {
        var gate=peer;
        var result=previews(ray).submit(new Preview(ray,playerOwner,System.nanoTime()),gate);
        LockSupport.unpark(picker);
        return gate==peer ? result : null;
    }

    // A changed lifetime (including player epoch), reach or fluid mode invalidates
    // the result. Allow at most 1/8 block of eye motion and one degree of aim.
    private static boolean sameSegment(Ray a,Ray b) {
        if (a.layout!=b.layout || a.shape!=b.shape || a.fluid!=b.fluid || a.outline!=b.outline
                || !java.util.Objects.equals(a.viewer,b.viewer)) return false;
        if (a.body!=null && (!a.body.key().equals(b.body.key()) || a.body.flags()!=b.body.flags())) return false;
        double dx=a.from.x-b.from.x,dy=a.from.y-b.from.y,dz=a.from.z-b.from.z;
        if (dx*dx+dy*dy+dz*dz>1.0/64) return false;
        double ax=a.to.x-a.from.x,ay=a.to.y-a.from.y,az=a.to.z-a.from.z;
        double bx=b.to.x-b.from.x,by=b.to.y-b.from.y,bz=b.to.z-b.from.z;
        double aa=ax*ax+ay*ay+az*az,bb=bx*bx+by*by+bz*bz;
        return aa>0 && Math.abs(aa-bb)<1e-5*aa
                && ax*bx+ay*by+az*bz>=Math.cos(Math.PI/180)*Math.sqrt(aa*bb);
    }

    private static boolean onSegment(Ray b,Hit hit) {
        if (!hit.block) return true;
        double bx=b.to.x-b.from.x,by=b.to.y-b.from.y,bz=b.to.z-b.from.z;
        double bb=bx*bx+by*by+bz*bz;
        double x=hit.physical.x-b.from.x,y=hit.physical.y-b.from.y,z=hit.physical.z-b.from.z;
        double distance=x*x+y*y+z*z,along=x*bx+y*by+z*bz;
        return along>=0 && distance<=bb+1e-6 && distance-along*along/bb<=1.0/64;
    }

    private void pick() {
        var slot=entityRays;
        while (owner!=null && link.open()) {
            slot=slot==entityRays ? worldRays : entityRays;
            var gate=peer;
            var request=slot.take(gate);
            if (request==null) {
                slot=slot==entityRays ? worldRays : entityRays;
                request=slot.take(gate);
                if (request==null) {
                    LockSupport.park(this);
                    continue;
                }
            }
            if (gate!=peer) {
                Count.SPACE_RAY_SUPERSEDED.hit();
                continue;
            }
            var hit=exchange(request.ray,Hit.class,true);
            if (hit!=null && hit.block) Count.SPACE_RAY_HIT.hit();
            slot.complete(request,hit,gate);
        }
    }

    private <T extends Answer> T exchange(Request request, Class<T> type) {
        return exchange(request,type,false);
    }

    private <T extends Answer> T exchange(Request request, Class<T> type,boolean preview) {
        return exchange(request,type,preview,null);
    }

    private <T extends Answer> T exchange(Request request,Class<T> type,boolean preview,BooleanSupplier service) {
        long id=serial.incrementAndGet();
        var timing=timing(request);
        var future=new Response(timing);
        waiting.put(id,future);
        boolean sent=false;
        long submitted=0;
        try {
            long encode=SyncTiming.now();
            var bytes=new ByteArrayOutputStream(288);
            var out=new DataOutputStream(bytes);
            out.writeByte(request instanceof Query ? QUERY : request instanceof Ray ? RAY
                : request instanceof TargetItem.Query ? PICK_ITEM : POSITION);
            out.writeLong(id);
            out.writeLong(request.layout());
            if (request instanceof Query query) {
                query.body.write(out);
                query.motion.write(out);
                writeId(out,query.support);
                query.inherited.write(out);
                out.writeBoolean(query.flying);
            } else if (request instanceof Ray ray) {
                out.writeBoolean(ray.viewer!=null);
                if (ray.viewer!=null) ray.viewer.write(out);
                else ray.body.write(out);
                ray.from.write(out);
                ray.to.write(out);
                out.writeByte(ray.shape.ordinal());
                out.writeByte(ray.fluid.ordinal());
                out.writeBoolean(ray.outline);
                out.writeBoolean(ray.independent);
            } else if (request instanceof TargetItem.Query item) {
                item.write(out);
            } else {
                var pos=(Position)request;
                writeId(out,pos.space);
                pos.local.write(out);
                out.writeBoolean(pos.velocity!=null);
                if (pos.velocity!=null) pos.velocity.write(out);
                else out.writeLong(pos.cell);
            }
            byte[] packet=bytes.toByteArray();
            timing.finish(Stage.requestEncode,encode);
            if (preview) {
                synchronized (this) {
                    if (serverRay && !((Ray)request).independent) return null;
                    submitted=SyncTiming.now();
                    if (!sendRequest(packet,timing)) return null;
                }
                sent=true;
                Count.SPACE_RAY_QUERY.hit();
                if (((Ray)request).independent) Count.SPACE_WORLD_RAY_QUERY.hit();
            } else {
                submitted=SyncTiming.now();
                if (!sendRequest(packet,timing)) return null;
            }
            // Keep the original wait budget separate from end-to-end timing.
            long start=System.nanoTime();
            long end;
            Answer answer;
            try {
                if (service!=null && Thread.currentThread()==owner) {
                    // Reciprocal server queries must keep servicing the existing
                    // read-only queue. Never pump game tasks or writes here.
                    var thread=Thread.currentThread();
                    future.thenRun(() -> LockSupport.unpark(thread));
                    long deadline=start+TimeUnit.MILLISECONDS.toNanos(waitMillis(request));
                    while (!future.isDone()) {
                        if (Thread.interrupted()) throw new InterruptedException();
                        long left=deadline-System.nanoTime();
                        if (left<=0) throw new TimeoutException();
                        if (!service.getAsBoolean()) LockSupport.parkNanos(this,left);
                    }
                    answer=future.getNow(null);
                } else answer=future.get(waitMillis(request),TimeUnit.MILLISECONDS);
            }
            finally {
                end=SyncTiming.now();
                if (Features.DETAILS && !preview) TerrainMetrics.record(request instanceof Query ? "spaceMotionWait"
                    : request instanceof Ray ? "spaceRayWait" : request instanceof TargetItem.Query
                    ? "pickItemWait" : "spacePositionWait",end-start);
            }
            if (Features.DETAILS) {
                timing.record(future.ready==0 ? Stage.cancelled : Stage.roundTrip,end-submitted);
                if (future.ready!=0) timing.record(Stage.callerWake,end-future.ready);
            }
            if (!type.isInstance(answer)) {
                if (request instanceof Query) record(Count.SPACE_MOTION_EMPTY,id,request);
                if (request instanceof Ray) record(Count.SPACE_RAY_EMPTY,id,request);
                return null;
            }
            sent=false;
            return type.cast(answer);
        } catch (InterruptedException interrupted) {
            timing.finish(Stage.cancelled,submitted);
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException expired) {
            timing.finish(Stage.timeout,submitted);
            if (request instanceof Query) record(Count.SPACE_MOTION_TIMEOUT,id,request);
            if (request instanceof Ray) record(Count.SPACE_RAY_TIMEOUT,id,request);
            if (request instanceof TargetItem.Query) Count.BLOCK_PICK_ITEM_TIMEOUT.hit();
            return null;
        } catch (ExecutionException | IOException unavailable) {
            return null;
        } finally {
            waiting.remove(id);
            if (sent) {
                Count.SPACE_RAY_REFUSED.hit();
            }
        }
    }

    private boolean sendRequest(byte[] packet,SyncTiming timing) {
        if (link.send(packet,timing,false)) return true;
        Count.SPACE_REQUEST_DROPPED.hit();
        return false;
    }

    private void reply(Pending task,Answer answer) throws IOException {
        long encode=SyncTiming.now();
        var timing=timing(task.query);
        // Kind + id + presence = 10 bytes. Size hints only, non-ASCII still grows.
        var bytes=new BoxWire.Packet(answer==null ? 10 : answer instanceof TargetItem.Result item
            ? 10+item.encodedSizeHint() : 112);
        var out=new DataOutputStream(bytes);
        out.writeByte(answer instanceof Hit ? HIT : answer instanceof Point ? POINT
            : answer instanceof TargetItem.Result ? PICKED_ITEM : REPLY);
        out.writeLong(task.id);
        out.writeBoolean(answer!=null);
        if (answer instanceof Result result) {
            result.motion.write(out);
            result.velocity.write(out);
            out.writeByte(result.flags);
            writeId(out,result.support);
            result.inherited.write(out);
        } else if (answer instanceof Hit hit) {
            writeId(out,hit.space);
            out.writeLong(hit.cell);
            hit.local.write(out);
            hit.physical.write(out);
            out.writeByte(hit.face);
            out.writeBoolean(hit.inside);
            out.writeBoolean(hit.block);
            if (hit.space!=null) {
                hit.localEye.write(out);
                hit.localLook.write(out);
            }
            if (hit.block) {
                out.writeShort(hit.outline.size());
                for (var vertex:hit.outline) vertex.write(out);
            }
        } else if (answer instanceof Point point) {
            point.physical.write(out);
            out.writeBoolean(point.velocity!=null);
            if (point.velocity!=null) point.velocity.write(out);
        } else if (answer instanceof TargetItem.Result item) {
            item.write(out);
            if (bytes.size()>ZoneBoxLink.MAX_MESSAGE) {
                Count.BLOCK_PICK_ITEM_ERROR.hit();
                reply(task,null);
                return;
            }
        }
        var packet=bytes.finish();
        timing.finish(Stage.replyEncode,encode);
        if (!link.send(packet,timing,true)) Count.SPACE_REPLY_DROPPED.hit();
    }

    boolean receive(byte[] bytes) throws IOException {
        if (bytes[0]==PREVIEW_READY) {
            if (bytes.length!=10) throw new IOException("Invalid preview readiness");
            long revision=ByteBuffer.wrap(bytes).getLong(1);
            if (revision<0 || revision<peer.layout || (bytes[9]&~1)!=0) throw new IOException("Invalid preview revision");
            peer=new PreviewGate(revision,bytes[9]!=0);
            LockSupport.unpark(picker);
            return true;
        }
        if ((bytes[0]<QUERY || bytes[0]>POINT) && bytes[0]!=PICK_ITEM && bytes[0]!=PICKED_ITEM) return false;
        long decode=SyncTiming.now();
        var in=new DataInputStream(new ByteArrayInputStream(bytes));
        int kind=in.readUnsignedByte();
        long id=in.readLong();
        try {
            if (kind==QUERY || kind==RAY || kind==POSITION || kind==PICK_ITEM) {
                long layout=in.readLong();
                Request query=kind==RAY ? Ray.read(layout,in)
                    : kind==POSITION ? Position.read(layout,in)
                    : kind==PICK_ITEM ? TargetItem.Query.read(layout,in)
                    : new Query(layout,ActorBody.read(in),Vector.read(in),readId(in),Vector.read(in),in.readBoolean());
                if (in.available()!=0) throw new IOException("Trailing movement query");
                var task=new Pending(id,query,System.nanoTime());
                if (Features.DETAILS) timing(query).record(Stage.requestDecode,task.received-decode);
                if (kind==RAY) {
                    var replaced=(((Ray)query).independent ? worldSlot : entitySlot).getAndSet(task);
                    if (replaced!=null) {
                        record(Count.SPACE_RAY_REPLACED,replaced.id,replaced.query);
                        reply(replaced,null);
                    }
                } else if (!priorityQueue.offer(task)) {
                    record(Count.SPACE_QUERY_QUEUE_FULL,id,query);
                    reply(task,null);
                }
                LockSupport.unpark(owner);
            } else {
                Answer result=!in.readBoolean() ? null
                    : kind==HIT ? Hit.read(in)
                    : kind==POINT ? new Point(Vector.read(in),in.readBoolean() ? Vector.read(in) : null)
                    : kind==PICKED_ITEM ? TargetItem.Result.read(in)
                    : new Result(Vector.read(in),Vector.read(in),in.readUnsignedByte(),readId(in),Vector.read(in));
                if (in.available()!=0) throw new IOException("Trailing movement result");
                var future=waiting.get(id);
                if (future!=null) future.deliver(result,decode);
            }
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid space motion",bad); }
        return true;
    }

    public void bind() {
        owner=Thread.currentThread();
        if (picker.getState()==Thread.State.NEW) {
            picker.setDaemon(true);
            picker.start();
        }
    }
    public boolean pending() { return !priorityQueue.isEmpty() || entitySlot.get()!=null || worldSlot.get()!=null; }
    public void serve(Function<Request,Answer> solver) {
        var bound=owner;
        if (bound==null) return;
        if (bound!=Thread.currentThread()) throw new IllegalStateException("Wrong space owner");
        long start=System.nanoTime();
        do {
            var task=priorityQueue.poll();
            if (task==null) {
                task=(worldFirst ? worldSlot : entitySlot).getAndSet(null);
                if (task==null) task=(worldFirst ? entitySlot : worldSlot).getAndSet(null);
                worldFirst=!worldFirst;
            }
            if (task==null) return;
            solve(solver,task);
        } while (System.nanoTime()-start<3_000_000L);
        // Multiple arrivals can share one unpark permit. Do not let an already
        // queued request sleep until the next tick after this slice expires.
        if (pending()) {
            LockSupport.unpark(bound);
            SyncTiming.QUERY_QUEUE.finish(Stage.budgetPending,start);
        }
    }

    private void solve(Function<Request,Answer> solver,Pending task) {
        Answer result=null;
        try {
            if (!link.open()) return;
            long queued=System.nanoTime()-task.received;
            if (queued >= TimeUnit.MILLISECONDS.toNanos(waitMillis(task.query))) {
                timing(task.query).record(Stage.expiredQueue,queued);
                record(Count.SPACE_QUERY_EXPIRED,task.id,task.query);
            } else {
                solving=task.id;
                var timing=timing(task.query);
                timing.record(Stage.ownerQueue,queued);
                result=timing.measured(Stage.dispatch,SyncTiming.now(),solver.apply(task.query));
            }
        } finally {
            solving=0;
            try { reply(task,result); }
            catch (IOException failed) { link.close(); }
        }
    }

    void close() {
        owner=null;
        entityRays.clear();
        worldRays.clear();
        LockSupport.unpark(picker);
        priorityQueue.clear();
        entitySlot.set(null);
        worldSlot.set(null);
        waiting.values().forEach(Response::disconnect);
    }
}
