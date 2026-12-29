package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorCall;
import java.lang.reflect.Field;

/** Native copy constructors and comparisons read these public effect facts directly.
 * Refresh only the local argument, never the authoritative instance or its hidden chain. */
final class EffectFields {
    private final Field duration,amplifier,ambient,particles,icon;

    EffectFields(Class<?> owner,String time,String power,String ambient,String particles,String icon) {
        this.duration=field(owner,"duration",time);
        this.amplifier=field(owner,"amplifier",power);
        this.ambient=field(owner,icon==null ? "isAmbient" : "ambient",ambient);
        this.particles=particles==null ? null : field(owner,icon==null ? "showParticles" : "visible",particles);
        this.icon=icon==null ? null : field(owner,"showIcon",icon);
    }

    private static Field field(Class<?> owner,String name,String mapped) {
        try {
            Field field;
            try { field=owner.getDeclaredField(name); }
            catch (NoSuchFieldException production) { field=owner.getDeclaredField(mapped); }
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("Missing effect field "+name,failure); }
    }

    void apply(Object view,ActorCall.Payload p) {
        try {
            duration.setInt(view,icon==null && p.a()==-1 ? Integer.MAX_VALUE : p.a());
            amplifier.setInt(view,p.b());
            ambient.setBoolean(view,(p.flags()&2)!=0);
            if (particles!=null) particles.setBoolean(view,(p.flags()&4)!=0);
            if (icon!=null) icon.setBoolean(view,(p.flags()&8)!=0);
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot refresh effect argument",failure); }
    }
}
