package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall;
import com.nobodiiiii.nexus.bridge.PortableItem;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Each native registry writes real capability replies. Every other registry must
 * recover the same unit via both its machine interface and its inventory codec. */
final class NativeItemFixture {
    private NativeItemFixture() {}

    interface Adapter<T> {
        Resource capture(T value);
        T machine(Resource resource);
        T inventory(PortableItem input) throws Exception;
        boolean sealed(T stack);
    }

    static <T> void exchange(String version,Adapter<T> adapter,T wool,T egg,T sword,T extra) throws Exception {
        List<Resource> local=new ArrayList<>();
        local.add(adapter.capture(wool));
        local.add(adapter.capture(egg));
        local.add(adapter.capture(sword));
        if (extra!=null) local.add(adapter.capture(extra));
        if (!local.get(0).id().equals("minecraft:red_wool") || local.get(0).amount()!=4
                || !local.get(1).id().equals("minecraft:egg") || local.get(1).item().limit()!=16
                || !local.get(2).id().equals("minecraft:diamond_sword") || local.get(2).item().limit()!=1
                || local.get(2).item().identity().payload().compound("tag").integer("Damage",-1)!=23)
            throw new AssertionError("Wrong native item baseline: "+local);
        for (Resource sample : local) check(adapter,version,sample,false);
        String output=System.getProperty("nexus.audit.writeTerrain");
        if (output!=null) try (DataOutputStream out=new DataOutputStream(Files.newOutputStream(Paths.get(output+".items")))) {
            out.writeUTF(version);
            out.writeInt(local.size());
            for (Resource sample : local) {
                byte[] reply=new PortCall.Reply(1,PortCall.Result.resource(sample)).encode();
                out.writeInt(reply.length);
                out.write(reply);
            }
        }
        String inputs=System.getProperty("nexus.audit.readTerrain");
        if (inputs==null) return;
        for (String peer : inputs.split(File.pathSeparator)) {
            try (DataInputStream in=new DataInputStream(Files.newInputStream(Paths.get(peer+".items")))) {
                String source=in.readUTF();
                int count=in.readInt();
                if (count!=("1.21.1".equals(source)||"1.20.1".equals(source) ? 4 : 3))
                    throw new AssertionError("Missing source samples: "+source);
                for (int i=0;i<count;i++) {
                    int size=in.readInt();
                    if (size<1 || size>65536) throw new IOException("Invalid item fixture size");
                    byte[] packet=new byte[size];
                    in.readFully(packet);
                    Resource resource=PortCall.Reply.read(packet).result().resource();
                    if (i<3 && !local.get(i).sameIdentity(resource))
                        throw new AssertionError(source+" and "+version+" disagree: "+resource+" / "+local.get(i));
                    boolean sealed=i==3 && !("1.20.1".equals(source) && "1.21.1".equals(version));
                    check(adapter,version,resource,sealed);
                }
                if (in.read()!=-1) throw new IOException("Trailing item samples");
                System.out.println("PASS native item views "+source+" -> "+version+" ("+count+" samples)");
            }
        }
    }

    private static <T> void check(Adapter<T> adapter,String version,Resource resource,boolean sealed) throws Exception {
        PortableItem unit=resource.item();
        PortableItem portable=new PortableItem(unit.identity(),(int)resource.amount(),7,unit.icon(),unit.limit());
        for (T stack : Arrays.asList(adapter.machine(resource),adapter.inventory(portable))) {
            Resource returned=adapter.capture(stack);
            if (!resource.sameIdentity(returned) || resource.amount()!=returned.amount()
                    || unit.limit()!=returned.item().limit() || adapter.sealed(stack)!=sealed)
                throw new AssertionError(version+" expected "+(sealed ? "sealed " : "native ")+resource+", got "+returned);
        }
    }
}
