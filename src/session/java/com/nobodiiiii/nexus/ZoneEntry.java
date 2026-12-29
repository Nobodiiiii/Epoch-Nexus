package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.AutoRuntime;

/** One admission per existing native world. The player and control channels
 * must log in normally before the server can finish the mount handshake. */
final class ZoneEntry {
    private ZoneEntry() {}
    private record Pending(Object server, String version) {}
    private static volatile Pending pending;

    static void open(Object server, BlockBoxManifest manifest) {
        if (manifest==null || manifest.state()==BlockBoxManifest.State.ARCHIVED
                || manifest.bounds().empty() && !manifest.needsCellMount()) return;
        var peer=AutoRuntime.remote();
        if (peer==null ? ZoneLocalSession.waitForZones() : peer.settings().has("waitForZones"))
            pending=new Pending(server,manifest.targetVersion());
    }

    static boolean waiting(Object server) {
        var entry=pending;
        return entry!=null && entry.server==server;
    }

    static boolean waiting() { return pending!=null; }

    static String version() {
        var entry=pending;
        return entry==null ? "" : entry.version;
    }

    static String issue() {
        var host=ZoneLocalSession.main();
        return host==null ? ZoneLocalSession.issue() : host.error();
    }

    static void advance(Object server,BlockBoxManifest manifest,boolean live) {
        if (!waiting(server)) return;
        if (manifest.state()!=BlockBoxManifest.State.ARCHIVED) {
            if (!live || !ZoneLocalSession.canStartCrossing() || !ZoneLocalSession.interactions()) return;
            var session=ZoneLocalSession.state();
            var current=session==null ? null : session.current();
            if (current==null || current.layoutRevision()!=manifest.layoutRevision()
                    || current.regionRevision()!=manifest.geometryRevision()) return;
        }
        pending=null;
    }

    static void close(Object server) {
        if (waiting(server)) pending=null;
    }
}
