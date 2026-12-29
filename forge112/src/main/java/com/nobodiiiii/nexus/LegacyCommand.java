package com.nobodiiiii.nexus;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;

final class LegacyCommand extends CommandBase {
    @Override public String getName() { return ModIdentity.ID; }
    @Override public String getUsage(ICommandSender sender) { return LegacyCommands.USAGE; }
    @Override public int getRequiredPermissionLevel() { return 0; }
    @Override public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        LegacyRuntime runtime = LegacyRuntime.current;
        runtime.execute(() -> LegacyCommands.execute(runtime, args));
    }
}
