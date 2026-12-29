package com.nobodiiiii.nexus;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;

final class LegacyCommand extends CommandBase {
    @Override public String getCommandName() { return ModIdentity.ID; }
    @Override public String getCommandUsage(ICommandSender sender) { return LegacyCommands.USAGE; }
    @Override public int getRequiredPermissionLevel() { return 0; }
    @Override public void processCommand(ICommandSender sender, String[] args) {
        LegacyRuntime runtime = LegacyRuntime.current;
        runtime.execute(() -> LegacyCommands.execute(runtime, args));
    }
}
