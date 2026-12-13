package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.Snapshot;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.InventoryMenu;

/** Current native player identity, death cursor and disposition of the original inventory and XP. */
public final class NativePearlPlayerDeath {
    private static final Map<ServerPlayer, Death> DEATHS = new WeakHashMap<>();

    private NativePearlPlayerDeath() {}

    static synchronized void capture(ServerPlayer player, Snapshot snapshot) throws IOException {
        Death death = DEATHS.get(player);
        if (death == null || death.player.get() != player) return;
        if (player.getHealth() > 0.0F) {
            DEATHS.remove(player);
            return;
        }
        verifyCursor(player);
        snapshot.capturePearlDeath(death.pearl, player.deathTime, player.isRemoved(), death.accepted,
                death.keepInventory ? null : "immediate", death.keepInventory ? null : death.experienceDropped);
    }

    static void restore(ServerPlayer player, Snapshot snapshot) throws IOException {
        Snapshot.PearlDeath death = snapshot.playerPearlDeath;
        if (death == null) {
            synchronized (NativePearlPlayerDeath.class) { DEATHS.remove(player); }
            return;
        }
        snapshot.requirePearlPlayer(player.getUUID());
        requireSafeRestore(player, snapshot);
        if (player.getHealth() != 0.0F || player.deathTime != death.ticks.shortValue() || player.isRemoved())
            throw new IOException("Native player did not load the exact pearl death cursor");
        // The native player tag stores a signed short even after the live corpse int advances past it.
        player.deathTime = death.ticks;
        if (death.removed) player.remove(Entity.RemovalReason.KILLED);
        verifyCursor(player);
        boolean keepInventory = !"immediate".equals(death.experienceStage);
        synchronized (NativePearlPlayerDeath.class) {
            DEATHS.put(player, new Death(new WeakReference<>(player), UUID.fromString(death.projectile),
                    death.deathAccepted, keepInventory, !keepInventory && !Boolean.FALSE.equals(death.experienceDropped)));
        }
    }

    static void requireSafeRestore(ServerPlayer player, Snapshot snapshot) throws IOException {
        Snapshot.PearlDeath death = snapshot.playerPearlDeath;
        if (death == null) return;
        if (death.ticks == null || death.ticks < 0 || death.removed == null || (death.ticks >= 20) != death.removed)
            throw new IOException("Invalid native pearl death removal boundary");
        if (!safeMenu(player))
            throw new IOException("Close the native player menu and clear its cursor and crafting slots before resuming the corpse");
    }

    private static boolean safeMenu(ServerPlayer player) {
        InventoryMenu inventory = player.inventoryMenu;
        return player.containerMenu == inventory && inventory.getClass() == InventoryMenu.class
                && inventory.getCarried().isEmpty() && inventory.getCraftSlots().isEmpty()
                && inventory.getSlot(inventory.getResultSlotIndex()).getItem().isEmpty();
    }

    private static void verifyCursor(ServerPlayer player) throws IOException {
        if (player.getHealth() != 0.0F || player.deathTime < 0
                || (player.deathTime >= 20) != player.isRemoved()
                || player.isRemoved() && player.getRemovalReason() != Entity.RemovalReason.KILLED)
            throw new IOException("Invalid live native pearl death cursor");
    }

    private record Death(WeakReference<ServerPlayer> player, UUID pearl, boolean accepted, boolean keepInventory,
                         boolean experienceDropped) {}
}
