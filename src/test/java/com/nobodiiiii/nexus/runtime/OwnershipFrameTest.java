package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.*;
import java.util.Arrays;
import java.util.UUID;

public final class OwnershipFrameTest {
    public static void main(String[] args) throws Exception {
        var pages = new ZoneCells.Builder();
        for (int cx=-4; cx<4; cx++) for (int cz=-4; cz<4; cz++) for (int y=-64; y<320; y+=16)
            for (int i=0; i<256; i++) pages.set(ZoneCells.pack(16*cx+(i&15),y,16*cz+(i>>4)),true);
        var all = pages.build();
        var manifest = new BlockBoxManifest(UUID.randomUUID(), ZoneBounds.emptyBox(0,65,0),
            "host","guest","1.20.1",BlockBoxManifest.State.ACTIVE,1,1).placed(all);
        var state = new BoxWire.State(42,true,true,all);
        var raw = BoxWire.encode(manifest,state);
        check(raw.length > ZoneBoxLink.MAX_PACKET && raw.length <= ZoneBoxLink.MAX_MESSAGE);
        var bytes = new ByteArrayOutputStream();
        var output = new DataOutputStream(bytes);
        ZoneBoxLink.writeMessage(output,raw);
        var heartbeat = BoxWire.encode(manifest,new BoxWire.State(42,true,true,ZoneCells.EMPTY,true));
        check(heartbeat.length < 64);
        ZoneBoxLink.writeMessage(output,heartbeat);
        byte[] packet = bytes.toByteArray();
        var input = new DataInputStream(new ByteArrayInputStream(packet));
        check(state.equals(BoxWire.decode(manifest,ZoneBoxLink.readMessage(input))));
        check(Arrays.equals(heartbeat,ZoneBoxLink.readMessage(input)) && input.read() == -1);
        reject(Arrays.copyOf(packet,raw.length));
        packet[ZoneBoxLink.MAX_PACKET+4] ^= 1;
        reject(packet);
        reject(new byte[]{-128,0,0,0});
        check(all.size() == 393216);
        System.out.println("PASS " + all.sections().size() + " mixed custody pages, " + raw.length
            + " bytes in two frames, " + heartbeat.length + " byte heartbeat and truncated message rejection");
    }
    static void reject(byte[] packet) {
        try { ZoneBoxLink.readMessage(new DataInputStream(new ByteArrayInputStream(packet))); throw new AssertionError(); }
        catch (IOException expected) { /* cannot publish a partial receipt */ }
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
