package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneCells;
import java.util.function.Function;
import java.util.function.Predicate;

/** Admission before side effects. Call only with the complete native operation, including
 * empty destinations. No world loading, version mapping or ownership changes here. */
public final class BlockOperation {
    private BlockOperation() {}

    /** The original work mode reserves empty space only. Other area transfers retain their
     * existing mapping policy. The strict material mode rejects exclusions before install. */
    public static boolean reservesOnlyAir(BlockBoxManifest manifest) {
        var area = manifest.transferBounds();
        return manifest.state() == BlockBoxManifest.State.CREATING && area.isWorkArea() && !area.takesMaterials();
    }

    /** Only independently movable, dry material. Obtain these facts from native storage,
     * never from the public page, and check both the source and the constructed target. */
    public static boolean independent(boolean fullCollision, boolean movable, boolean dry,
                                      boolean passive, boolean hasProvider) {
        return fullCollision && movable && dry && passive && !hasProvider;
    }

    public static BoxMigration.Declined conflict(long position, String reason) {
        return new BoxMigration.Declined(reasonAt(position,reason));
    }

    public static BoxMigration.Declined occupied(long position, String block) {
        return BoxMigration.Declined.local("目标已有原生方块 " + block + " (" + ZoneCells.x(position)
            + ", " + ZoneCells.y(position) + ", " + ZoneCells.z(position) + ")");
    }

    static String reasonAt(long position, String reason) {
        return "材料工作范围无法整批交接 (" + ZoneCells.x(position)
            + ", " + ZoneCells.y(position) + ", " + ZoneCells.z(position) + ") " + reason;
    }

    public static <P> boolean permitsMove(Predicate<P> writable, Iterable<P> sources,
                                          Function<P,P> destination, Iterable<P> destroyed) {
        for (P pos : destroyed) if (!writable.test(pos)) return false;
        for (P pos : sources)
            if (!writable.test(pos) || !writable.test(destination.apply(pos))) return false;
        return true;
    }
}
