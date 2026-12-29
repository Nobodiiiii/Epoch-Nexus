package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState.Action;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.player.EntityPlayer;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/** FML's two command signatures delegate here. Actions and eligibility still use the active native lease. */
final class LegacyCommands {
    static final String USAGE = "/epoch_nexus [gui|status|stored|inventory|instances|mapping|zone add|remove|list|status|box|work [materials]|border|auto-switch [on|off]|evacuate|unlock|unlock-all]";
    private LegacyCommands() {}

    static void execute(LegacyRuntime runtime, String[] args) {
        if (!Features.COMMANDS) return;
        LegacyInput input = runtime.input;
        if (!input.eligible()) { input.openPanel(false); return; }
        ZoneLocalSession.startMain();
        EntityPlayer player = LegacyBindings.clientPlayer(runtime.mc);
        LegacyWorld world = runtime.server;
        ZonePanelService.Endpoint endpoint = ZonePanelService.Endpoint.capture(runtime.home, player.getUniqueID());
        String command = args.length == 0 ? (Features.PANEL ? "gui" : "status") : args[0].toLowerCase(Locale.ROOT);
        CompletableFuture<String> reply;
        try {
            switch (command) {
                case "gui": input.openPanel(false); return;
                case "inventory": input.openPanel(true); return;
                case "stored":
                    if (!Features.PANEL) { input.tip("gui.disabled"); return; }
                    runtime.mc.displayGuiScreen(new LegacyPanel(runtime, null, null, false).stored());
                    return;
                case "instances":
                    if (ZoneLocalSession.instances().isEmpty()) input.tip("gui.no_versions");
                    ZoneLocalSession.instances().forEach(instance ->
                        LegacyActions.message(runtime.mc, instance.label() + " · " + instance.status()));
                    return;
                case "status":
                    reply = ZonePanelService.status(runtime.home, endpoint, true, I18n::format);
                    break;
                case "mapping":
                    String request = args.length == 1 ? "validate" : String.join(" ",java.util.Arrays.copyOfRange(args,1,args.length));
                    reply = "export".equals(request) ? LegacyStates.export(runtime.loader())
                        : ZonePanelService.submit(endpoint,new Action("mapping",null,request));
                    break;
                case "zone":
                    if (args.length < 2 || args.length == 2 && "add".equals(args[1])) { input.openPanel(false); return; }
                    String operation = args[1].toLowerCase(Locale.ROOT);
                    if ("status".equals(operation) || "list".equals(operation) || "box".equals(operation) && args.length == 2) {
                        reply = ZonePanelService.status(runtime.home, endpoint, !"list".equals(operation), I18n::format);
                    } else if ("auto-switch".equals(operation) && args.length == 2) {
                        ZoneSessionState session = ZoneLocalSession.state();
                        ZoneSessionState.State current = session == null ? null : session.current();
                        String label = I18n.format(ZoneLocalSession.autoSwitchPlayer() ? "epoch_nexus.gui.auto_switch_on" : "epoch_nexus.gui.auto_switch_off");
                        LegacyActions.message(runtime.mc, I18n.format("epoch_nexus.gui.auto_switch_status",
                            label, runtime.version(), current == null ? 0 : current.epoch()));
                        return;
                    } else {
                        Action action = parse(operation, args, ChunkKey.at(player.posX, player.posZ));
                        if (action.chunk() != null && world.box != null && !world.box.archived()) {
                            BlockBoxManifest box = world.box.manifest();
                            action = action.forNativeWorld(box.zoneId(), box.bounds(), box.targetVersion());
                        }
                        reply = ZonePanelService.submit(endpoint, action);
                    }
                    break;
                default: throw new IllegalArgumentException(USAGE);
            }
        } catch (IllegalArgumentException bad) {
            LegacyActions.message(runtime.mc, bad.getMessage());
            return;
        }
        reply.whenComplete((value, error) -> runtime.execute(() -> {
            if (runtime.server != world || !input.eligible() || !endpoint.session().equals(
                    ZonePanelService.Endpoint.capture(runtime.home, player.getUniqueID()).session())) return;
            String message = error == null ? value : LegacyInput.problem(error);
            if (message != null) for (String line : message.split("\n")) LegacyActions.message(runtime.mc, line);
        }));
    }

    static Action parse(String name, String[] tokens, ChunkKey here) {
        int n = tokens.length;
        if ("add".equals(name) && (n == 3 || n == 5)) return new Action("create", n == 3 ? here : chunk(tokens, 3), tokens[2]);
        if (("remove".equals(name) || "unlock".equals(name)) && (n == 2 || n == 4))
            return new Action("unlock", n == 2 ? null : chunk(tokens, 2), "");
        if ("unlock-all".equals(name) && n == 2) return new Action("unlockAll", null, "");
        if ("evacuate".equals(name) && n == 2) return new Action("evacuate", null, "");
        if ("border".equals(name) && (n == 2 || n == 3 && tokens[2].matches("on|off|auto")))
            return new Action("border", null, n == 3 ? tokens[2] : "");
        if ("auto-switch".equals(name) && n == 3 && tokens[2].matches("on|off"))
            return new Action("autoSwitch", null, tokens[2]);
        boolean work = "work".equals(name);
        boolean materials = work && n == 10 && "materials".equals(tokens[2]);
        if (("box".equals(name) || work) && (n == 9 || materials)) {
            int[] a = new int[6];
            for (int i=0; i<6; i++) a[i] = Integer.parseInt(tokens[n-7+i]);
            ZoneBounds bounds = ZoneBounds.blockBox(a[0],a[1],a[2],a[3],a[4],a[5]);
            if (work) bounds = bounds.asWorkArea(materials ? ZoneBounds.WorkMode.MATERIALS : ZoneBounds.WorkMode.AIR_ONLY);
            return Action.createBox(tokens[n-1], bounds);
        }
        throw new IllegalArgumentException(USAGE);
    }

    private static ChunkKey chunk(String[] args, int start) {
        return new ChunkKey(Integer.parseInt(args[start]), Integer.parseInt(args[start+1]));
    }
}
