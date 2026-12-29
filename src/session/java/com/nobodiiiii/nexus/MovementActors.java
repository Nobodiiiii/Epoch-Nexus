package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** The integrated server pins immutable actor facts alongside its movement sections.
 * The prediction thread alone materializes arguments for the native collision predicate.
 * These arguments never join the level, the server's reference map or its call window. */
final class MovementActors {
    private final ZoneWorld world;
    private final ZoneSessionState session;
    final ActorBody.Key player;
    final long layout;
    private final List<ActorBody> bodies;
    private final Arguments arguments;

    /** Solely accessed by the game client. Discard unused handles after one publication. */
    private static final class Arguments {
        private Object level;
        private MovementActors frame;
        private Map<ActorBody.Key,ActorReference> current=new HashMap<>(), prior=new HashMap<>();

        void begin(Object level,MovementActors frame) {
            if (this.level!=level) {
                this.level=level;
                current.clear();
                prior.clear();
            }
            if (this.frame!=frame) {
                this.frame=frame;
                var spare=prior;
                prior=current;
                current=spare;
                current.clear();
            }
        }
    }

    private MovementActors(ZoneWorld world,ZoneSessionState session,ActorBody.Key player,List<ActorBody> bodies,
                           MovementActors previous) {
        this.world=world;
        this.session=session;
        this.player=player;
        this.layout=world.view.layout();
        this.bodies=bodies;
        arguments=previous!=null && previous.session==session && previous.player.equals(player)
            && previous.layout==layout ? previous.arguments : new Arguments();
    }

    static MovementActors capture(ZoneWorld world,ZoneSessionState session,ActorBody.Key player,int x,int y,int z,
                                  MovementActors previous) {
        int x0=(x&~15)-16, y0=(y&~15)-16, z0=(z&~15)-16;
        var bodies=world.actors.movement(x0,y0,z0);
        if (bodies.isEmpty()) return null;
        bodies.removeIf(body -> world.actors.local(body.key().uuid()) || body.has(ActorBody.INVENTORY_LENT));
        return bodies.isEmpty() ? null : new MovementActors(world,session,player,bodies,previous);
    }

    boolean sameGeneration(MovementActors current) {
        return this==current || current!=null && arguments==current.arguments && arguments.frame==this;
    }

    boolean authorized() {
        var current=session.current();
        return current!=null && current.epoch()==player.playerEpoch() && current.layoutRevision()==layout
            && current.bounds().isBlockBox() && session.ownsAuthority(current);
    }

    <T> List<T> merge(List<T> local,Object level,double x0,double y0,double z0,double x1,double y1,double z1,
                      Function<ActorLink,ActorReference> create,Class<T> type,Predicate<? super T> accepts) {
        arguments.begin(level,this);
        List<T> result=local;
        for (int i=0;i<bodies.size();i++) {
            var body=bodies.get(i);
            if (!body.intersects(true,x0,y0,z0,x1,y1,z1)) continue;
            var ref=arguments.current.get(body.key());
            if (ref==null) {
                ref=arguments.prior.remove(body.key());
                if (ref==null) {
                    ref=create.apply(new ActorLink(world,body,this));
                    if (ref==null) {
                        Count.ACTOR_UNAVAILABLE.hit();
                        continue;
                    }
                    ref.nexusRefresh();
                } else ref.nexusLink().prediction(ref,this,body);
                arguments.current.put(body.key(),ref);
            }
            T value=type.cast(ref);
            if (!accepts.test(value)) continue;
            if (result==local) result=new ArrayList<>(local);
            result.add(value);
        }
        return world.predicting(this) ? result : local;
    }
}
