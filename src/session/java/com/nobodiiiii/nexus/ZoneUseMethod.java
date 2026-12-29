package com.nobodiiiii.nexus;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Ordinary private native input callbacks in development and installed mappings. */
final class ZoneUseMethod {
    private final Method method;

    ZoneUseMethod(Class<?> type,String name,String mapped,Class<?>... parameters) {
        method=bind(type,name,mapped,parameters);
    }

    private static Method bind(Class<?> type,String name,String mapped,Class<?>[] parameters) {
        for (var candidate:new String[]{name,mapped}) {
            try {
                var entry=type.getDeclaredMethod(candidate,parameters);
                entry.setAccessible(true);
                return entry;
            } catch (NoSuchMethodException missing) { /* try the installed name */ }
        }
        throw new IllegalStateException("Missing native input method "+type.getName()+"."+name);
    }

    void invoke(Object instance,Object... args) {
        try { method.invoke(instance,args); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failure.getCause());
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }
}
