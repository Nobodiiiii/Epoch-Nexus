package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneUse.*;
import com.google.gson.JsonParser;
import java.util.UUID;

/** The remote native game validates the same ray, focused edge and geometric intent regardless of mappings. */
public final class ZoneUseTest {
    public static void main(String[] args) {
        Point start = new Point(-2.5, 65, 0.5);
        Point eye = new Point(-2.5, 66.6, 0.5);
        Point east = ZoneUse.direction(-90, 0);
        Ray ray = new Ray(start, eye, east, -90, 0, 4.5, 3, 3.5);
        long support = ZoneCells.pack(1, 66, 0);
        Placement place = new Placement(support, Face.WEST, false,
            new Point(1, 66.6, .5), 11, 3);
        ZonePlayGate.Edge edge = new ZonePlayGate.Edge(4, 72);
        var data = new JsonParser().parse(ray.request(4, 1, edge, false, true, place).toString()).getAsJsonObject();
        check(ray.equals(Ray.read(data)) && ZoneUse.edge(data).equals(edge));
        check(Placement.read(data.getAsJsonObject("placement")).equals(place) && !place.json().has("destination"));
        check(ray.aimsAt(place.hit()) && !ray.aimsAt(new Point(2, 66.6, .5)));
        check(!ray.aimsAt(new Point(-3, 66.6, .5)) && !ray.aimsAt(new Point(1, 65.6, .5)));
        check(ray.reaches(ZoneBounds.blockBox(0, 65, 0, 4, 70, 4), false));
        check(!ray.reaches(ZoneBounds.blockBox(2, 65, 0, 4, 70, 4), false));
        check(ZoneUse.edge(ZoneUse.inventory(4, 0, edge)).equals(edge));
        rejected(() -> new Ray(start, eye, east, 90, 0, 5, 4, 6));
        rejected(() -> new Ray(start, eye, east, -90, 0, 7, 4, 6));
        rejected(() -> new Ray(start, eye, east, -90, 0, 6, 4, Double.NaN));
        rejected(() -> new Point(0, Double.POSITIVE_INFINITY, 0));
        rejected(() -> new Placement(support, Face.WEST, true, place.hit(), -1, 0));
        rejected(() -> new Placement(support, Face.WEST, true, eye, 0, 0));
        rejected(() -> new Placement(support, Face.WEST, true, place.hit(), 0, 512));
        var column = ZoneBounds.fullColumn(new ChunkKey(-1, 3), -64, 320).identified(UUID.randomUUID(), true);
        int pairs = 0;
        for (String host : GameVersion.ACTIVE) {
            if (!GameVersion.runnable(host)) continue;
            for (String peer : GameVersion.targets(host)) {
                var common = GameVersion.sharedHeight(host, peer);
                var owner = GameVersion.height(peer);
                var adjusted = column.forNativePair(host, peer);
                check(!host.equals(peer) && GameVersion.runnable(peer) && adjusted.isChunkPart()
                    && column.partId().equals(adjusted.partId()) && owner.minY() == adjusted.minY && owner.maxY() == adjusted.maxY);
                if (GameVersion.height(host).minY() == 0) {
                    rejected(() -> ZoneBounds.blockBox(0, -1, 0, 1, 63, 1).forNativePair(host, peer));
                    rejected(() -> ZoneBounds.blockBox(0, 64, 0, 1, 256, 1).forNativePair(host, peer));
                } else if (common.minY() == 0) {
                    var lower = ZoneBounds.blockBox(0,-1,0,1,63,1).forNativePair(host,peer);
                    var upper = ZoneBounds.blockBox(0,64,0,1,256,1).forNativePair(host,peer);
                    check(lower.minY == 0 && lower.requestedFloor() == -1 && upper.maxY == 256 && upper.requestedCeiling() == 257);
                    rejected(() -> ZoneBounds.blockBox(0,-16,0,1,-1,1).forNativePair(host,peer));
                }
                pairs++;
            }
        }
        long versions = GameVersion.ACTIVE.stream().filter(GameVersion::runnable).count();
        check(pairs == versions * (versions - 1));
        System.out.println("PASS interaction aim, placement, wrong side, physical edge and " + pairs + " host/guest build heights");
    }

    private static void rejected(Runnable invalid) {
        try { invalid.run(); throw new AssertionError("Invalid interaction accepted"); }
        catch (IllegalArgumentException expected) {}
    }
    private static void check(boolean value) { if (!value) throw new AssertionError("Interaction invariant"); }
}
