package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

import static com.nobodiiiii.nexus.SablePlots.call;
import static com.nobodiiiii.nexus.SablePlots.type;
import static com.nobodiiiii.nexus.runtime.SpaceMotion.*;

/** Native sub-level narrow phase. The argument is never registered, ticked or sent to a client. */
final class SableContacts {
    private final Method collide, vectors, tracking, inheritedVelocity;
    private final Field motion, inheritedMotion, support, horizontal, vertical, below;

    SableContacts() throws ReflectiveOperationException {
        var algorithm=type("sublevel.entity_collision.SubLevelEntityCollision");
        var info=type("sublevel.entity_collision.SubLevelEntityCollision$CollisionInfo");
        String extensions="mixinterface.entity.entity_sublevel_collision.";
        vectors=type(extensions+"LevelExtension").getMethod("sable$getJOMLSink");
        tracking=type(extensions+"EntityMovementExtension").getMethod("sable$setTrackingSubLevel",type("sublevel.SubLevel"));
        inheritedVelocity=type(extensions+"LivingEntityMovementExtension").getMethod("sable$getInheritedVelocity");
        collide=algorithm.getMethod("collide",Entity.class,Vec3.class,Vec3.class,vectors.getReturnType());
        motion=info.getField("motion");
        inheritedMotion=info.getField("inheritedMotion");
        support=info.getField("trackingSubLevel");
        horizontal=info.getField("subLevelHorizontalCollision");
        vertical=info.getField("verticalCollision");
        below=info.getField("verticalCollisionBelow");
    }

    private static Vec3 nativeVector(Vector v) { return new Vec3(v.x(),v.y(),v.z()); }
    private static Vector vector(Vec3 v) { return new Vector(v.x,v.y,v.z); }

    Result solve(ServerLevel world, Entity actor, Query query, Object prior, java.lang.invoke.MethodHandle uniqueId) {
        if (actor instanceof Player player) player.getAbilities().flying=query.flying();
        actor.horizontalCollision=actor.verticalCollision=actor.verticalCollisionBelow=false;
        call(tracking,actor,prior);
        try {
            var info=call(collide,null,actor,nativeVector(query.motion()),nativeVector(query.inherited()),call(vectors,world));
            var displacement=(Vec3)motion.get(info);
            var ride=(Vec3)inheritedMotion.get(info);
            var candidate=support.get(info);
            boolean grounded=below.getBoolean(info);
            // Match Sable's EntityMixin.collideRedirect. A non-null candidate
            // changes the tracked space only on contact from below. Losing the
            // candidate releases tracking even when we were riding last tick.
            var tracked=candidate==null ? null : grounded ? candidate : prior;
            int flags=(horizontal.getBoolean(info)?HORIZONTAL:0) | (vertical.getBoolean(info)?VERTICAL:0)
                | (grounded?BELOW:0) | (query.body().has(ActorBody.SPRINT) && !actor.isSprinting()?STOP_SPRINT:0);
            var carry=Vector.ZERO;
            if (ride!=null) {
                displacement=displacement.add(ride);
                if (actor instanceof LivingEntity) carry=vector(ride);
            } else if (actor instanceof LivingEntity && !query.inherited().equals(Vector.ZERO)) {
                actor.verticalCollision=(flags & VERTICAL)!=0;
                actor.horizontalCollision=(flags & HORIZONTAL)!=0;
                actor.setOnGround(grounded);
                carry=drag(actor,query.inherited());
            }
            return new Result(vector(displacement),vector(actor.getDeltaMovement()),flags,
                tracked==null ? null : (UUID)call(uniqueId,tracked),carry);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Sable collision result inaccessible",failure);
        } finally {
            call(tracking,actor,(Object)null);
        }
    }

    // Installed by Sable's LivingEntity mixin, so it exists only on the transformed game.
    private static final class Drag {
        static final Method METHOD=bind();
        static Method bind() {
            try {
                var method=LivingEntity.class.getDeclaredMethod("sable$applyDrag");
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                NativeField.warn("Sable inherited velocity decay",unavailable);
                return null;
            }
        }
    }

    private Vector drag(Entity actor,Vector previous) {
        var speed=(Vector3d)call(inheritedVelocity,actor);
        if (speed==null || Drag.METHOD==null || nativeVector(previous).lengthSqr()<=1.0E-7) return Vector.ZERO;
        speed.set(previous.x(),previous.y(),previous.z());
        try {
            call(Drag.METHOD,actor);
            return new Vector(speed.x,speed.y,speed.z);
        } finally { speed.zero(); }
    }
}
