package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.*;

/** One authenticated connection generation. Only the owner thread samples native state. */
public final class SpaceCellViews {
    private static final int SPACE_CELL_VIEW=38, SPACE_POSES=42;
    public static final int BATCH=128;
    public record Update(long layout,long position,UUID space,BlockCall.Reply sample) {
        public boolean invalidated() { return sample==null; }
    }
    private final ConcurrentHashMap<Long,Update> latest=new ConcurrentHashMap<>();
    private final ZoneBoxLink link;

    public SpaceCellViews(ZoneBoxLink link) { this.link=link; }

    /** Client-only transforms. Keep a nearby local origin in double precision, even
     * when the storage grid is millions of blocks from the physical camera. */
    public record Pose(Vector origin,Vector position,double qx,double qy,double qz,double qw,
                       double sx,double sy,double sz) {
        public Pose {
            double norm=qx*qx+qy*qy+qz*qz+qw*qw;
            if (!(Math.abs(norm-1)<1e-5) || !Double.isFinite(sx) || !Double.isFinite(sy)
                    || !Double.isFinite(sz) || sx==0 || sy==0 || sz==0)
                throw new IllegalArgumentException("Invalid space transform");
        }
        private Vector rotate(double x,double y,double z,double w) {
            double a=2*(qy*z-qz*y), b=2*(qz*x-qx*z), c=2*(qx*y-qy*x);
            return new Vector(x+w*a+qy*c-qz*b,y+w*b+qz*a-qx*c,z+w*c+qx*b-qy*a);
        }
        public Vector normal(double x,double y,double z) { return rotate(x*sx,y*sy,z*sz,qw); }
        public Vector global(double x,double y,double z) {
            var v=normal(x-origin.x(),y-origin.y(),z-origin.z());
            return new Vector(position.x()+v.x(),position.y()+v.y(),position.z()+v.z());
        }
        public Vector local(double x,double y,double z) {
            var v=rotate(x-position.x(),y-position.y(),z-position.z(),-qw);
            return new Vector(origin.x()+v.x()/sx,origin.y()+v.y()/sy,origin.z()+v.z()/sz);
        }
        private void write(DataOutput out) throws IOException {
            origin.write(out);
            position.write(out);
            out.writeDouble(qx); out.writeDouble(qy); out.writeDouble(qz); out.writeDouble(qw);
            out.writeDouble(sx); out.writeDouble(sy); out.writeDouble(sz);
        }
        private static Pose read(DataInput in) throws IOException {
            return new Pose(Vector.read(in),Vector.read(in),in.readDouble(),in.readDouble(),in.readDouble(),
                in.readDouble(),in.readDouble(),in.readDouble(),in.readDouble());
        }
    }
    public record Poses(Pose logical,Pose render) {}
    private record Scene(long layout,Map<UUID,Poses> transforms) {}
    private volatile Scene received;
    private Scene published;

    /** One complete snapshot per changed host frame. A refused frame never
     * becomes the baseline. Empty snapshots revoke unloaded spaces. */
    public void publishPoses(long layout,Map<UUID,Poses> transforms) {
        if (published!=null && published.layout==layout && published.transforms.equals(transforms)) return;
        try {
            var bytes=new ByteArrayOutputStream();
            var out=new DataOutputStream(bytes);
            out.writeByte(SPACE_POSES);
            out.writeLong(layout);
            for (var entry:transforms.entrySet()) {
                BoxWire.uuid(out,entry.getKey());
                entry.getValue().logical.write(out);
                entry.getValue().render.write(out);
            }
            if (link.sendView(bytes.toByteArray())) published=new Scene(layout,Map.copyOf(transforms));
        } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
    }

    private boolean receivePoses(DataInputStream in) throws IOException {
        long layout=in.readLong();
        var next=new HashMap<UUID,Poses>();
        try {
            while (in.available()!=0) {
                if (next.put(BoxWire.uuid(in),new Poses(Pose.read(in),Pose.read(in)))!=null)
                    throw new IOException("Duplicate space transform");
            }
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid space transform",invalid); }
        received=new Scene(layout,Map.copyOf(next));
        return true;
    }

    private Poses lookup(long layout,UUID space) {
        var frame=received;
        return frame!=null && frame.layout==layout && link.open() && space!=null ? frame.transforms.get(space) : null;
    }
    public Pose pose(long layout,UUID space) {
        var pair=lookup(layout,space);
        return pair==null ? null : pair.render;
    }
    public Pose logicalPose(long layout,UUID space) {
        var pair=lookup(layout,space);
        return pair==null ? null : pair.logical;
    }

    /** Remove before sampling so reentrant edits remain queued. Native reads and
     * their side effects stay on the owner thread. Delay unloaded positions to
     * the back of the queue so they cannot block other grids. */
    public void publishDirty(Set<Long> dirty,Supplier<BlockBoxManifest> manifest,LongPredicate loaded,
                             BiFunction<Long,UUID,Update> sample) throws IOException {
        if (dirty.isEmpty()) return;
        var basis=manifest.get();
        var keys=new ArrayList<Long>(Math.min(dirty.size(),BATCH));
        for (var key:dirty) {
            keys.add(key);
            if (keys.size()==BATCH) break;
        }
        var batch=new ArrayList<Update>(keys.size());
        long start=System.nanoTime();
        int sent=0;
        try {
            for (var key:keys) {
                if (manifest.get()!=basis || !batch.isEmpty() && System.nanoTime()-start>=2_000_000L) break;
                var space=basis.spaces().get(key);
                dirty.remove(key);
                if (space==null) continue;
                try {
                    if (!loaded.test(key)) { dirty.add(key); continue; }
                    var update=sample.apply(key,space);
                    if (update!=null) batch.add(update);
                } catch (RuntimeException | Error failure) {
                    dirty.add(key);
                    throw failure;
                }
            }
            if (!batch.isEmpty() && manifest.get()==basis) sent=send(basis.layoutRevision(),batch);
        } finally {
            for (int i=sent;i<batch.size();i++) dirty.add(batch.get(i).position());
        }
    }

    /** An invalidation carries only an address. The material owner will sample
     * it using the same path for a cold binding and for a neighbour change. */
    public boolean request(long layout,Map<Long,UUID> positions) throws IOException {
        var batch=new ArrayList<Update>(positions.size());
        positions.forEach((key,space) -> batch.add(new Update(layout,key,space,null)));
        return send(layout,batch)==batch.size();
    }

    private int send(long layout,List<Update> batch) throws IOException {
        if (batch.isEmpty() || batch.size()>BATCH) throw new IOException("Invalid space batch");
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);
        out.writeByte(SPACE_CELL_VIEW);
        out.writeLong(layout);
        int sent=0;
        for (int i=0;i<batch.size();i++) {
            var change=batch.get(i);
            var sample=change.sample();
            if (change.layout()!=layout || sample!=null && sample.status()!=BlockCall.Status.VALUE)
                throw new IOException("Invalid space view");
            var payload=sample==null ? null : sample.encode();
            int size=payload==null ? 0 : payload.length;
            if (bytes.size()+28+size>ZoneBoxLink.MAX_PACKET) {
                if (!link.sendView(bytes.toByteArray())) return sent;
                sent=i;
                bytes.reset();
                out.writeByte(SPACE_CELL_VIEW);
                out.writeLong(layout);
            }
            out.writeLong(change.position());
            BoxWire.uuid(out,change.space());
            out.writeInt(size);
            if (payload!=null) out.write(payload);
        }
        return link.sendView(bytes.toByteArray()) ? batch.size() : sent;
    }

    public boolean receive(byte[] frame) throws IOException {
        if (frame[0]==SPACE_POSES) return receivePoses(new DataInputStream(new ByteArrayInputStream(frame,1,frame.length-1)));
        if (frame[0]!=SPACE_CELL_VIEW) return false;
        var in=new DataInputStream(new ByteArrayInputStream(frame,1,frame.length-1));
        long layout=in.readLong();
        var batch=new ArrayList<Update>();
        do {
            long pos=in.readLong();
            UUID space=BoxWire.uuid(in);
            int length=in.readInt();
            if (batch.size()>=BATCH || length<0 || length>in.available()) throw new IOException("Invalid space batch");
            BlockCall.Reply sample=null;
            if (length!=0) {
                byte[] payload=new byte[length];
                in.readFully(payload);
                sample=BlockCall.Reply.decode(payload);
                if (sample.status()!=BlockCall.Status.VALUE) throw new IOException("Invalid space view");
            }
            batch.add(new Update(layout,pos,space,sample));
        } while (in.available()!=0);
        for (var change:batch) latest.put(change.position(),change);
        return true;
    }

    public void drain(long layout,Consumer<Update> consumer) {
        latest.forEach((pos,value) -> {
            if (value.layout()<=layout && latest.remove(pos,value)) consumer.accept(value);
        });
    }
}
