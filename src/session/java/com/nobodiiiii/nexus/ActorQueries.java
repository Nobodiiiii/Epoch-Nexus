package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** The native enumeration has already filtered its own members. Only test the additional candidates. */
public final class ActorQueries {
    private ActorQueries() {}

    @SuppressWarnings({"unchecked","rawtypes"})
    public static List merge(List nativeValues,ZoneWorld world,Object except,boolean players,
                            double x0,double y0,double z0,double x1,double y1,double z1,
                            Predicate<Object> local,Predicate<Object> accepts) {
        return merge(nativeValues,world,except,players,x0,y0,z0,x1,y1,z1,local,
            value -> accepts.test(value) ? value : null,Integer.MAX_VALUE,false,false);
    }

    @SuppressWarnings({"unchecked","rawtypes"})
    static List merge(List nativeValues,ZoneWorld world,Object except,boolean players,
                      double x0,double y0,double z0,double x1,double y1,double z1,
                      Predicate<Object> local,Function<Object,Object> select,int limit,boolean append,boolean shape) {
        List result=nativeValues;
        if (!append) for(Object value:nativeValues) if (!local.test(value)) {
            if (!append && result==nativeValues) result=new ArrayList(nativeValues);
            result.remove(value);
        }
        // Frozen observers are still excluded when this level accepts no peer candidates.
        if (!Features.ENTITY_QUERY) return result;
        var candidates=players ? world.actors.players() : world.actors.query(x0,y0,z0,x1,y1,z1);
        for(ActorBody sample:candidates) {
            if (result.size()>=limit) break;
            // An earlier predicate may have invoked an owner operation on this candidate.
            var candidate=world.actors.lookup(sample.key());
            if (candidate==null || world.actors.local(candidate.key().uuid()) || players && !candidate.has(ActorBody.PLAYER)
                    || !candidate.intersects(shape,x0,y0,z0,x1,y1,z1)) continue;
            long epoch=candidate.key().playerEpoch();
            // The native exclusion can be the resident observer for this same remote player.
            // Honor it before creating a reference or running the caller's predicate.
            if (except!=null && epoch>0 && world.residentObserver(candidate.key())==except) continue;
            // The menu may bind before the next directory update. Always use one player reference
            // and keep the frozen resident out of queries, including queries with side effects.
            var loan=epoch>0 ? world.menuLoan(epoch) : null;
            if (candidate.has(ActorBody.INVENTORY_LENT) && loan==null) continue;
            var value=world.reference(candidate);
            if (value==null || value==except || !value.nexusLink().valid()
                    || !value.nexusLink().body().intersects(shape,x0,y0,z0,x1,y1,z1)) continue;
            if (loan!=null) loan.bindViewer(value);
            var selected=select.apply(value);
            if (selected==null) continue;
            if (!append && result==nativeValues) result=new ArrayList(nativeValues);
            result.add(selected);
        }
        return result;
    }
}
