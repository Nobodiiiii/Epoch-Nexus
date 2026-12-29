package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Before discovery the player chooses an environment. Once listed, each button selects exactly one instance. */
record InventoryTarget(String version, String loader, String instance, String caption) {
    boolean matches(LoopbackHub.Instance peer) {
        return peer.status() == LoopbackHub.Status.MENU && peer.version().equals(version)
            && (loader.isEmpty() || peer.loader().equals(loader))
            && (instance.isEmpty() || peer.id().equals(instance));
    }

    static List<InventoryTarget> choices(String local, List<LoopbackHub.Instance> peers) {
        var choices = new ArrayList<InventoryTarget>();
        var environments = new ArrayList<InventoryTarget>();
        var versions = new java.util.LinkedHashSet<>(GameVersion.targets(local));
        for (var peer : peers) {
            if (!peer.version().equals(local) && GameVersion.active(peer.version(),peer.loader()))
                versions.add(peer.version());
        }
        for (String version : versions) {
            for (String loader : GameVersion.loaders(version)) {
                var caption = GameVersion.display(version, loader);
                var environment = new InventoryTarget(version, loader, "", caption);
                if (GameVersion.ACTIVE.contains(version) && loader.equals(GameVersion.loaders(version).get(0)))
                    environments.add(environment);
                var ready = peers.stream().filter(environment::matches).sorted(Comparator.comparing(LoopbackHub.Instance::id)).toList();
                for (int i = 0; i < ready.size(); i++) {
                    var label = ready.size() == 1 ? caption : caption + " #" + (i + 1);
                    choices.add(new InventoryTarget(version, loader, ready.get(i).id(), label));
                }
            }
        }
        return List.copyOf(choices.isEmpty() ? environments : choices);
    }
}
