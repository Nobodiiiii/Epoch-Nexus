package com.nobodiiiii.nexus;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

final class ZoneCommands {
    private ZoneCommands() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (!Features.COMMANDS) return;
        var root = dispatcher.register(Commands.literal(ModIdentity.ID).requires(ZoneCommands::localOwner)
            .executes(c -> Features.PANEL ? open(NexusScreen.Tab.GRID) : query(c, true))
            .then(Commands.literal("status").executes(c -> query(c, true)))
            .then(Commands.literal("mapping")
                .executes(c -> run(c, new ZonePanelState.Action("mapping",null,"validate")))
                .then(Commands.literal("export").executes(c -> use(c,endpoint -> NativeTerrainRegistry.export())))
                .then(Commands.argument("operation",StringArgumentType.greedyString())
                    .suggests((c,b) -> {
                        for (String option : java.util.List.of("validate","reload","preview","preview off","inspect","report","report preview"))
                            if (option.startsWith(b.getRemaining())) b.suggest(option);
                        return b.buildFuture();
                    })
                    .executes(c -> run(c,new ZonePanelState.Action("mapping",null,StringArgumentType.getString(c,"operation"))))))
            .then(Commands.literal("gui").requires(s -> Features.PANEL).executes(c -> open(NexusScreen.Tab.GRID)))
            .then(Commands.literal("instances").requires(s -> Features.PANEL).executes(c -> open(NexusScreen.Tab.INSTANCES)))
            .then(Commands.literal("stored").requires(s -> Features.PANEL).executes(c -> open(NexusScreen.Tab.STORED)))
            .then(Commands.literal("zone")
                .then(Commands.literal("auto-switch").executes(c -> autoSwitch(c, null))
                    .then(Commands.literal("on").requires(s -> Features.HANDOFF_AUTO).executes(c -> autoSwitch(c, true)))
                    .then(Commands.literal("off").requires(s -> Features.HANDOFF_AUTO).executes(c -> autoSwitch(c, false))))
                .then(Commands.literal("box").executes(c -> query(c, true)).then(boxCoordinates(0,null)))
                .then(Commands.literal("work").requires(s -> Features.WORK_AIR || Features.WORK_MATERIALS)
                    .then(boxCoordinates(0,ZoneBounds.WorkMode.AIR_ONLY))
                    .then(Commands.literal("materials").requires(s -> Features.WORK_MATERIALS).then(boxCoordinates(0,ZoneBounds.WorkMode.MATERIALS))))
                .then(add("add"))
                .then(remove("remove"))
                .then(remove("unlock"))
                .then(Commands.literal("unlock-all").executes(c -> run(c, new ZonePanelState.Action("unlockAll", null, ""))))
                .then(Commands.literal("evacuate").executes(c -> run(c, new ZonePanelState.Action("evacuate", null, ""))))
                .then(Commands.literal("border").executes(c -> run(c, new ZonePanelState.Action("border", null, "")))
                    .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((c, b) -> {
                            for (String mode : new String[]{"on", "off", "auto"})
                                if (mode.startsWith(b.getRemainingLowerCase())) b.suggest(mode);
                            return b.buildFuture();
                        }).executes(c -> run(c, new ZonePanelState.Action("border", null, StringArgumentType.getString(c, "mode"))))))
                .then(Commands.literal("list").executes(c -> query(c, false)))
                .then(Commands.literal("status").executes(c -> query(c, true)))));
    }

    private static final String[] BOX_COORDINATES = {"x1", "y1", "z1", "x2", "y2", "z2"};

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, Integer> boxCoordinates(int index,ZoneBounds.WorkMode work) {
        String name = BOX_COORDINATES[index];
        int cap = ChunkKey.LIMIT * 16;
        var arg = Commands.argument(name, name.startsWith("y") ? IntegerArgumentType.integer(ZoneBounds.MIN_BOX_Y, ZoneBounds.MAX_BOX_Y - 1)
            : IntegerArgumentType.integer(-cap, cap - 1));
        if (index == 0) arg.requires(s -> work == null ? Features.ZONE_AREA
            : work == ZoneBounds.WorkMode.MATERIALS ? Features.WORK_MATERIALS : Features.WORK_AIR);
        return index + 1 < BOX_COORDINATES.length ? arg.then(boxCoordinates(index + 1,work))
            : arg.then(Commands.argument("target", StringArgumentType.string()).executes(c -> {
                int[] a = new int[6];
                for (int i = 0; i < a.length; i++) a[i] = IntegerArgumentType.getInteger(c, BOX_COORDINATES[i]);
                try {
                    var bounds = ZoneBounds.blockBox(a[0], a[1], a[2], a[3], a[4], a[5]);
                    return run(c, ZonePanelState.Action.createBox(StringArgumentType.getString(c, "target"), work == null ? bounds : bounds.asWorkArea(work)));
                } catch (IllegalArgumentException invalid) {
                    c.getSource().sendFailure(NexusScreen.literal(invalid.getMessage()));
                    return 0;
                }
            }));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> add(String name) {
        var add = Commands.literal(name).requires(s -> Features.ZONE_COLUMN);
        if (Features.PANEL) add.executes(c -> open(NexusScreen.Tab.GRID));
        return add.then(Commands.argument("target", StringArgumentType.string())
                .executes(c -> run(c, new ZonePanelState.Action("create", here(c), StringArgumentType.getString(c, "target"))))
                .then(Commands.argument("chunkX", coordinate())
                    .then(Commands.argument("chunkZ", coordinate())
                        .executes(c -> run(c, new ZonePanelState.Action("create", coordinates(c), StringArgumentType.getString(c, "target")))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> remove(String name) {
        return Commands.literal(name).executes(c -> run(c, new ZonePanelState.Action("unlock", null, "")))
            .then(Commands.argument("chunkX", coordinate())
                .then(Commands.argument("chunkZ", coordinate())
                    .executes(c -> run(c, new ZonePanelState.Action("unlock", coordinates(c), "")))));
    }

    private static IntegerArgumentType coordinate() { return IntegerArgumentType.integer(-ChunkKey.LIMIT, ChunkKey.LIMIT - 1); }

    private static ChunkKey here(CommandContext<CommandSourceStack> context) {
        var position = context.getSource().getPosition();
        return ChunkKey.at(position.x, position.z);
    }

    private static ChunkKey coordinates(CommandContext<CommandSourceStack> context) {
        return new ChunkKey(IntegerArgumentType.getInteger(context, "chunkX"), IntegerArgumentType.getInteger(context, "chunkZ"));
    }

    private static boolean localOwner(CommandSourceStack source) {
        return source.getServer() instanceof IntegratedServer server && !server.isPublished()
            && source.getEntity() instanceof ServerPlayer player && server.isSingleplayerOwner(player.getGameProfile());
    }

    private static int autoSwitch(CommandContext<CommandSourceStack> context, Boolean requested) {
        var source = context.getSource();
        if (!(source.getEntity() instanceof ServerPlayer player)) return 0;
        if (!source.getLevel().dimension().equals(Level.OVERWORLD)) {
            source.sendFailure(NexusScreen.text("epoch_nexus.gui.overworld"));
            return 0;
        }
        var session = ZoneLocalSession.state();
        var view = session == null ? null : session.current();
        long epoch = view == null ? 0 : view.epoch();
        if (requested == null) {
            var label = NexusScreen.text(ZoneLocalSession.autoSwitchPlayer() ? "epoch_nexus.gui.auto_switch_on" : "epoch_nexus.gui.auto_switch_off");
            player.displayClientMessage(NexusScreen.text("epoch_nexus.gui.auto_switch_status", label, Nexus.VERSION, epoch), false);
            return 1;
        }
        return use(context, endpoint -> ZoneUiRuntime.submit(endpoint,
            new ZonePanelState.Action("autoSwitch", null, requested ? "on" : "off"))
            .thenApply(ignored -> NexusScreen.text("epoch_nexus.gui.auto_switch_status",
                NexusScreen.text(requested ? "epoch_nexus.gui.auto_switch_on" : "epoch_nexus.gui.auto_switch_off"),
                Nexus.VERSION, epoch).getString()));
    }

    private static int open(NexusScreen.Tab tab) {
        Minecraft.getInstance().execute(() -> NexusScreen.open(tab));
        return 1;
    }

    private static int run(CommandContext<CommandSourceStack> c, ZonePanelState.Action action) {
        var host = ZoneLocalSession.main();
        if (Features.PANEL && action.name().equals("createBox") && host == null && !ZoneUiRuntime.managesAsPeer()) {
            var client = Minecraft.getInstance();
            client.execute(() -> NexusScreen.open(action.bounds()));
            return 1;
        }
        if (Features.PANEL && action.name().equals("create") && !ZoneUiRuntime.managesAsPeer() && (host == null || !host.online()))
            return open(NexusScreen.Tab.GRID);
        if (action.chunk() != null) {
            var box = com.nobodiiiii.nexus.box.BlockBoxWorldStore.session(c.getSource().getServer().overworld());
            if (box != null && !box.archived()) {
                var manifest = box.manifest();
                try {
                    var scoped = action.forNativeWorld(manifest.zoneId(), manifest.bounds(), manifest.targetVersion());
                    return use(c, endpoint -> ZoneUiRuntime.submit(endpoint, scoped));
                } catch (IllegalArgumentException invalid) {
                    c.getSource().sendFailure(NexusScreen.literal(invalid.getMessage()));
                    return 0;
                }
            }
        }
        return use(c, endpoint -> ZoneUiRuntime.submit(endpoint, action));
    }

    private static int query(CommandContext<CommandSourceStack> c, boolean details) {
        return use(c, endpoint -> ZonePanelService.status(Minecraft.getInstance().gameDirectory.toPath(),
            endpoint, details, (key, args) -> NexusScreen.text(key, args).getString()));
    }

    private static int use(CommandContext<CommandSourceStack> c,
                           Function<ZoneUiRuntime.Endpoint, CompletableFuture<String>> operation) {
        var source = c.getSource();
        if (!source.getLevel().dimension().equals(Level.OVERWORLD)) {
            source.sendFailure(NexusScreen.text("epoch_nexus.gui.overworld"));
            return 0;
        }
        var client = Minecraft.getInstance();
        var player = source.getEntity().getUUID();
        if (!Features.PANEL && ZoneLocalSession.main() == null && !ZoneUiRuntime.managesAsPeer()) {
            // Without a panel, fully specified commands must be able to start the same local session.
            client.execute(() -> {
                if (client.getSingleplayerServer() != source.getServer() || client.player == null
                        || !client.player.getUUID().equals(player)) return;
                ZoneLocalSession.startMain();
                submit(client, player, operation);
            });
        } else submit(client, player, operation);
        return 1;
    }

    private static void submit(Minecraft client, java.util.UUID player,
                              Function<ZoneUiRuntime.Endpoint, CompletableFuture<String>> operation) {
        var endpoint = ZoneUiRuntime.Endpoint.capture(client.gameDirectory.toPath(), player);
        operation.apply(endpoint).whenComplete((message, error) -> client.execute(() -> {
            if (client.player == null || endpoint.peer() == null && !client.player.getUUID().equals(endpoint.player())
                || !endpoint.session().equals(com.nobodiiiii.nexus.bridge.AutoRuntime.activeSessionId())) return;
            String detail = error == null ? message : (error.getCause() == null ? error : error.getCause()).getMessage();
            client.player.displayClientMessage(NexusScreen.literal(detail == null ? "" : detail), false);
        }));
    }
}
