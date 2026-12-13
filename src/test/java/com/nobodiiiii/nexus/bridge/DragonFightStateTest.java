package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;

public final class DragonFightStateTest {
    public static void main(String[] args) throws Exception {
        DragonFightState active = new DragonFightState();
        active.dragonKilled = true;
        active.previouslyKilled = true;
        active.dragonId = "f47ac10b-58cc-4372-a567-0e02b2c3d479";
        active.exitPortal = new int[]{-3, 64, 5};
        active.gateways = new int[]{18, 0, 13};
        active.respawn = new DragonFightState.Respawn();
        active.respawn.phase = "SUMMONING_PILLARS";
        active.respawn.ticks = 239;
        active.respawn.crystals = new ArrayList<>();
        for (int index = 1; index <= 4; index++) {
            DragonFightState.Crystal crystal = new DragonFightState.Crystal();
            crystal.id = new UUID(1, index).toString();
            crystal.position = new int[]{index - 3, 65, 5};
            active.respawn.crystals.add(crystal);
        }
        active.validate();

        Path dir = Files.createTempDirectory("nexus-fight-state-");
        Path carryFile = dir.resolve("environment.json.gz");
        try {
            WorldExtras.Carry carry = new WorldExtras.Carry();
            carry.dragonFight = active;
            WorldExtras.writeCarry(carryFile, carry);
            WorldExtras.forgetCarry(carryFile);
            WorldExtras.Carry transferred = WorldExtras.readCarry(carryFile);
            check(transferred.dragonFight.respawn.ticks == 239 && transferred.dragonFight.gateways[0] == 18,
                    "A parked fight lost its phase or gateway order");
            check(transferred.dragonFight.respawn.crystals.get(3).id.equals(active.respawn.crystals.get(3).id),
                    "The last attached crystal changed during a parked round trip");
            Snapshot snapshot = checkpoint(transferred.dragonFight);
            com.google.gson.Gson gson = new com.google.gson.Gson();
            DragonFightState restored = gson.fromJson(gson.toJson(snapshot), Snapshot.class).extras.dragonFight;
            check(restored.exitPortal[0] == -3 && restored.respawn.ticks == 239,
                    "Checkpoint changed the native exit or the next effect tick");

            Object server = new Object();
            DragonFightTransfer.stage(server, restored);
            check(DragonFightTransfer.awaitingDragon(server, UUID.fromString(active.dragonId))
                    && !DragonFightTransfer.awaitingDragon(server, UUID.randomUUID()),
                    "A parked fight affected a different dragon");
            restored.exitPortal[0] = 400;
            DragonFightTransfer.restore(server, null, null, state -> {
                throw new AssertionError("Unsupported destination activated an unowned respawn");
            }, state -> false);
            DragonFightState parked = DragonFightTransfer.capture(server, () -> {
                throw new AssertionError("Native default replaced the pending fight");
            }, transferred);
            check(parked.exitPortal[0] == -3 && parked.respawn.ticks == 239, "A pending state was edited through a stale snapshot reference");

            // A later accepted checkpoint records a completed fight and an exhausted ordered list.
            DragonFightState complete = new DragonFightState();
            complete.dragonKilled = true;
            complete.previouslyKilled = true;
            complete.gateways = new int[0];
            DragonFightTransfer.stage(server, complete);
            int[] installs = {0};
            DragonFightTransfer.restore(server, null, null, state -> {
                check(state.respawn == null && state.exitPortal == null && state.gateways.length == 0,
                        "Restoring the latest state recovered old phase or exit fields");
                installs[0]++;
                return true;
            }, state -> false);
            DragonFightTransfer.restore(server, null, null, state -> {
                throw new AssertionError("The accepted fight was replayed after installation");
            }, state -> false);
            check(!DragonFightTransfer.waiting(server) && installs[0] == 1, "Durable defeated state did not install");
            DragonFightState live = complete.copy();
            live.gateways = new int[]{5};
            check(DragonFightTransfer.capture(server, () -> live, transferred).gateways[0] == 5,
                    "Capture returned the initial snapshot after the native manager changed");
            check(!DragonFightTransfer.awaitingDragon(server, UUID.fromString(active.dragonId)),
                    "The former fight UUID stayed pending after replacement");
            check(DragonFightTransfer.capture(server, () -> null, transferred).gateways[0] == 5,
                    "A stale carry hid the last live manager state");

            DragonFightState[] recovered = {null};
            DragonFightTransfer.stage(server, active);
            long deadline = System.nanoTime() + 8_000_000_000L;
            while (DragonFightTransfer.waiting(server) && System.nanoTime() < deadline) {
                DragonFightTransfer.restore(server, null, null, state -> false, state -> {
                    recovered[0] = state;
                    return true;
                });
                if (DragonFightTransfer.waiting(server)) Thread.sleep(100);
            }
            check(!DragonFightTransfer.waiting(server) && recovered[0] != null && recovered[0].respawn == null
                            && recovered[0].exitPortal[0] == active.exitPortal[0],
                    "Missing respawn actors left the native fight pending or discarded durable progression");

            DragonFightState malformed = active.copy();
            malformed.respawn.ticks = 401;
            try {
                malformed.validate();
                throw new AssertionError("Out-of-range native phase tick was accepted");
            } catch (IOException expected) { }
        } finally {
            WorldExtras.forgetCarry(carryFile);
            Files.deleteIfExists(carryFile);
            Files.deleteIfExists(dir);
        }
    }

    private static Snapshot checkpoint(DragonFightState state) {
        Snapshot snapshot = new Snapshot();
        snapshot.extras = new WorldExtras();
        snapshot.extras.dragonFight = state;
        return snapshot;
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
