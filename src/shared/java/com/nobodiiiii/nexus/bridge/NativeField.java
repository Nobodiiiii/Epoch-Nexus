package com.nobodiiiii.nexus.bridge;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A failed optional native accessor is diagnosed once per JVM. */
public final class NativeField {
    private static final Set<String> REPORTED=ConcurrentHashMap.newKeySet();

    private NativeField() {}

    public static Field find(String feature,Class<?> owner,String... names) {
        for(String name:names)try {
            Field field=owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch(NoSuchFieldException ignored) { }
        catch(RuntimeException unavailable) {
            warn(feature,unavailable);
            return null;
        }
        warn(feature,new NoSuchFieldException(owner.getName()+" "+String.join(", ",names)));
        return null;
    }

    public static void warn(String feature,Throwable cause) {
        if(REPORTED.add(feature))java.util.logging.Logger.getLogger("Epoch Nexus").log(
                java.util.logging.Level.WARNING,"Native access unavailable for "+feature,cause);
    }
}
