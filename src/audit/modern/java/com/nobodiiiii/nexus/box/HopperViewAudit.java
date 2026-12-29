package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import net.minecraft.world.item.ItemStack;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Two independent native registries, a real Forge hopper callback and a single writable
 * slot on a public handler. No client, game server, chunk or save is started. */
public final class HopperViewAudit implements WorldResources.Host, CapabilitySession.Host, CapabilitySession.Access,
        VirtualPorts.Lease, AutoCloseable {
    static final long POS=ZoneCells.pack(1,65,1);
    private static final BlockBoxManifest AREA=new BlockBoxManifest(new UUID(100,200),
        ZoneBounds.emptyBox(0,64,0).withCells(ZoneCells.EMPTY.with(POS,true)),
        "main","peer","1.21.1",BlockBoxManifest.State.ACTIVE,1,1);
    private static final InetAddress LOCAL=InetAddress.getLoopbackAddress();
    static final String ICON="1.21.1-"+"c".repeat(64);
    enum Scenario { PUSH, PULL, TOP_UP, MERGE, FULL, EMPTY }

    record Sample(String id,String data,int limit,boolean foreign) {
        PortableItem unit() { return new PortableItem(new ItemIdentity(id,data),1,null,ICON,limit); }
        ItemStack stack(int count,boolean sealed) throws Exception {
            if (count==0) return ItemStack.EMPTY;
            var stack=ItemResources.stack(Resource.item(unit(),count));
            stack.setCount(count);
            verify(stack,count,sealed);
            return stack;
        }
        void verify(ItemStack stack,int count,boolean sealed) {
            check(stack.getCount()==count,"Wrong count for "+id);
            if (count==0) return;
            var resource=ItemResources.capture(stack);
            check(stack.is(Nexus.UNAVAILABLE_ITEM.get())==sealed && resource.item().identity().equals(unit().identity())
                && resource.amount()==count && stack.getMaxStackSize()==limit,"Lost item data or limit for "+id);
            if (sealed) check(!resource.item().icon().isEmpty(),"Missing sealed appearance for "+id);
        }
    }
    interface Storage {
        void setStackInSlot(int slot,ItemStack stack);
        ItemStack getStackInSlot(int slot);
        int getSlots();
    }
    interface Step {
        void move(HopperViewAudit exchange,Sample item,Scenario scenario,boolean insert,boolean accept) throws Exception;
    }

    private final boolean owner;
    private final OperationBook receipts;
    final CapabilitySession session;
    private final PortGenerations devices=new PortGenerations();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Storage storage;
    private Thread server;
    private boolean nativeCall;
    private int writes;
    long token;

    private HopperViewAudit(Storage storage,ZoneBoxLink methods,ZoneBoxLink mount) throws Exception {
        this.storage=storage;
        owner=storage!=null;
        receipts=new OperationBook(AREA,owner);
        receipts.connect(mount.control());
        session=worker.submit(() -> {
            server=Thread.currentThread();
            return new CapabilitySession(this,this,methods.window(),Nexus.VERSION,owner ? "1.20.1" : "1.21.1",receipts);
        }).get(5,TimeUnit.SECONDS);
    }
    public void close() { worker.shutdownNow(); }
    public boolean machineTick() { return true; }
    public boolean active() { return true; }
    public boolean writable() { return true; }
    public long position() { return POS; }
    public boolean exposes(int face,int bit) { return bit==1 && (face==0 || face==3); }
    public BoxWire.Stock stock(Kind kind,int face) { throw new AssertionError("Unexpected stock preview"); }
    public void pull(int face,Resource sample) { throw new AssertionError("Unexpected pull"); }
    public void changed(BoundaryBufferState out,BoundaryBufferState in,int[] routes,long[] expiry) {
        throw new AssertionError("Unexpected local custody");
    }
    public String instance() { return owner ? "peer" : "main"; }
    public ResourceScope manifest() { return AREA; }
    public boolean special() { return owner; }
    public boolean owns(long pos) { return owner==(pos==POS); }
    public long gameTime() { return 200; }
    public BlockBoxAutomation.Proxy proxyAt(long position) { throw new AssertionError(); }
    public BoxWire.Stock inspect(BoxWire.Stock query) { throw new AssertionError(); }
    public boolean wake(Runnable task) { worker.execute(task); return true; }
    public boolean ready() { return Thread.currentThread()==server; }
    public boolean bound(long pos) { return pos==POS; }
    public PortGenerations generations() { return devices; }
    public CapabilitySession.Access access(long pos) { return owner && pos==POS ? this : null; }
    public boolean represents(Resource value) { return NativeMethods.represents(value); }
    public int stackLimit(Resource value) { return NativeMethods.stackLimit(value); }
    public void nativeScope(boolean enter) {
        check(nativeCall!=enter && ready(),"Nested or off-thread method");
        nativeCall=enter;
    }
    public Object provider() { return storage; }
    public int ports() { return 1<<3 | 1<<12; }
    public Result invoke(Query query) {
        if (!owner) return session.call(POS,token,query);
        check(nativeCall && ready(),"Storage outside owning thread");
        if (query.writes()) writes++;
        return NativeMethods.dispatch(storage,query);
    }

    static void check(boolean ok,String reason) { if (!ok) throw new AssertionError(reason); }

    private void exercise(DataInputStream input,DataOutputStream output,List<Sample> samples,Step hopper) throws Exception {
        int serial=0;
        for (Sample sample : samples) for (Scenario scenario : Scenario.values()) {
            if (sample.limit()==1 && (scenario==Scenario.TOP_UP || scenario==Scenario.MERGE)) continue;
            boolean insert=scenario==Scenario.PUSH || scenario==Scenario.TOP_UP || scenario==Scenario.FULL;
            boolean accept=scenario!=Scenario.FULL && scenario!=Scenario.EMPTY;
            int before=switch (scenario) {
                case PUSH, EMPTY -> 0;
                case TOP_UP -> 2;
                case PULL, MERGE -> Math.min(3,sample.limit());
                case FULL -> sample.limit();
            };
            if (owner) {
                worker.submit(() -> {
                    writes=0;
                    storage.setStackInSlot(0,sample.stack(before,false));
                    return null;
                }).get(5,TimeUnit.SECONDS);
                output.writeInt(serial);
                check(input.readInt()==serial,"Hopper out of sequence");
                worker.submit(() -> {
                    int delta=accept ? insert ? 1 : -1 : 0;
                    sample.verify(storage.getStackInSlot(0),before+delta,false);
                    for (int slot=1;slot<storage.getSlots();slot++)
                        check(storage.getStackInSlot(slot).isEmpty(),"Moved into a rejected slot");
                    check(writes==(accept ? 1 : 0) && !nativeCall,"Unexpected write count "+writes+" for "+sample.id());
                }).get(5,TimeUnit.SECONDS);
            } else {
                check(input.readInt()==serial,"Owner out of sequence");
                // Separate simulated ticks even after cold class loading exceeds the window budget.
                TimeUnit.MILLISECONDS.sleep(60);
                worker.submit(() -> { hopper.move(this,sample,scenario,insert,accept); return null; }).get(10,TimeUnit.SECONDS);
                output.writeInt(serial);
            }
            serial++;
        }
        if (owner) output.writeInt(serial);
        else check(input.readInt()==serial,"Owner did not finish");
        check(receipts.idle(),"Unsettled native operation");
        if (!owner) System.out.println("PASS 1.20.1 Forge hopper callback ↔ 1.21.1 NeoForge item handler, "+serial
            +" native, sealed, partial, full and empty cases. One owner write per success.");
    }

    static void peer(int port,Storage storage,List<Sample> samples) throws Exception {
        check(Nexus.VERSION.equals("1.21.1"),"Expected the component item registry");
        var instance=new LoopbackHub.Instance("peer",Nexus.VERSION,"item audit",LoopbackHub.Status.MENU);
        var proof=LoopbackHub.secret();
        LoopbackHub.discover(instance,proof);
        try (var signal=new Socket(LOCAL,port)) {
            signal.setSoTimeout(30000);
            var input=new DataInputStream(signal.getInputStream());
            check(input.readBoolean(),"Missing approval");
            var grant=LoopbackHub.discover(instance,proof);
            try (var methods=LoopbackHub.openCapabilities(grant); var mount=LoopbackHub.openMount(grant);
                 var world=new HopperViewAudit(storage,methods,mount)) {
                var output=new DataOutputStream(signal.getOutputStream());
                for (var item : samples) {
                    output.writeUTF(item.id());
                    output.writeUTF(item.data());
                    output.writeInt(item.limit());
                    output.writeBoolean(item.foreign());
                }
                world.exercise(input,output,samples,null);
            }
        }
    }

    static void caller(Path classpath,Path java,Step hopper) throws Exception {
        try (var reservation=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort",Integer.toString(reservation.getLocalPort()));
        }
        try (var hub=new LoopbackHub(Nexus.VERSION,UUID.randomUUID().toString(),(lease,op,data,id) -> {
                    throw new AssertionError("Unexpected RPC");
                }); var listener=new ServerSocket(0,1,LOCAL)) {
            listener.setSoTimeout(60000);
            var methods=new CompletableFuture<ZoneBoxLink>();
            var mount=new CompletableFuture<ZoneBoxLink>();
            hub.capabilities((lease,link) -> methods.complete(link));
            hub.mount((lease,link) -> mount.complete(link));
            var command=new ProcessBuilder(java.toString(),
                "-ea","-Djava.awt.headless=true","-Dfile.encoding=UTF-8","-Dnexus.hubPort="+LoopbackHub.port(),
                "-cp",Files.readString(classpath).strip(),"com.nobodiiiii.nexus.box.HopperOwner",Integer.toString(listener.getLocalPort()));
            var child=command.inheritIO().directory(Files.createDirectories(Path.of("hopper-owner")).toFile()).start();
            try (var signal=listener.accept()) {
                signal.setSoTimeout(30000);
                hub.approve("peer",AtomicFiles.objectOf("boxNative","fixture","scope",ZoneProtocol.scope(AREA.zoneId()),
                    "boxWire",ZoneBoxLink.VERSION));
                var output=new DataOutputStream(signal.getOutputStream());
                output.writeBoolean(true);
                try (var lane=methods.get(5,TimeUnit.SECONDS); var control=mount.get(5,TimeUnit.SECONDS);
                     var world=new HopperViewAudit(null,lane,control)) {
                    var input=new DataInputStream(signal.getInputStream());
                    var samples=new java.util.ArrayList<Sample>();
                    for (int i=0;i<5;i++) samples.add(new Sample(input.readUTF(),input.readUTF(),input.readInt(),input.readBoolean()));
                    check(samples.stream().filter(Sample::foreign).count()==4 && samples.get(3).limit()==16
                        && !samples.get(3).data().isEmpty() && samples.get(4).limit()==1,"Insufficient native sample coverage");
                    world.exercise(input,output,samples,hopper);
                    check(child.waitFor(15,TimeUnit.SECONDS) && child.exitValue()==0,"Owner audit failed");
                }
            } finally { if (child.isAlive()) child.destroyForcibly().waitFor(); }
        }
    }
}
