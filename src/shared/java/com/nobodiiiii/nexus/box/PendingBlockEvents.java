package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.lang.reflect.Field;
import java.util.function.ToLongFunction;

/** Look at the native queue on its owning thread. Never copy, replay, or drain an event. */
public final class PendingBlockEvents {
    private PendingBlockEvents() {}

    public static <T> void check(Object level, Field field, Class<T> type, ToLongFunction<T> at,
                                 BlockBoxManifest manifest) throws BoxMigration.Declined {
        if (!manifest.transferBounds().takesMaterials()) return;
        if (field != null) try {
            Object queue = field.get(level);
            if (queue instanceof Object[] buffers) {
                for (Object buffer : buffers) inspect(buffer,type,at,manifest);
            } else inspect(queue,type,at,manifest);
            return;
        } catch (IllegalAccessException | RuntimeException unavailable) {
            NativeField.warn("native block event queue",unavailable);
        }
        throw new BoxMigration.Declined("无法验证待处理的方块事件，工作范围保持原归属");
    }

    private static <T> void inspect(Object queue, Class<T> type, ToLongFunction<T> at,
                                    BlockBoxManifest manifest) throws BoxMigration.Declined {
        if (!(queue instanceof Iterable<?> events)) throw new IllegalStateException("Missing native event queue");
        var area = manifest.transferBounds();
        for (Object entry : events) {
            long p = at.applyAsLong(type.cast(entry));
            if (!manifest.claimed(p) && area.ownsBlock(ZoneCells.x(p), ZoneCells.y(p), ZoneCells.z(p)))
                throw BlockOperation.conflict(p,"存在尚未执行的方块事件");
        }
    }
}
