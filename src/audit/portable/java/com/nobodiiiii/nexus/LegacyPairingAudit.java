package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import java.lang.reflect.Proxy;
import java.nio.file.Files;

/** The game-side operations are fixtures. The relay, sessions, owner transitions and files are real. */
public final class LegacyPairingAudit {
    public static void main(String[] args) throws Exception {
        var home = Files.createTempDirectory("nexus-pairing").toRealPath();
        try {
            var source = GameVersion.COLOR;
            var bridge = new BridgeFiles(home.resolve(source.id()),source.id());
            ZoneLocalSession.install((SessionPlatform)Proxy.newProxyInstance(LegacyPairingAudit.class.getClassLoader(),
                new Class<?>[]{SessionPlatform.class},(self,method,values) -> switch (method.getName()) {
                    case "bridge" -> bridge;
                    case "version" -> source.id();
                    case "loader" -> "Forge";
                    case "detach" -> null;
                    case "translate" -> values[0];
                    default -> throw new AssertionError("Unexpected native dependency "+method);
                }));
            for (String version : GameVersion.targets(source.id())) CoordinatorScenario.checkPair(version);
        } finally { TestFiles.deleteTree(home); }
    }
}
