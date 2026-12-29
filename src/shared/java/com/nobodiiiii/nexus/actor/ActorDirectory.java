package com.nobodiiiii.nexus.actor;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.terrain.TerrainWire;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/** One server thread, one authenticated level pair. A delta is visible only after its last fragment. */
public final class ActorDirectory {
    private static final int RESET=1, END=2, UNAVAILABLE=4;
    private static final int LIMIT=16384, HEARTBEAT=5, MAX_AGE=20, MAX_BUCKETS=128;
    private static final AtomicLong LIFETIME=new AtomicLong();
    private static final class Live {
        final Object instance;
        final ActorBody.Key key;
        long seen;
        Live(Object instance,ActorBody.Key key) { this.instance=instance; this.key=key; }
    }
    // Only the immutable key may also be read by the paired native client.
    // Instance access, sampling and lifetime changes stay on the server thread.
    private final Map<Integer,Live> live=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer,ActorBody> samples=new LinkedHashMap<>();
    private final Set<UUID> localIds=new HashSet<>();
    private final Map<Integer,ActorBody> published=new LinkedHashMap<>(), sending=new LinkedHashMap<>();
    private boolean sendingReset;
    private final Deque<byte[]> outgoing=new ArrayDeque<>();
    private long layout=Long.MIN_VALUE,tick,lastSent,serial;
    private long peerLayout=Long.MIN_VALUE,pendingLayout, sendingLayout, sentLayout=Long.MIN_VALUE;
    private boolean overflow,reset=true;
    private long received,lastUpdate,peerTick,pendingTick;
    private final Map<Integer,ActorBody> peer=new LinkedHashMap<>(), previous=new HashMap<>();
    // peer and its spatial buckets always expose the latest owner observation. Keep the
    // underlying delta base only for the few ids that ran ahead of the ordered stream.
    private record Observation(ActorBody.Key key,long through,ActorBody base) {}
    private final Map<Integer,Observation> observations=new HashMap<>();
    private Map<Integer,ActorBody> building;
    private int buildingSize,baseSize;
    private boolean previousReset;
    // Keep directory order even if an existing actor enters a different bucket.
    private final Map<Integer,Long> order=new HashMap<>();
    private long ordinal;
    private final Map<Section,Map<Long,ActorBody>> index=new HashMap<>();
    private final Map<Long,ActorBody> large=new TreeMap<>(), players=new TreeMap<>();
    private int part;
    private boolean baseline;
    private long changes,bytes;
    /** Retained native targets must not keep a detached level's population or pages reachable. */
    public void clear() {
        layout=Long.MIN_VALUE;
        peerLayout=sentLayout=Long.MIN_VALUE;
        published.clear();
        sending.clear();
        previous.clear();
        building=null;
        live.clear();
        samples.clear();
        localIds.clear();
        outgoing.clear();
        serial=received=peerTick=pendingTick=0;
        part=0;
        reset=true;
        baseline=false;
        clearPeer();
    }

    public void begin(long revision) {
        // The ordered stream and native object lifetimes belong to the level
        // pair. A block edit only fences visibility until both layouts agree.
        layout=revision;
        tick++;
        samples.clear();
        localIds.clear();
        overflow=false;
    }
    public ActorBody.Key identify(Object instance,int id,UUID uuid,long epoch) {
        Live item=live.get(id);
        if (item==null || item.instance!=instance || !item.key.uuid().equals(uuid) || item.key.playerEpoch()!=epoch) {
            item=new Live(Objects.requireNonNull(instance),new ActorBody.Key(id,uuid,LIFETIME.incrementAndGet(),epoch));
            live.put(id,item);
        }
        item.seen=tick;
        return item.key;
    }
    public Object owner(ActorBody.Key key) {
        Live item=live.get(key.id());
        return item!=null && item.key.equals(key) ? item.instance : null;
    }
    public ActorBody.Key predictionKey(int id,UUID uuid) {
        var entry=live.get(id);
        return entry!=null && entry.key.playerEpoch()==0 && entry.key.uuid().equals(uuid) ? entry.key : null;
    }
    public void localIdentity(ActorBody.Key key) {
        if (owner(key)==null) throw new IllegalStateException("Unbound local actor");
        localIds.add(key.uuid());
    }
    public void add(ActorBody body) {
        localIdentity(body.key());
        if (samples.size()>=LIMIT || samples.put(body.id(),body)!=null) overflow=true;
    }
    public void finish() { live.values().removeIf(item -> item.seen!=tick); }
    public boolean current(long revision) {
        return layout==revision && peerLayout==revision && baseline && tick-lastUpdate<=MAX_AGE;
    }
    public void recordStale(long revision) {
        if (layout!=revision) Count.SPACE_DIRECTORY_LOCAL_LAYOUT.hit();
        else if (!baseline) Count.SPACE_DIRECTORY_NO_BASE.hit();
        else if (peerLayout!=revision) Count.SPACE_DIRECTORY_PEER_LAYOUT.hit();
        else if (tick-lastUpdate>MAX_AGE) Count.SPACE_DIRECTORY_EXPIRED.hit();
    }
    public long layout() { return layout; }
    public long peerLayout() { return peerLayout; }
    /** Publish the first complete sample for a new revision ahead of ordinary
     * terrain traffic. An older batch, if any, must finish in stream order. */
    public boolean layoutPending() { return reset || sentLayout!=layout; }
    public long localTick() { return tick; }
    public long peerTick() { return peerTick; }
    public boolean accepts(ActorBody.Key key) {
        ActorBody known=peer.get(key.id());
        if (!current(layout) || local(key.uuid())) return false;
        if (known!=null) return known.key().equals(key);
        var removed=observations.get(key.id());
        return removed==null || !removed.key().equals(key);
    }
    /** The owner's sample N precedes all its synchronous argument/receipt observations
     * at N. The server window serializes those observations, even within one tick. */
    public boolean observe(ActorBody.Key key,ActorBody body,long observed) {
        if (observed<peerTick || !accepts(key) || body!=null && !key.equals(body.key())) return false;
        int id=key.id();
        var prior=observations.get(id);
        if (prior!=null && observed<prior.through()) return false;
        var old=peer.get(id);
        boolean changed=!Objects.equals(old,body);
        if (changed || observed>peerTick)
            observations.put(id,new Observation(key,observed,prior==null ? old : prior.base()));
        if (changed) apply(id,body);
        return true;
    }
    public ActorBody lookup(ActorBody.Key key) {
        ActorBody value=peer.get(key.id());
        return current(layout) && value!=null && value.key().equals(key) ? value : null;
    }
    /** Last confirmed body, never interpolate across an identity change or use it as a solid trail. */
    public ActorBody previous(ActorBody.Key key) {
        if (previousReset) return null;
        ActorBody before=previous.getOrDefault(key.id(),peer.get(key.id()));
        return before!=null && before.key().equals(key) && lookup(key)!=null ? before : null;
    }
    public ActorBody publishedBody(int id) { return samples.get(id); }
    public List<ActorBody> players() { return current(layout) ? List.copyOf(players.values()) : List.of(); }
    public boolean local(UUID uuid) { return localIds.contains(uuid); }
    public int count() { return current(layout) ? peer.size() : 0; }
    public String stats() {
        return "local="+samples.size()+",remote="+count()+",changes="+changes+",tx="+bytes+",pending="+outgoing.size();
    }

    public void publish(Predicate<byte[]> send) throws IOException {
        if (outgoing.isEmpty()) prepare();
        for(int n=0;n<2 && !outgoing.isEmpty();n++) {
            byte[] next=outgoing.peekFirst();
            if (!send.test(next)) break;
            bytes+=next.length;
            outgoing.removeFirst();
            if (outgoing.isEmpty()) {
                if (sendingReset) published.clear();
                sending.forEach((id,body) -> {
                    if (body==null) published.remove(id);
                    else published.put(id,body);
                });
                sending.clear();
                sentLayout=sendingLayout;
                lastSent=tick;
                // Finish the old revision before the new one. Use any remaining
                // packet slot this tick without exceeding the usual two frames.
                if (n==0 && sentLayout!=layout) prepare();
            }
        }
    }

    // Never round positions, hit boxes, health, flags or identity. Coalesce
    // sub-epsilon velocity/angle noise against the last *delivered* sample.
    // Each heartbeat interval includes an exact comparison, even under motion.
    private static boolean jitter(ActorBody a,ActorBody b) {
        return b!=null && a.key().equals(b.key()) && a.flags()==b.flags()
            && a.companion()==b.companion() && a.fireTicks()==b.fireTicks()
            && a.vehicle()==b.vehicle() && a.pierce()==b.pierce()
            && a.x()==b.x() && a.y()==b.y() && a.z()==b.z()
            && a.bounds().equals(b.bounds()) && Objects.equals(a.collision(),b.collision())
            && a.radius()==b.radius() && a.health()==b.health() && a.maximum()==b.maximum()
            && a.absorption()==b.absorption() && a.invulnerableTime()==b.invulnerableTime() && a.hurtTime()==b.hurtTime()
            && a.name().equals(b.name()) && a.team().equals(b.team())
            && Math.abs(a.dx()-b.dx())<=1e-7 && Math.abs(a.dy()-b.dy())<=1e-7 && Math.abs(a.dz()-b.dz())<=1e-7
            && Math.abs(a.yaw()-b.yaw())<=1e-4 && Math.abs(a.pitch()-b.pitch())<=1e-4;
    }

    private void prepare() throws IOException {
        int mode=overflow ? RESET|UNAVAILABLE : reset ? RESET : 0;
        sendingReset=mode!=0;
        if (!sendingReset) for (int id:published.keySet()) if (!samples.containsKey(id)) sending.put(id,null);
        if (!overflow) for (var entry:samples.entrySet()) {
            var body=entry.getValue();
            var prior=published.get(entry.getKey());
            if (!sendingReset && (body.equals(prior) || tick%HEARTBEAT!=0 && jitter(body,prior))) continue;
            sending.put(entry.getKey(),body);
        }
        if (!sendingReset && sending.isEmpty() && sentLayout==layout && tick-lastSent<HEARTBEAT) return;
        sendingLayout=layout;
        long sequence=++serial;
        if (sequence<=0) throw new IOException("Exhausted actor sequence");
        reset=overflow;
        int fragment=0;
        var buffer=new ByteArrayOutputStream();
        var data=new DataOutputStream(buffer);
        for(var entry:sending.entrySet()) {
            if (entry.getValue()==null) {
                data.writeByte(0);
                data.writeInt(entry.getKey());
                changes++;
                continue;
            }
            if (buffer.size()>ZoneBoxLink.MAX_PACKET-1024) {
                enqueue(sequence,fragment++,mode,buffer);
                buffer.reset();
            }
            data.writeByte(1);
            entry.getValue().write(data);
            changes++;
        }
        enqueue(sequence,fragment,mode|END,buffer);
    }

    private void enqueue(long sequence,int fragment,int mode,ByteArrayOutputStream data) throws IOException {
        var buffer=new ByteArrayOutputStream(data.size()+30);
        var out=new DataOutputStream(buffer);
        out.writeByte(TerrainWire.ACTORS);
        out.writeLong(layout);
        out.writeLong(sequence);
        out.writeLong(tick);
        out.writeInt(fragment);
        out.writeByte(mode);
        data.writeTo(buffer);
        if (buffer.size()>ZoneBoxLink.MAX_PACKET) throw new IOException("Actor page too large");
        outgoing.addLast(buffer.toByteArray());
    }

    public boolean receive(byte[] packet) throws IOException {
        if (packet.length==0 || packet[0]!=TerrainWire.ACTORS) return false;
        if (packet.length>ZoneBoxLink.MAX_PACKET) throw new IOException("Oversize actor packet");
        var in=new DataInputStream(new ByteArrayInputStream(packet));
        in.readByte();
        long revision=in.readLong();
        // Consume deltas in order even when the other end adopted an edit a
        // tick earlier. No fragment becomes visible before its END marker.
        long next=in.readLong(),sampleTick=in.readLong();
        int fragment=in.readInt(),mode=in.readUnsignedByte();
        if ((mode&~7)!=0 || fragment<0 || fragment>64 || next<=0)
            throw new IOException("Invalid actor page");
        if (fragment==0 && (mode&RESET)!=0 && next>received) {
            building=new LinkedHashMap<>();
            buildingSize=0;
            part=0;
            received=next-1;
        }
        if (next<=received) return true;
        if (building==null && !baseline && received==0) return true;
        if (next!=received+1 || fragment!=part || building==null && !baseline)
            throw new IOException("Out of sequence actor page");
        if (fragment==0) {
            pendingTick=sampleTick;
            pendingLayout=revision;
        }
        if (revision!=pendingLayout) throw new IOException("Mixed actor page layouts");
        if (sampleTick<=0 || sampleTick<peerTick || sampleTick!=pendingTick) throw new IOException("Invalid actor sample time");
        if (building==null && in.available()!=0) {
            building=new LinkedHashMap<>();
            buildingSize=baseSize;
        }
        try {
            while(in.available()>0) {
                int type=in.readUnsignedByte();
                if (type>1) throw new IOException("Invalid actor record");
                ActorBody value=type==1 ? ActorBody.read(in) : null;
                int id=value==null ? in.readInt() : value.id();
                var proof=observations.get(id);
                var before=building.getOrDefault(id,(mode&RESET)!=0 ? null : proof==null ? peer.get(id) : proof.base());
                if (before!=null) buildingSize--;
                if (value!=null) buildingSize++;
                building.put(id,value);
                if (buildingSize>LIMIT || building.size()>2*LIMIT) throw new IOException("Oversize actor directory");
            }
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid actor description",bad); }
        part++;
        if ((mode&END)!=0) {
            previous.clear();
            previousReset=(mode&RESET)!=0;
            if (previousReset) clearPeer();
            // Even a heartbeat can supersede a synchronous change if the owner
            // returned to its last published state before the next sample.
            for (var it=observations.entrySet().iterator();it.hasNext();) {
                var entry=it.next();
                var proof=entry.getValue();
                if (sampleTick<=proof.through()) continue;
                if (building==null || !building.containsKey(entry.getKey()))
                    apply(entry.getKey(),proof.base());
                it.remove();
            }
            if (building!=null) {
                baseSize=buildingSize;
                building.forEach((id,body) -> {
                    var proof=observations.get(id);
                    if (proof==null) apply(id,body);
                    else observations.put(id,new Observation(proof.key(),proof.through(),body));
                });
            }
            baseline=(mode&UNAVAILABLE)==0;
            lastUpdate=tick;
            peerTick=sampleTick;
            peerLayout=revision;
            received=next;
            part=0;
            building=null;
        }
        return true;
    }

    private static int section(double x) { return (int)Math.floor(x/16.0); }
    private void clearPeer() {
        peer.clear();
        observations.clear();
        baseSize=0;
        index.clear();
        large.clear();
        players.clear();
        order.clear();
        ordinal=0;
    }

    private void apply(int id, ActorBody body) {
        var old=peer.get(id);
        if (old==body) return;
        if (!previousReset) previous.put(id,old);
        Long rank=order.get(id);
        if (old!=null) {
            if (old.has(ActorBody.PLAYER) && (body==null || !body.has(ActorBody.PLAYER))) players.remove(rank);
            // A health, effect or velocity receipt normally replaces the same bucket entries.
            if (body==null || !old.bounds().equals(body.bounds()) || !Objects.equals(old.collision(),body.collision()))
                index(old,rank,false);
        }
        if (body==null) {
            peer.remove(id);
            order.remove(id);
            return;
        }
        if (rank==null) order.put(id,rank=++ordinal);
        peer.put(id,body);
        if (body.has(ActorBody.PLAYER)) players.put(rank,body);
        index(body,rank,true);
    }

    private void index(ActorBody body,Long rank,boolean add) {
        var b=body.bounds();
        var hard=body.collision()==null ? b : body.collision();
        int x0=section(Math.min(b.x0(),hard.x0())), x1=section(Math.max(b.x1(),hard.x1()));
        int y0=section(Math.min(b.y0(),hard.y0())), y1=section(Math.max(b.y1(),hard.y1()));
        int z0=section(Math.min(b.z0(),hard.z0())), z1=section(Math.max(b.z1(),hard.z1()));
        if ((long)(x1-x0+1)*(y1-y0+1)*(z1-z0+1)>MAX_BUCKETS) {
            if (add) large.put(rank,body);
            else large.remove(rank);
            return;
        }
        for(int x=x0;x<=x1;x++) for(int y=y0;y<=y1;y++) for(int z=z0;z<=z1;z++) {
            var key=new Section(x,y,z);
            if (add) index.computeIfAbsent(key,ignored -> new TreeMap<>()).put(rank,body);
            else {
                var group=index.get(key);
                group.remove(rank);
                if (group.isEmpty()) index.remove(key);
            }
        }
    }

    /** A 3x3x3 movement sample has section-aligned exclusive upper bounds.
     * Keep prefetches out of the native query counters. */
    public List<ActorBody> movement(int x,int y,int z) {
        if (peer.isEmpty() || !current(layout)) return List.of();
        return query(x,y,z,x+48,y+48,z+48,1);
    }

    /** The caller supplies its native swept query. Only exact individual boxes pass. */
    public List<ActorBody> query(double x0,double y0,double z0,double x1,double y1,double z1) {
        if (peer.isEmpty() || !current(layout) || !(x0<=x1 && y0<=y1 && z0<=z1)) return List.of();
        var hits=query(x0,y0,z0,x1,y1,z1,0);
        if (!hits.isEmpty()) Count.ACTOR_CANDIDATE.add(hits.size());
        return hits;
    }

    private List<ActorBody> query(double x0,double y0,double z0,double x1,double y1,double z1,int exclusive) {
        int ax=section(x0), bx=section(x1)-exclusive, ay=section(y0), by=section(y1)-exclusive,
            az=section(z0), bz=section(z1)-exclusive;
        if ((long)bx-ax>32 || (long)by-ay>32 || (long)bz-az>32 || bx==Integer.MAX_VALUE || by==Integer.MAX_VALUE
                || bz==Integer.MAX_VALUE || (bx-ax+1)*(by-ay+1)*(bz-az+1)>peer.size()) {
            return matching(peer.values(),x0,y0,z0,x1,y1,z1);
        }
        if (ax==bx && ay==by && az==bz && large.isEmpty()) {
            var group=index.get(new Section(ax,ay,az));
            return group==null ? List.of() : matching(group.values(),x0,y0,z0,x1,y1,z1);
        }
        var candidates=new LinkedHashSet<>(large.values());
        for(int x=ax;x<=bx;x++) for(int y=ay;y<=by;y++) for(int z=az;z<=bz;z++) {
            var group=index.get(new Section(x,y,z));
            if (group==null) continue;
            if (group.size()==peer.size()) return matching(group.values(),x0,y0,z0,x1,y1,z1);
            candidates.addAll(group.values());
        }
        return matching(candidates,x0,y0,z0,x1,y1,z1);
    }

    private static List<ActorBody> matching(Collection<ActorBody> candidates,
                  double x0,double y0,double z0,double x1,double y1,double z1) {
        List<ActorBody> hits=null;
        for (var body:candidates) {
            if (!body.intersects(true,x0,y0,z0,x1,y1,z1)) continue;
            if (hits==null) hits=new ArrayList<>();
            hits.add(body);
        }
        return hits==null ? List.of() : hits;
    }
}
