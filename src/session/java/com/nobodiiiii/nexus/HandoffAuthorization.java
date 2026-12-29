package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxPlayerStore;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZonePreparedHandoff;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.util.UUID;

/** Check the same durable identity, geometry and input epoch before either generation touches a native player. */
final class HandoffAuthorization {
    private HandoffAuthorization() {}

    static ZonePreparedHandoff.Ticket verify(ZoneHandoffControl.Message message, UUID player,
                                             String scope, long scopeEpoch, BlockBoxPlayerStore store) throws IOException {
        JsonObject body = message.body();
        var action = ZoneHandoffControl.Action.valueOf(body.get("action").getAsString());
        var ticket = ZonePreparedHandoff.Ticket.read(body.getAsJsonObject("ticket"));
        boolean source = action == ZoneHandoffControl.Action.SEAL || action == ZoneHandoffControl.Action.DEMOTE;
        var side = source ? ticket.source() : ticket.target();
        if (!ticket.crossing().equals(message.crossing()) || !ticket.player().equals(player)
            || !ticket.session().toString().equals(System.getProperty("nexus.sessionId"))
            || !side.instance().equals(System.getProperty("nexus.instanceId")) || !side.scope().equals(scope) || side.scopeEpoch() != scopeEpoch
            || !side.process().equals(ZoneHandoffControl.PROCESS))
            throw new IOException("快路径命令的会话、进程或作用域不匹配");
        if (action == ZoneHandoffControl.Action.WARM || action == ZoneHandoffControl.Action.PREPARE || action == ZoneHandoffControl.Action.SEAL) {
            var session = ZoneLocalSession.state();
            var current = session == null ? null : session.current();
            if (current == null || current.epoch() != ticket.playerEpoch() || current.layoutRevision() != ticket.borderRevision())
                throw new IOException("快路径命令的边界版本已变化");
        } else if (store != null) {
            // A late command from the control queue cannot move a native lock after rollback.
            var grant = store.readForCommand();
            require(grant, "ownerScope", ticket.target().scope());
            if (grant.get("playerEpoch").getAsLong() != Math.incrementExact(ticket.playerEpoch()))
                throw new IOException("方块盒准备回执已过期");
            if (action == ZoneHandoffControl.Action.READY) {
                require(grant, "phase", "READY");
                if (grant.get("lastInputSeq").getAsLong() != body.get("inputSeq").getAsLong())
                    throw new IOException("方块盒首条输入序号不符");
            } else {
                require(grant, "crossingId", ticket.crossing().toString());
                String phase = grant.get("phase").getAsString();
                if (!phase.equals("COMMITTED") && !phase.equals("RECOVERING")
                    || !grant.has("preparedReceipt") || !grant.get("preparedReceipt").equals(body.get("receipt")))
                    throw new IOException("方块盒快路径必须持有已提交的持久回执");
            }
        }
        return ticket;
    }

    static JsonObject arrival(JsonObject snapshot, String scope, ZoneBounds bounds) throws IOException {
        return arrival(snapshot, scope, bounds, null);
    }

    static void markInPlace(JsonObject snapshot, ZoneMotionSignal motion) {
        snapshot.addProperty("zoneManualCrossing", motion.crossing.toString());
        if (motion.openInventory) snapshot.addProperty("zoneOpenInventory", true);
    }

    static boolean inPlace(JsonObject snapshot, UUID crossing) {
        return crossing != null && snapshot.has("zoneManualCrossing")
            && crossing.toString().equals(snapshot.get("zoneManualCrossing").getAsString());
    }

    static boolean wantsInventory(JsonObject snapshot, UUID crossing) {
        return inPlace(snapshot, crossing) && snapshot.has("zoneOpenInventory")
            && snapshot.get("zoneOpenInventory").getAsBoolean();
    }

    static JsonObject arrival(JsonObject snapshot, String scope, ZoneBounds bounds, UUID crossing) throws IOException {
        double x = number(snapshot, "x"), z = number(snapshot, "z");
        boolean inside = bounds.isBlockBox() ? bounds.contains(x, number(snapshot, "y"), z) : bounds.owns(x, z);
        if (inside == ZoneProtocol.MAIN.equals(scope) && !(bounds.isBlockBox() && inPlace(snapshot, crossing)))
            throw new IOException("玩家脚点不在目标写权侧");
        return snapshot;
    }

    static void require(JsonObject grant, String key, String expected) throws IOException {
        if (grant == null || !grant.has(key) || grant.get(key).isJsonNull() || !expected.equals(grant.get(key).getAsString()))
            throw new IOException("原生玩家操作与已提交的时区写权不符 " + key);
    }

    static double number(JsonObject source, String key) throws IOException {
        double value = source.get(key).getAsDouble();
        if (!Double.isFinite(value)) throw new IOException("玩家快照的数值无效：" + key);
        return value;
    }
}
