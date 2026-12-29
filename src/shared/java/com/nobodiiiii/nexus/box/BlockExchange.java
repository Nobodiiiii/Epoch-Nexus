package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.runtime.DirectionWindow;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.io.UncheckedIOException;

import static com.nobodiiiii.nexus.box.BlockCall.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.box.BlockCall.Status.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;
import static com.nobodiiiii.nexus.terrain.TerrainCell.AIR_STATE;

/** One direction grant covers the previous-state check, native operation and receipt.
 * Native positions and states never leave their own loader. */
public abstract class BlockExchange<P,S> {
    private final BoxProjection.Host host;
    private final BoxProjection projection;

    // Server-thread only. Rebinding the physical lane also retires its window numbers.
    private DirectionWindow lane;
    private GameVersion.Height height;
    private long grant, writes, retryAfter, scalarRetryAfter;
    private final java.util.Map<BlockCall,Reply> reads=new java.util.HashMap<>();

    public final void bind(DirectionWindow lane, GameVersion.Height height) {
        this.lane=lane;
        this.height=height;
        scalarRetryAfter=0;
        endCallback();
    }

    public final void endCallback() {
        if (!reads.isEmpty()) reads.clear();
        grant=retryAfter=0;
    }

    protected BlockExchange(BoxProjection.Host host,BoxProjection projection) {
        this.host=host;
        this.projection=projection;
    }

    protected abstract long key(P pos);
    protected abstract boolean loaded(P pos);
    protected abstract boolean readable(P pos);
    protected String readDenial(P pos) { return readable(pos) ? null : "UNREADABLE"; }
    protected abstract boolean available(P pos);
    protected abstract boolean transferable(P pos,boolean directChunk);
    protected abstract boolean permits(P pos);
    protected abstract boolean capturing();
    protected abstract boolean restoring();
    protected abstract boolean proxy(S state);
    protected abstract boolean air(S state);
    protected abstract boolean material(P pos,S state);
    protected boolean replaceable(P pos,S state) { return false; }
    protected abstract S stored(P pos);
    protected abstract S shape(int flags);
    protected abstract State describe(S state);
    protected abstract S decode(State state);
    protected abstract void refused(Method method,P pos,Status reason);
    protected abstract void stage(P pos,S state,boolean directChunk);
    protected abstract int flags(P pos,S state);
    protected abstract void retire(P pos,int flags) throws IOException;
    protected abstract void changed(P pos);
    protected abstract Reply inspect(P pos,BlockCall call);
    protected abstract Reply mutate(P pos,S old,BlockCall call) throws IOException;

    protected final boolean canClaim(P pos) { return projection.canClaim(key(pos)); }

    // Only a native landing may request an exact replaceable prior state in
    // addition to independent material. Recheck the same condition on retirement.
    private static final int LANDING=1;
    private State identify(P pos,S state,int flags) {
        return material(pos,state) || flags==LANDING && replaceable(pos,state) ? describe(state) : ANONYMOUS;
    }

    /** The original palette remains intact and fenced until the placement
     * publishes its actual writes. Cancellation simply drops this action. */
    public final Runnable replacement(P pos,State expected) {
        var old=stored(pos);
        if (!expected.exact() || !expected.equals(describe(old)) || !replaceable(pos,old)
                || !transferable(pos,false)) return null;
        return () -> {
            if (host.owns(key(pos)) || stored(pos)!=old)
                throw new IllegalStateException("Reserved replacement changed at "+pos);
            stage(pos,decode(AIR_STATE),false);
        };
    }

    private S resolve(P pos,State id) {
        var state=decode(id);
        return state!=null && material(pos,state) ? state : null;
    }

    private Reply request(CapabilitySession channel, P pos, Method method, State state, int flags, int depth) {
        return request(channel,pos,method,state,flags,depth,false);
    }

    private Reply request(CapabilitySession channel, P pos, Method method, State state, int flags, int depth,boolean isolated) {
        try {
            long at=key(pos);
            if (height!=null && !height.includes(ZoneCells.y(at)>>4)) {
                if (method==HARDNESS) Count.BLOCK_HARDNESS_HEIGHT.hit(at,null);
                return new Reply(UNLOADED);
            }
            // Never memoize native behaviour (signals, hardness, permissions, etc.).
            boolean cacheable=lane!=null && (method==READ || method==CHUNK_READ || method==SECTION_READ
                || method==PALETTE_READ || method==FLUID || method==CHUNK_FLUID || method==SECTION_FLUID
                || method==LIGHT || method==RAW_LIGHT);
            var call=new BlockCall(host.manifest(),at,method,state,flags,depth);
            if (cacheable) {
                long active=channel.blockWindow();
                if (active==0 && retryAfter!=0 && System.nanoTime()-retryAfter<0
                        && !lane.canDeclineOffer()) return Reply.DENIED;
                if (active!=grant || writes!=lane.writes()) endCallback();
                if (active!=0 && channel.available()) {
                    var cached=reads.get(call);
                    if (cached!=null) return cached;
                }
            }
            var result=channel.block(call,isolated);
            if (cacheable) {
                grant=channel.blockWindow();
                writes=lane.writes();
                if (grant!=0 && result.status()==VALUE && reads.size()<64) reads.put(call,result);
                // A competing offer can clear during a long callback. Back off only
                // on pre-admission refusal, never on an owner's per-position answer.
                if (grant==0 && result.status()==DENIED) retryAfter=System.nanoTime()+500_000L;
            }
            if (result.status()==Status.DENIED || result.status()==UNLOADED || result.status()==NOT_OWNER) {
                Count.BLOCK_REFUSED.hit();
                refused(method,pos,result.status());
            }
            return result;
        } catch (IOException failure) {
            throw new UncheckedIOException("Native block call "+method+" at "+pos,failure);
        }
    }

    /** Scalar native reads return their own result without a material transfer. */
    public int value(CapabilitySession channel, P pos, Method method, int argument) {
        return value(channel,pos,method,argument,false);
    }

    public int value(CapabilitySession channel,P pos,Method method,int argument,boolean observation) {
        String reason=readDenial(pos);
        if (reason!=null) {
            if (method==HARDNESS) Count.BLOCK_HARDNESS_UNREADABLE.rejected(key(pos),null,reason);
            return -1;
        }
        // A proxy cannot answer a native signal or hardness query. Coalesce
        // only failed admission attempts during the competing direction's
        // priority interval. Never reuse a value or a per-position refusal.
        if (observation && scalarRetryAfter!=0 && channel.blockWindow()==0
                && System.nanoTime()-scalarRetryAfter<0) {
            if (method==HARDNESS) Count.BLOCK_HARDNESS_BACKOFF.hit(key(pos),null);
            return -1;
        }
        long started=observation ? TerrainMetrics.start() : 0;
        var reply=request(channel,pos,method,ANONYMOUS,argument,0,observation);
        if (observation && com.nobodiiiii.nexus.Features.DETAILS) {
            boolean ok=reply.status()==VALUE;
            String phase=switch (method) {
                case HARDNESS -> ok ? "isolatedHardness" : "isolatedHardnessFailed";
                case SIGNAL -> ok ? "isolatedSignal" : "isolatedSignalFailed";
                case DIRECT_SIGNAL -> ok ? "isolatedDirect" : "isolatedDirectFailed";
                case ANALOG -> ok ? "isolatedAnalog" : "isolatedAnalogFailed";
                default -> ok ? "isolatedValue" : "isolatedValueFailed";
            };
            TerrainMetrics.finish(phase,started);
        }
        if (observation && reply.status()==DENIED && channel.blockWindow()==0)
            scalarRetryAfter=System.nanoTime()+2_000_000L;
        else scalarRetryAfter=0;
        if (reply.status()!=VALUE) return -1;
        Count.BLOCK_READ.hit();
        return reply.value();
    }

    /** No layout edit or storage change is made by a read or a permission check. */
    public S read(CapabilitySession channel, P pos, Method method) {
        return read(channel,pos,method,null);
    }

    public S read(CapabilitySession channel, P pos, Method method, SingleCellLedger placement) {
        if (!readable(pos)) return null;
        if (method==PROBE && (!available(pos) || !transferable(pos,false))) return null;
        // Resolve occupancy at the owner before falling back to a projection.
        // A later scalar query cannot undo an earlier stale non-air read.
        var reply=request(channel,pos,method,ANONYMOUS,0,0);
        if (reply.status()!=VALUE) return null;
        Count.BLOCK_READ.hit();
        if (method==PROBE) return resolve(pos,reply.state());
        var exact=decode(reply.state());
        if (placement!=null && (method==READ || method==CHUNK_READ || method==SECTION_READ || method==PALETTE_READ))
            placement.observed(key(pos),exact==null ? ANONYMOUS : reply.state());
        if (exact!=null) return exact;
        // An unavailable registry entry has no local material. A shape is only
        // usable for geometry, and cannot be placed or used to claim a cell.
        return shape(reply.projection());
    }

    /** A moving cell keeps its native material on the remote server, even
     * when the geometric footprint matches another registered state. */
    public Reply spaceView(CapabilitySession channel,P pos) {
        if (!host.manifest().spaces().containsKey(key(pos)) || !readable(pos)) return Reply.DENIED;
        var result=request(channel,pos,SPACE_VIEW,ANONYMOUS,0,0);
        if (result.status()==VALUE) Count.BLOCK_READ.hit();
        return result;
    }

    public int destroy(CapabilitySession channel, P pos, boolean drops, int depth) {
        if (!available(pos)) return denied(pos,DESTROY,"UNAVAILABLE");
        if (capturing()) return denied(pos,DESTROY,"CAPTURE");
        var reply=request(channel,pos,DESTROY,ANONYMOUS,drops ? 1 : 0,depth);
        return reply.status()==VALUE ? apply(channel,pos,reply) : denied(pos,DESTROY,reply.status().name());
    }

    /** A returned record is final, including an unmodified chunk (null previous
     * state). Only a confirmed handoff continues in the caller's original method. */
    public record Previous<T>(T previous) {}

    protected final Previous<S> exchange(CapabilitySession channel, P pos, S state, Method method, boolean flag) {
        if (!method.storageWrite()) throw new IllegalArgumentException("Not a storage write");
        if (!available(pos)) return rejectedChunk(pos,method,"UNAVAILABLE");
        if (!proxy(state)) {
            var id=describe(state);
            if (id.exact()) {
                // The previous state must be representable here before an exchange
                // can change storage. Both requests run under the same grant.
                if (method!=PALETTE_SET) {
                    var getter=method==CHUNK_SET ? CHUNK_READ : method==SECTION_SET ? SECTION_READ : PALETTE_READ;
                    var old=request(channel,pos,getter,ANONYMOUS,0,0);
                    if (old.status()!=VALUE) return rejectedChunk(pos,method,"PREVIOUS_"+old.status().name());
                    if (decode(old.state())==null) return rejectedChunk(pos,method,"PREVIOUS_UNREPRESENTABLE");
                }
                var reply=request(channel,pos,method,id,flag ? 1 : 0,0);
                if (reply.status()==VALUE) {
                    apply(channel,pos,reply);
                    var previous=reply.value()==0 ? null : decode(reply.state());
                    if (reply.value()!=0 && previous==null)
                        throw new IllegalStateException("Cannot represent previous chunk state at "+pos);
                    return new Previous<>(previous);
                }
                if (reply.status()!=UNMAPPED) return rejectedChunk(pos,method,reply.status().name());
            }
            if (handoff(channel,pos,method)<0) return null;
            return new Previous<>(null);
        }
        return rejectedChunk(pos,method,"PROXY");
    }

    private Previous<S> rejectedChunk(P pos,Method method,String reason) {
        denied(pos,method,reason);
        return new Previous<>(null);
    }

    private int denied(P pos,Method method,String reason) {
        if (com.nobodiiiii.nexus.Features.DETAILS)
            Count.WORLD_EXCHANGE_DENIED.rejected(key(pos),method,reason);
        Count.WORLD_WRITE_DENIED.hit();
        return 0;
    }

    /** -1 continues into the original method. A native false is final. */
    public int set(CapabilitySession channel, P pos, S state, int flags, int depth) {
        if (proxy(state)) return denied(pos,SET,"PROXY");
        if (!available(pos)) return denied(pos,SET,"UNAVAILABLE");
        if (restoring()) return denied(pos,SET,"RESTORE");
        if (!capturing()) {
            var id=describe(state);
            if (id.exact()) {
                var reply=request(channel,pos,SET,id,flags,depth);
                if (reply.status()==VALUE) return apply(channel,pos,reply);
                if (reply.status()!=UNMAPPED) return denied(pos,SET,reply.status().name());
            }
        }
        return handoff(channel,pos,SET);
    }

    private int handoff(CapabilitySession channel, P pos, Method method) {
        boolean chunk=method.storageWrite();
        try {
            var offer=probe(channel,pos,chunk,0);
            if (offer==null) return denied(pos,method,"PROBE");
            return acquire(channel,pos,chunk,offer) ? -1 : denied(pos,method,"CLAIM");
        } catch (IOException error) {
            throw new UncheckedIOException("Native cell handoff at "+pos,error);
        }
    }

    private int apply(CapabilitySession channel, P pos, Reply reply) {
        long at=key(pos);
        host.sections().receipt(host.access(),ZoneCells.x(at),ZoneCells.y(at),ZoneCells.z(at),reply.projection());
        channel.changedBlock(at);
        Count.BLOCK_RECEIPT.hit();
        return reply.value();
    }

    /** The owner alone can execute or retire its material. A successful CLAIM
     * must be completed in this same window, against the same revision. */
    protected final Reply perform(P pos,BlockCall call) throws IOException {
        var before=host.manifest();
        if (call.method()==SYNC_MOVE) {
            projection.awaitLayout();
            return new Reply(SYNCED);
        }
        if (call.method()==CONFIRM) {
            if (host.special() || host.owns(call.position()) || !before.claimed(call.position()))
                throw new IOException("Unexpected ownership acknowledgement");
            projection.awaitLayout();
            return new Reply(SYNCED);
        }
        if (!call.method().writes() && call.method()!=PROBE) {
            if (!host.owns(call.position())) return new Reply(NOT_OWNER);
            if (!loaded(pos)) return new Reply(UNLOADED);
            return readable(pos) ? inspect(pos,call) : Reply.DENIED;
        }
        if (!host.owns(call.position())) return denyOwner(call,"NOT_OWNER");
        if (!permits(pos)) return denyOwner(call,"WRITE_GUARD");
        if (!available(pos)) return denyOwner(call,"UNAVAILABLE");
        var old=stored(pos);
        switch (call.method()) {
            case PROBE:
                var id=identify(pos,old,call.flags());
                if (!id.exact()) return denyOwner(call,"NO_EXACT_MATERIAL");
                if (!transferable(pos,false)) return denyOwner(call,"NOT_TRANSFERABLE");
                return new Reply(id,0,0);
            case CLAIM:
            case ADOPT:
                if (!call.state().equals(identify(pos,old,call.flags())) || !transferable(pos,false)) return Reply.DENIED;
                if (call.method()==CLAIM && host.special()) return new Reply(PREPARED);
                int flags=flags(pos,old);
                if (host.special()) projection.adoptCell(before,call.position());
                else projection.publishCell(before,call.position());
                if (host.owns(call.position()) || permits(pos) || stored(pos)!=old)
                    throw new IOException("Cannot retire native block at "+pos);
                if (!air(old)) retire(pos,flags);
                return new Reply(RETIRED);
            default:
                if (capturing() || restoring()) return Reply.DENIED;
                return mutate(pos,old,call);
        }
    }

    private static Reply denyOwner(BlockCall call,String reason) {
        if (call.method()==PROBE) Count.BLOCK_PROBE_DENIED.hit(call.position(),call.method(),0,reason);
        return Reply.DENIED;
    }

    /** A native bulk move can check every destination before the first handoff.
     * The owner compares the offered state again on CLAIM in the same window. */
    record Offer<S>(State state,S prior,S incoming,int flags) {}

    final Offer<S> landing(CapabilitySession channel,P pos) {
        return probe(channel,pos,false,LANDING);
    }

    private Offer<S> probe(CapabilitySession channel,P pos,boolean chunk,int flags) {
        if (!transferable(pos,chunk)) return null;
        var prior=stored(pos);
        if (!air(prior)) return null;
        var offered=request(channel,pos,PROBE,ANONYMOUS,flags,0);
        if (offered.status()!=VALUE) return null;
        var incoming=decode(offered.state());
        if (incoming==null || !offered.state().equals(identify(pos,incoming,flags))) return null;
        return new Offer<>(offered.state(),prior,incoming,flags);
    }

    final boolean acquire(CapabilitySession channel,P pos,boolean chunk,Offer<S> offered) throws IOException {
        var before=host.manifest();
        long key=key(pos);
        var prior=offered.prior();
        var incoming=offered.incoming();

        // While the owner is serving this window it cannot advance simulation. Prove
        // local storage can hold the value before the owner leaves its native cell.
        boolean staged=!air(incoming);
        boolean rollback=true;
        try {
            if (staged) stage(pos,incoming,chunk);
            // An unanswered request to the main mount may already have committed.
            // Do not erase the staged material on an indeterminate result.
            rollback=!host.special();
            var receipt=request(channel,pos,CLAIM,offered.state(),offered.flags(),0);
            if (receipt.status()==Status.DENIED) {
                rollback=true;
                return false;
            }
            if (host.special()) {
                if (receipt.status()!=RETIRED) throw new IOException("Missing owner retirement");
                projection.adoptCell(before,key);
                if (request(channel,pos,CONFIRM,ANONYMOUS,0,0).status()!=SYNCED)
                    throw new IOException("Missing native layout confirmation");
            } else {
                if (receipt.status()!=PREPARED) throw new IOException("Missing owner preparation");
                projection.publishCell(before,key);
                rollback=false;
                // ADOPT still addresses the peer's original revision.
                var retired=channel.block(new BlockCall(before,key,ADOPT,offered.state(),offered.flags(),0));
                if (retired.status()!=RETIRED) throw new IOException("Unconfirmed owner retirement");
                projection.awaitLayout();
            }
            if (!host.owns(key) || !permits(pos) || stored(pos)!=incoming)
                throw new IOException("Wrong native owner or state at "+pos);
            channel.changedBlock(key);
            changed(pos);
            Count.BLOCK_ACQUIRED.hit();
            return true;
        } finally {
            if (staged && rollback && host.manifest()==before && stored(pos)!=prior)
                stage(pos,prior,chunk);
        }
    }
}
