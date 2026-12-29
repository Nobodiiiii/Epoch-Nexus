package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.util.*;

import static com.nobodiiiii.nexus.box.BlockCall.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.box.BlockCall.Status.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;

/** Material-side move protocol. The spatial host supplies ordered addresses and
 * a rotation. Both the tile and its saved data stay on the material server. */
public abstract class SpaceTransfer<P,S,T,D> {
    public enum Reason {
        same_pos, owner_mismatch, unavailable_state, space_mismatch, ensure_plot_failed, target_occupied,
        target_be, peer_retains, cannot_claim, missing_material, rotation_invalid, batch_mismatch
    }


    private record Placed<P,S>(P pos,UUID space,S state) {}
    private final ArrayDeque<Placed<P,S>> placed=new ArrayDeque<>();
    private final List<BlockCall> checked=new ArrayList<>();
    private final Set<Long> sources=new HashSet<>(), destinations=new HashSet<>();
    private final BoxProjection.Host host;
    private final BoxProjection projection;
    private long window;
    private int count,committed;

    protected SpaceTransfer(BoxProjection.Host host,BoxProjection projection) {
        this.host=host;
        this.projection=projection;
    }
    protected abstract P position(long key);
    protected abstract long key(P pos);
    protected abstract boolean available(P pos);
    protected abstract boolean loaded(P pos);
    protected abstract boolean permits(P pos);
    protected abstract S state(P pos);
    protected abstract boolean air(S state);
    protected abstract boolean proxy(S state);
    protected abstract Reason blocked(P to,Move move,S prior);
    protected abstract boolean hasTile(S state);
    protected abstract T tile(P pos);
    protected abstract S rotate(S state,int rotation);
    protected abstract D save(T tile);
    protected abstract void put(P pos,S state,D data);
    protected abstract void restore(P pos,D data);
    protected abstract void clear(P pos);
    protected abstract void changed(P pos);
    protected abstract void sendRemoval(P pos,S original);
    protected abstract void notifyPlacement(P pos,S state);
    protected abstract boolean releaseMoved(ZoneCells release) throws IOException;
    protected abstract int flags(P pos,S state);
    protected abstract Reply view(P pos,S state,int result);
    protected abstract void refused(String message);

    private Reply reject(P from,P to,Reason reason) {
        refused(from+" -> "+to+" "+reason);
        return new Reply(DENIED,ANONYMOUS,-1-reason.ordinal(),0);
    }

    public static void install(BoxProjection projection,boolean guest,BlockBoxManifest before,
                               BlockBoxManifest next,Map<Long,UUID> targets) throws IOException {
        if (before==next) return;
        if (guest) projection.receiveLayout(before,next);
        else {
            long first=targets.keySet().stream().filter(key -> !before.claimed(key)).findFirst().orElseThrow();
            projection.publishCell(before,first,next);
        }
    }

    public final Reply apply(BlockCall call) throws IOException {
        var from=position(call.position());
        var move=call.move();
        var to=position(move.to());
        boolean check=call.method()==CHECK_MOVE;
        long current=projection.resources().servingWindow();
        if (check && call.flags()==0) {
            checked.clear();
            sources.clear();
            destinations.clear();
            window=current;
            count=call.depth();
            committed=0;
        }
        if (current==0 || current!=window || count!=call.depth() || count<=0 || call.flags()<0 || call.flags()>=count
                || (check ? call.flags()!=checked.size() || !destinations.add(move.to()) || sources.contains(call.position())
                : checked.size()!=count || committed!=call.flags() || checked.get(committed).position()!=call.position()
                    || !checked.get(committed).move().equals(move)))
            return reject(from,to,Reason.batch_mismatch);
        var before=host.manifest();
        if (from.equals(to)) return reject(from,to,Reason.same_pos);
        if (!host.owns(call.position()) || !permits(from)) return reject(from,to,Reason.owner_mismatch);
        if (!Objects.equals(before.spaces().get(call.position()),move.sourceSpace()))
            return reject(from,to,Reason.space_mismatch);
        if (!loaded(from) || !available(from) || !available(to)) return reject(from,to,Reason.unavailable_state);
        if (check && !before.claimed(move.to()) && !projection.canClaim(move.to()))
            return reject(from,to,Reason.cannot_claim);
        var original=state(from);
        if (air(original) || proxy(original)) return reject(from,to,Reason.missing_material);
        if (before.claimed(move.to()) && (!host.owns(move.to()) ||
                !Objects.equals(move.targetSpace(),before.spaces().get(move.to()))))
            return reject(from,to,Reason.owner_mismatch);
        var prior=state(to);
        var obstacle=blocked(to,move,prior);
        if (obstacle!=null && !(check && sources.contains(move.to()))) return reject(from,to,obstacle);
        var tile=tile(from);
        if (hasTile(original)!=(tile!=null)) return reject(from,to,Reason.unavailable_state);
        var target=rotate(original,move.rotation());
        if (hasTile(target)!=hasTile(original) || air(target) || proxy(target)) return reject(from,to,Reason.rotation_invalid);
        if (check) {
            sources.add(call.position());
            checked.add(call);
            return new Reply(ANONYMOUS,0,flags(from,original));
        }
        var data=tile==null ? null : save(tile);
        if (committed==0) {
            var targets=new LinkedHashMap<Long,UUID>();
            for (var step:checked) targets.put(step.move().to(),step.move().targetSpace());
            install(projection,host.special(),before,before.placeInSpace(targets,host.special()),targets);
        }
        if (!permits(to) || !permits(from) || state(to)!=prior || state(from)!=original || tile(from)!=tile)
            throw new IOException("Changed native space move "+from+" -> "+to);
        try {
            if (!air(prior)) clear(to);
            put(to,target,data);
            clear(from);
        } catch (RuntimeException failed) {
            if (state(from)==original) {
                if (data!=null) restore(from,data);
                if (state(to)==target) clear(to);
                if (!air(prior) && air(state(to))) put(to,prior,null);
            }
            throw failed;
        } finally {
            changed(from);
            changed(to);
        }
        placed.addLast(new Placed<>(to,move.targetSpace(),target));
        sendRemoval(from,original);
        committed++;
        Count.BLOCK_EXECUTED.hit();
        return move.targetSpace()==null ? new Reply(ANONYMOUS,1,flags(to,target)) : view(to,target,1);
    }

    /** Dispatch neighbour callbacks only once the other server can answer a read. */
    public final void notifyMoved() {
        try {
            while (!placed.isEmpty()) {
                var cell=placed.removeFirst();
                long at=key(cell.pos);
                if (host.owns(at) && Objects.equals(cell.space,host.manifest().spaces().get(at)))
                    notifyPlacement(cell.pos,cell.state);
            }
        } finally { placed.clear(); }
    }

    public final Reply release(P anchor) throws IOException {
        if (window==0 || window!=projection.resources().servingWindow() || count!=committed || checked.isEmpty()
                || checked.get(0).position()!=key(anchor)) return reject(anchor,anchor,Reason.batch_mismatch);
        var builder=new ZoneCells.Builder();
        for (var step:checked) if (step.move().sourceSpace()!=null && !destinations.contains(step.position()))
            builder.set(step.position(),true);
        var release=builder.build();
        if (release.isEmpty() || !releaseMoved(release)) return reject(anchor,anchor,Reason.peer_retains);
        projection.announceCells(host.manifest());
        window=0;
        return new Reply(RETIRED);
    }
}
