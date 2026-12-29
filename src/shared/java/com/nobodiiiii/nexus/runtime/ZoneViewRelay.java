package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** In-memory environment exchange. Each bind is authorized using the current world scope and player grants. */
final class ZoneViewRelay {
    private record Binding(String session, String player, String scope, String main, String special, String cameraOwner,
                           long playerEpoch, long scopeEpoch) {
        boolean preview() { return player.isEmpty(); }
    }

    private Binding binding;
    private ZoneEnvironmentWire.Environment environment;

    synchronized void unbind(String session) {
        if (binding == null || !binding.session().equals(session)) return;
        binding = null;
        environment = null;
    }

    JsonElement bind(JournalTables db, JsonObject args, boolean preview) {
        WorldZones.requireProtocol(args);
        synchronized (this) {
            Binding next = db.transaction(false, () -> binding(db, args, preview));
            if (binding == null || !binding.session().equals(next.session()) || !binding.player().equals(next.player())
                || !binding.scope().equals(next.scope()) || binding.playerEpoch() != next.playerEpoch()
                || binding.scopeEpoch() != next.scopeEpoch()) {
                environment = null;
            }
            binding = next;
            return object("main", next.main(), "special", next.special(), "cameraOwner", next.cameraOwner(), "playerEpoch", next.playerEpoch());
        }
    }

    private static Binding binding(JournalTables db, JsonObject args, boolean preview) {
        WorldStore.State world = WorldStore.state(db);
        WorldStore.writer(world, args);
        String session = string(args, "session"), zone = WorldZones.requireUuid(string(args, "zoneId"));
        if (!session.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid zone frame session");
        String scope = "zone:" + zone;
        WorldZones.Scope special = WorldZones.scope(db, world, scope);
        if (preview) {
            if ((!special.state().equals("CREATING") && !special.state().equals("ACTIVE") && !special.state().equals("DEGRADED"))
                    || special.epoch() != number(args, "scopeEpoch", -1))
                throw new WorldStore.Conflict("时区预热环境通道需要当前登记代次");
            return new Binding(session, "", scope, world.owner(), special.owner(), "", 0, special.epoch());
        }
        if (!special.state().equals("ACTIVE")) throw new WorldStore.Conflict("时区图像交换需要已激活的双域");
        JsonElement record = WorldZoneActors.playerStatus(db, args);
        if (record.isJsonNull()) throw new WorldStore.Conflict("当前会话没有玩家写权");
        JsonObject player = record.getAsJsonObject();
        ZoneProtocol.Phase phase = ZoneProtocol.Phase.valueOf(string(player, "phase"));
        if (phase != ZoneProtocol.Phase.READY && phase != ZoneProtocol.Phase.COMMITTED && phase != ZoneProtocol.Phase.RECOVERING)
            throw new WorldStore.Conflict("等待玩家越界事务提交后再绑定帧资源");
        long epoch = number(player, "playerEpoch");
        if (epoch != number(args, "playerEpoch", -1)) throw new WorldStore.Conflict("帧资源绑定的玩家代次失效");
        String owner = string(player, "ownerScope");
        if (!ZoneProtocol.MAIN.equals(owner) && !scope.equals(owner)) throw new WorldStore.Conflict("玩家所属时区与渲染会话不一致");
        return new Binding(session, string(args, "playerUuid"), scope, world.owner(), special.owner(),
            ZoneProtocol.MAIN.equals(owner) ? world.owner() : special.owner(), epoch, special.epoch());
    }

    synchronized JsonElement dispatch(String operation, JsonObject args) {
        WorldZones.requireProtocol(args);
        String endpoint = string(args, "instance");
        if (binding == null || !binding.session().equals(string(args, "session"))
            || !endpoint.equals(binding.main()) && !endpoint.equals(binding.special())) return JsonNull.INSTANCE;
        return switch (operation) {
            case "zonePostEnvironment" -> value(publishEnvironment(endpoint, args.getAsJsonObject("environment")));
            case "zoneReadEnvironment" -> environment == null || environment.sample <= number(args, "after", -1)
                ? JsonNull.INSTANCE : environment.json();
            default -> throw new IllegalArgumentException("Unknown frame exchange operation");
        };
    }

    private boolean publishEnvironment(String endpoint, JsonObject payload) {
        if (!endpoint.equals(binding.main())) return false;
        ZoneEnvironmentWire.Environment next = ZoneEnvironmentWire.Environment.read(payload);
        if (environment != null && next.sample <= environment.sample) return false;
        environment = next;
        return true;
    }

    synchronized void revalidate(JournalTables db) {
        if (binding == null) return;
        boolean current = db.transaction(false, () -> {
            WorldStore.State world = WorldStore.state(db);
            if (!world.owner().equals(binding.main())) return false;
            WorldZones.Scope special = WorldZones.scope(db, world, binding.scope());
            if (special.epoch() != binding.scopeEpoch() || !special.owner().equals(binding.special())) return false;
            if (binding.preview()) return special.state().equals("CREATING") || special.state().equals("ACTIVE") || special.state().equals("DEGRADED");
            if (!special.state().equals("ACTIVE")) return false;
            JsonElement value = WorldZoneActors.playerStatus(db, object("playerUuid", binding.player()));
            if (!value.isJsonObject()) return false;
            JsonObject player = value.getAsJsonObject();
            String phase = string(player, "phase");
            return number(player, "playerEpoch") == binding.playerEpoch()
                && (phase.equals("READY") || phase.equals("COMMITTED") || phase.equals("RECOVERING"));
        });
        if (!current) {
            binding = null;
            environment = null;
        }
    }
}
