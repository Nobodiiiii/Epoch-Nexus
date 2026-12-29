package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoxWire;
import net.minecraft.tileentity.TileEntity;
import java.util.ArrayList;
import java.util.List;

/** Only the owner inspects or operates a native capability. No private tile data is sent to the other client. */
final class LegacyResources {
    private LegacyResources() {}

    static BoxWire.Stock inspect(TileEntity tile, BoxWire.Stock query) {
        List<Resource> sample = new ArrayList<>();
        boolean writable = false;
        if (tile != null && !(tile instanceof LegacyBuffer)) {
            Object handler = LegacyHandlers.handler(tile, query.face(), query.kind());
            if (handler != null) {
                LegacyHandlers.sample(handler, query.kind(), query.face(), sample);
                writable = true;
            }
        }
        return new BoxWire.Stock(query.id(), query.position(), query.kind(), query.face(), true, writable, sample);
    }

    static boolean matches(Resource a, Resource b) {
        return a.sameIdentity(b);
    }

    static boolean represents(Resource resource) {
        try {
            switch (resource.kind()) {
                case ITEM:
                    return !LegacyStacks.empty(LegacyItems.item(resource,1));
                case FLUID:
                    return matches(resource,LegacyBuffer.resource(LegacyBuffer.fluid(resource),1));
                case ENERGY:
                    return !"1.7.10".equals(LegacyBindings.VERSION);
                default: return false;
            }
        } catch (RuntimeException | LinkageError invalid) { return false; }
    }

    static int move(TileEntity tile, int face, Resource resource, long amount, boolean put) {
        if (tile == null || tile instanceof LegacyBuffer || amount > Integer.MAX_VALUE) return 0;
        Object handler = LegacyHandlers.handler(tile, face, resource.kind());
        return handler == null ? 0 : LegacyHandlers.move(handler, face, resource, (int)amount, put, false);
    }
}
