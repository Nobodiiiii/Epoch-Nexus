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
import java.util.stream.Collectors;

final class ZoneCommands {
    private ZoneCommands() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = dispatcher.register(Commands.literal(ModIdentity.ID).requires(ZoneCommands::localOwner)
            .executes(c -> open(NexusScreen.Tab.GRID))
            .then(Commands.literal("status").executes(c -> query(c, true)))
            .then(Commands.literal("gui").executes(c -> open(NexusScreen.Tab.GRID)))
            .then(Commands.literal("instances").executes(c -> open(NexusScreen.Tab.INSTANCES)))
            .then(Commands.literal("stored").executes(c -> open(NexusScreen.Tab.STORED)))
            .then(Commands.literal("zone")
                .then(Commands.literal("box").executes(c -> query(c, true)).then(boxCoordinates(0)))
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

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, Integer> boxCoordinates(int index) {
        String name = BOX_COORDINATES[index];
        int cap = ChunkKey.LIMIT * 16;
        var arg = Commands.argument(name, name.startsWith("y") ? IntegerArgumentType.integer(ZoneBounds.MIN_BOX_Y, ZoneBounds.MAX_BOX_Y - 1)
            : IntegerArgumentType.integer(-cap, cap - 1));
        return index + 1 < BOX_COORDINATES.length ? arg.then(boxCoordinates(index + 1))
            : arg.then(Commands.argument("target", StringArgumentType.string()).executes(c -> {
                int[] a = new int[6];
                for (int i = 0; i < a.length; i++) a[i] = IntegerArgumentType.getInteger(c, BOX_COORDINATES[i]);
                try {
                    var bounds = ZoneBounds.blockBox(a[0], a[1], a[2], a[3], a[4], a[5]);
                    return run(c, ZonePanelState.Action.createBox(StringArgumentType.getString(c, "target"), bounds));
                } catch (IllegalArgumentException invalid) {
                    c.getSource().sendFailure(NexusScreen.literal(invalid.getMessage()));
                    return 0;
                }
            }));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> add(String name) {
        return Commands.literal(name).executes(c -> open(NexusScreen.Tab.GRID))
            .then(Commands.argument("target", StringArgumentType.string())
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

    private static int open(NexusScreen.Tab tab) {
        Minecraft.getInstance().execute(() -> NexusScreen.open(tab));
        return 1;
    }

    private static int run(CommandContext<CommandSourceStack> c, ZonePanelState.Action action) {
        var host = ZoneLocalSession.main();
        if (action.name().equals("createBox") && host == null && !ZoneUiRuntime.managesBoxAsPeer()) {
            var client = Minecraft.getInstance();
            client.execute(() -> NexusScreen.open(action.bounds()));
            return 1;
        }
        if (action.name().equals("create") && (host == null || !host.online())) return open(NexusScreen.Tab.GRID);
        return use(c, endpoint -> ZoneUiRuntime.submit(endpoint, action));
    }

    private static int query(CommandContext<CommandSourceStack> c, boolean details) {
        return use(c, endpoint -> CompletableFuture.supplyAsync(() -> {
            try {
                var view = ZoneUiRuntime.view(Minecraft.getInstance().gameDirectory.toPath(), endpoint);
                if (view.box() != null) {
                    var parts = view.box().bounds().parts();
                    String region = parts.stream().map(b -> b.isChunkPart()
                        ? NexusScreen.text("epoch_nexus.gui.coordinates", b.minChunkX, b.minChunkZ).getString()
                        : NexusScreen.text("epoch_nexus.tuner.area", b.minX, b.minY, b.minZ, b.maxX - 1, b.maxY - 1, b.maxZ - 1).getString())
                        .collect(Collectors.joining("\n"));
                    return NexusScreen.text("epoch_nexus.gui.parts", parts.size()).getString() + "\n" + region + " · "
                        + NexusScreen.text("epoch_nexus.gui.box_phase." + view.box().phase()).getString() + " · " + view.boundTarget()
                        + (details && !view.problem().isBlank() ? "\n" + view.problem() : "");
                }
                String columns = view.columns().stream().map(chunk -> "(" + chunk.x + ", " + chunk.z + ")")
                    .sorted().collect(Collectors.joining(", "));
                String label = view.targets().stream().filter(target -> target.id().equals(view.boundTarget()))
                    .map(ZonePanelState.Target::label).findFirst().orElse(view.boundTarget());
                String result = columns.isEmpty() ? NexusScreen.text("epoch_nexus.gui.no_zones").getString() : label + " · " + columns;
                return details ? result + "\n" + NexusScreen.text("epoch_nexus.gui.transport." + view.transport()).getString()
                    + (view.problem().isBlank() ? "" : "\n" + view.problem()) : result;
            } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }));
    }

    private static int use(CommandContext<CommandSourceStack> c,
                           Function<ZoneUiRuntime.Endpoint, CompletableFuture<String>> operation) {
        var source = c.getSource();
        if (!source.getLevel().dimension().equals(Level.OVERWORLD)) {
            source.sendFailure(NexusScreen.text("epoch_nexus.gui.overworld"));
            return 0;
        }
        var client = Minecraft.getInstance();
        var endpoint = ZoneUiRuntime.Endpoint.capture(client.gameDirectory.toPath(), source.getEntity().getUUID());
        operation.apply(endpoint).whenComplete((message, error) -> client.execute(() -> {
            if (client.player == null || endpoint.peer() == null && !client.player.getUUID().equals(endpoint.player())
                || !endpoint.session().equals(com.nobodiiiii.nexus.bridge.AutoRuntime.activeSessionId())) return;
            String detail = error == null ? message : (error.getCause() == null ? error : error.getCause()).getMessage();
            client.player.displayClientMessage(NexusScreen.literal(detail == null ? "" : detail), false);
        }));
        return 1;
    }
}
