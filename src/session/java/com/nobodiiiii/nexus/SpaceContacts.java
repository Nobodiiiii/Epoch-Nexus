package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.terrain.Presence;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.WeakHashMap;

import static com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.*;
import static com.nobodiiiii.nexus.runtime.SpaceMotion.*;

/** Thread-confined to either local prediction or the native server. Only carry the
 * solver's support and velocity forward, never reuse a displacement for a later move. */
final class SpaceContacts {
    /** A null step leaves local motion intact. A step with no result defers
     * this displacement on a tracked space without reporting a contact. */
    record Step(Result result, java.util.UUID support) {}

    private record Track(ActorBody.Key key, java.util.UUID support, Vector inherited, int tick) {}
    private final WeakHashMap<Object,Track> tracks=new WeakHashMap<>();
    private final WeakHashMap<Object,Integer> pending=new WeakHashMap<>();

    private static final double MARGIN=2;

    /** One immutable sweep index for both prediction and server movement. Prefix
     * maxima keep long, overlapping boxes even if their starts lie far behind us. */
    static final class Envelopes {
        static final Envelopes EMPTY=new Envelopes(List.of());
        private final List<Presence> source;
        private final Presence[] boxes;
        private final double[] ends;
        private final int axis;
        private final double minX,minY,minZ,maxX,maxY,maxZ;

        private Envelopes(List<Presence> spaces) {
            source=List.copyOf(spaces);
            boxes=source.toArray(new Presence[0]);
            double x0=Double.POSITIVE_INFINITY,y0=x0,z0=x0,x1=-x0,y1=x1,z1=x1;
            for (var box:boxes) {
                x0=Math.min(x0,box.x0()); x1=Math.max(x1,box.x1());
                y0=Math.min(y0,box.y0()); y1=Math.max(y1,box.y1());
                z0=Math.min(z0,box.z0()); z1=Math.max(z1,box.z1());
            }
            minX=x0-MARGIN; minY=y0-MARGIN; minZ=z0-MARGIN;
            maxX=x1+MARGIN; maxY=y1+MARGIN; maxZ=z1+MARGIN;
            axis=x1-x0>=Math.max(y1-y0,z1-z0) ? 0 : y1-y0>=z1-z0 ? 1 : 2;
            Arrays.sort(boxes,Comparator.comparingDouble(this::start));
            ends=new double[boxes.length];
            double end=Double.NEGATIVE_INFINITY;
            for (int i=0;i<boxes.length;i++) {
                var box=boxes[i];
                end=Math.max(end,coord(box.x1(),box.y1(),box.z1()));
                ends[i]=end;
            }
        }

        Envelopes update(List<Presence> spaces) {
            return spaces.isEmpty() ? EMPTY : source.equals(spaces) ? this : new Envelopes(spaces);
        }
        boolean isEmpty() { return boxes.length==0; }
        private double coord(double x,double y,double z) { return axis==0 ? x : axis==1 ? y : z; }
        private double start(Presence box) { return coord(box.x0(),box.y0(),box.z0()); }
        private int first(double low) {
            int from=0,to=ends.length;
            while (from<to) {
                int mid=(from+to)>>>1;
                if (ends[mid]+MARGIN<low) from=mid+1;
                else to=mid;
            }
            return from;
        }
        boolean intersects(Point from,Point to) {
            double a=coord(from.x(),from.y(),from.z()),b=coord(to.x(),to.y(),to.z());
            double high=Math.max(a,b);
            for (int i=first(Math.min(a,b));i<boxes.length && start(boxes[i])-MARGIN<=high;i++)
                if (boxes[i].intersects(from,to)) return true;
            return false;
        }
        boolean near(double x0,double y0,double z0,double x1,double y1,double z1) {
            if (x0>maxX || x1<minX || y0>maxY || y1<minY || z0>maxZ || z1<minZ) return false;
            double high=coord(x1,y1,z1);
            for (int i=first(coord(x0,y0,z0));i<boxes.length && start(boxes[i])-MARGIN<=high;i++) {
                var box=boxes[i];
                if (x0<=box.x1()+MARGIN && x1>=box.x0()-MARGIN && y0<=box.y1()+MARGIN && y1>=box.y0()-MARGIN
                    && z0<=box.z1()+MARGIN && z1>=box.z0()-MARGIN) return true;
            }
            return false;
        }
    }

    boolean near(Object entity,Envelopes spaces,double x0,double y0,double z0,double x1,double y1,double z1,
                 double x,double y,double z) {
        // Presence is sampled every other tick. Allow an approach from either side of the face.
        return tracks.containsKey(entity) || spaces.near(x0+Math.min(0,x),y0+Math.min(0,y),z0+Math.min(0,z),
            x1+Math.max(0,x),y1+Math.max(0,y),z1+Math.max(0,z));
    }

    // A native tick can finish on a moving support without integrating a
    // displacement. Never integrate platform travel twice in the same tick.
    ActorBody.Key supportedLastTick(Object entity,int tick) {
        var track=tracks.get(entity);
        return track!=null && track.support!=null && track.tick==tick-1 ? track.key : null;
    }

    Step query(ZoneBoxLink link,long layout,Object entity,ActorBody body,double x,double y,double z,boolean flying,int tick) {
        pending.remove(entity);
        var last=tracks.remove(entity);
        var prior=last!=null && last.key.equals(body.key()) ? last : null;
        var query=new SpaceMotion.Query(layout,body,new Vector(x,y,z),
            prior==null ? null : prior.support(),prior==null ? Vector.ZERO : prior.inherited(),flying);
        SPACE_MOTION_QUERY.hit();
        var result=link.motion().query(query);
        if (result==null) {
            SPACE_MOTION_REFUSED.hit();
            if (body.has(ActorBody.PLAYER)) SPACE_MOTION_PLAYER_REFUSED.hit();
            if (prior!=null) tracks.put(entity,new Track(prior.key,prior.support,prior.inherited,tick));
            if (query.support()==null) return null;
            SPACE_MOTION_DEFERRED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceMotionDeferred",
                "at="+System.currentTimeMillis()+",entity="+body.id()+",epoch="+body.key().playerEpoch()+",space="+query.support());
            return new Step(null,query.support());
        }
        if (result.flags()!=0) pending.put(entity,result.flags());
        if (result.support()!=null || !result.inherited().equals(Vector.ZERO))
            tracks.put(entity,new Track(body.key(),result.support(),result.inherited(),tick));
        return new Step(result,result.support());
    }

    void clear(Object entity) { tracks.remove(entity); pending.remove(entity); }

    int finish(Object entity,boolean localVertical) {
        var flags=pending.remove(entity);
        if (localVertical) tracks.remove(entity);
        return flags==null ? 0 : flags;
    }
}
