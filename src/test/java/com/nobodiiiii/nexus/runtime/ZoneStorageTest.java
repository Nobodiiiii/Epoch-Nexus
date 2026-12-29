package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.util.UUID;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

public final class ZoneStorageTest {
    public static void main(String[] args) throws Exception {
        for (var version : GameVersion.CODECS) {
            boolean modern = version.equals("1.18.2") || version.equals("1.20.1") || version.equals("1.21.1");
            boolean live = modern || version.equals("1.16.5") || version.equals("1.7.10") || version.equals("1.12.2");
            check(GameVersion.runnable(version) == live, "codec support is not runtime admission");
            var height = GameVersion.height(version);
            check(height.includes(modern ? -4 : 0) && !height.includes(modern ? 20 : 16), "section height");
            if (live) {
                new LoopbackHub.Instance("peer", version, "Fixture", LoopbackHub.Status.MENU);
                int dataVersion = switch (version) { case "1.7.10" -> 0; case "1.12.2" -> 1343; case "1.16.5" -> 2586; case "1.18.2" -> 2975; case "1.20.1" -> 3465; case "1.21.1" -> 3955; default -> throw new AssertionError(version); };
                check(GameVersion.require(version).dataVersion() == dataVersion, "save data version");
                check(GameVersion.supports(version, GameVersion.Feature.COLUMNS) == modern, "old heights need native boxes");
            }
            else {
                try { new LoopbackHub.Instance("peer",version,"Fixture", LoopbackHub.Status.MENU); throw new AssertionError(); }
                catch (IllegalArgumentException expected) {}
            }
        }
        check(GameVersion.loaders("1.21.1").equals(java.util.List.of("NeoForge")), "1.21.1 loader");
        try {
            new LoopbackHub.Instance("peer","1.21.1","Fixture", LoopbackHub.Status.MENU, "Forge");
            throw new AssertionError("Wrong loader accepted");
        } catch (IllegalArgumentException expected) {}
        check(!GameVersion.runnable(null) && !GameVersion.runnable("next"), "unknown adapter");
        try (var fixture = new ZonePreparedHandoffTest.Fixture()) {
            var box = new BlockBoxManifest(fixture.zone, ZoneBounds.nativeColumn(new ChunkKey(0,0), "1.18.2", fixture.zone),
                "A", "B", "1.18.2", BlockBoxManifest.State.ACTIVE, 1, 2);
            box.save(fixture.root);
            var columns = new ZoneStorage.Columns(fixture.service, "A", fixture.session);
            var nativeBox = new ZoneStorage.Native(fixture.root, "A", fixture.session, box);
            for (ZoneStorage store : new ZoneStorage[]{columns,nativeBox}) {
                var regions = store.regions();
                check(regions.size() == 1, "one active region");
                var region = regions.get(0);
                check(region.id().equals(fixture.zone) && region.scope().equals(fixture.scope)
                    && region.target().equals("B") && region.version().equals("1.18.2") && region.epoch() == 2,
                    "same region identity");
                check(region.bounds().kind() == store.kind() && region.bounds().ownsBlock(15,319,15)
                    && !region.bounds().ownsBlock(16,319,15), "same spatial ownership");
                check(store.epoch("A","main","ACTIVE") == 2 && store.epoch("B",fixture.scope,"ACTIVE") == 2, "both live scopes");
                try { store.epoch("B","main","ACTIVE"); throw new AssertionError("wrong owner"); }
                catch (IOException expected) {}
                try { store.epoch("A","main","UNLOCKING"); throw new AssertionError("wrong phase"); }
                catch (IOException expected) {}
                var driver = store.player(fixture.player);
                var main = new ZonePlayerHandoff.Endpoint(ZoneProtocol.MAIN, 2, fixture.main);
                driver.start(main, fixture.state, fixture.safe);
                store.bind(driver, fixture.scope);
                check(driver.authority().scope.equals(ZoneProtocol.MAIN), "main writer");
                var here = objectOf("chunkX",0,"chunkZ",0);
                check(ZonePanelState.peerAction(region.bounds(),"unlock",here) == (store == columns), "release current column only");
                check(!ZonePanelState.peerAction(region.bounds(),"unlock",objectOf("chunkX",2,"chunkZ",0))
                    && !ZonePanelState.peerAction(region.bounds(),"create",here)
                    && !ZonePanelState.peerAction(region.bounds(),"border",objectOf("target","C"))
                    && ZonePanelState.peerAction(region.bounds(),"border",objectOf("mode","off")), "peer scope restrictions");
            }
            var archived = new ZoneStorage.Native(fixture.root, "A", UUID.randomUUID(), null);
            check(archived.regions().isEmpty() && archived.kind() == ZoneBounds.Kind.BLOCK_BOX, "keep native save backend");
            try { archived.player(fixture.player); throw new AssertionError("archived writer"); }
            catch (IOException expected) {}
        }
        System.out.println("PASS column and native zone storage contracts, version capabilities and peer controls");
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
