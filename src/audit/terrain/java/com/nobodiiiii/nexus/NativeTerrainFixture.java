package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.*;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** Real native getters on a cold level. No server, renderer or network connection is started. */
final class NativeTerrainFixture implements AutoCloseable {
    final ZoneWorld state;
    final Object world;
    private final Field active = field(ZoneWorld.class,"active");
    private final ZoneBoxLink link;
    private final BlockBoxManifest initial;
    private ZoneWorld borrow;

    static Object allocate(Class<?> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        return unsafe.getMethod("allocateInstance",Class.class).invoke(field(unsafe,"theUnsafe").get(null),type);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    interface NativeRead { Object get(int x) throws Exception; }

    /** Replay the same three adjacent machines through the actual loader's read hook.
     * A cold level has no chunk source. A mistaken load, ticket or sampling call fails here. */
    static void baseline(Class<? extends ZoneWorld> adapter, Object level, NativeRead read) throws Exception {
        List<Integer> original = runLocal(level, null);
        check(original.equals(runLocal(level, read)), "Unconnected hook changed native dispatch");
        ZoneBounds one = ZoneBounds.blockBox(-1,64,1,1,64,1);
        ZoneBounds many = ZoneBounds.union(Arrays.asList(ZoneBounds.blockBox(-1,64,1,-1,64,1),
            ZoneBounds.blockBox(0,64,1,0,64,1).asWorkArea()))
            .withCells(ZoneCells.EMPTY.with(ZoneCells.pack(1,64,1),true));
        check(!many.playerSpace().contains(.5,64.5,1.5) && !many.playerSpace().contains(1.5,64.5,1.5),
            "Machine placement or work area took player control");
        for (ZoneBounds area : Arrays.asList(one,many)) {
            BlockBoxManifest manifest = new BlockBoxManifest(UUID.randomUUID(),area,"main","peer","1.20.1",
                BlockBoxManifest.State.ACTIVE,1,1);
            try (NativeTerrainFixture fixture = new NativeTerrainFixture(adapter,level.getClass(),level,true,manifest)) {
                if (area==one) NativeActorFixture.verify(fixture.state,level);
                check(original.equals(runLocal(level, read)), "Local order, topology or balance changed");
                check(fixture.state.view.pages()==0 && fixture.state.view.sampled()==0
                    && fixture.state.view.subscriptions()==0,"Local reads created cross-version work");
                fixture.link.close();
                check(ZoneWorld.inspect(level,0,64,1)==null && ZoneWorld.inspect(level,8,64,1)==UNKNOWN
                    && ZoneWorld.status(level,8,64,1)==TerrainView.Status.OFFLINE,
                    "Disconnected layout exposed parked native storage");
            }
        }
        // Feed the same published page to both paths. Warm the exact-state cache first.
        try (NativeTerrainFixture fixture = new NativeTerrainFixture(adapter,level)) {
            Object stone=read.get(1), air=read.get(8), pool=read.get(3);
            ZoneWorld action=ZoneWorld.enterMachine(level);
            try {
                Object guarded=read.get(1);
                check(guarded!=null && guarded!=stone && guarded!=air, "Machine acquired foreign material");
                check(read.get(3)!=pool && read.get(8)==air, "Liquid became material or air became solid");
                check(ZoneWorld.inspect(level,1,64,1).state().exact() && ZoneWorld.ports(level,ZoneCells.pack(4,64,1))!=0,
                    "Public terrain identity or capabilities lost");
                ZoneWorld nested=ZoneWorld.enter(level);
                try { check(read.get(1)==guarded,"Nested read bypassed material guard"); }
                finally { ZoneWorld.exit(nested); }
            } finally { ZoneWorld.exitMachine(action); }
            check(read.get(1)==stone && read.get(3)==pool, "Permission leaked into observation");
        }
        System.out.println("PASS native delegation, observation and guarded material reads");
    }

    private static List<Integer> runLocal(Object world, NativeRead read) throws Exception {
        int[] inventory = {64,0,0};
        List<Integer> events = new ArrayList<>();
        for (int tick=0; tick<8; tick++) for (int i=0; i<3; i++) {
            ZoneWorld scope = read==null ? null : ZoneWorld.enterMachine(world);
            try {
                int x = i-1;
                if (read!=null) {
                    check(read.get(x)==null && (i==2 || read.get(x+1)==null),"Projection broke a native edge");
                    check(ZoneWorld.blockEntity(world,x,64,1)==null && ZoneWorld.inspect(world,x,64,1)==null,
                        "Native machine replaced by a bridge");
                }
                events.add(i);
                int moved = Math.min(inventory[i], i==0 ? 5 : i==1 ? 3 : 0);
                inventory[i] -= moved;
                if (i<2) inventory[i+1] += moved;
                events.add(inventory[i]);
            } finally { ZoneWorld.exitMachine(scope); }
        }
        check(Arrays.equals(inventory,new int[]{24,16,24}),"Same-tick changes were not visible to the next machine");
        check(ZoneWorld.reading()==null,"Local machine scope leaked");
        return events;
    }

    NativeTerrainFixture(Class<? extends ZoneWorld> adapter, Class<?> levelType, Object world,
                         boolean special, BlockBoxManifest manifest) throws Exception {
        this.world = world;
        initial = manifest;
        check(active.get(null)==null,"Unexpected active world");
        java.lang.reflect.Constructor<? extends ZoneWorld> init = adapter.getDeclaredConstructor(levelType);
        init.setAccessible(true);
        state = init.newInstance(world);
        java.lang.reflect.Constructor<ZoneBoxLink> socket = ZoneBoxLink.class.getDeclaredConstructor(
            Socket.class,DataInputStream.class,DataOutputStream.class,String.class);
        socket.setAccessible(true);
        link = socket.newInstance(new Socket(),null,null,ZoneProtocol.scope(manifest.zoneId()));
        field(ZoneWorld.class,"link").set(state,link);
        state.view = new TerrainView(state,special,manifest.bounds(),manifest.layoutRevision());
        active.set(null,state);
    }

    NativeTerrainFixture(Class<? extends ZoneWorld> adapter, Object world) throws Exception {
        this(adapter,world.getClass(),world,true,new BlockBoxManifest(UUID.randomUUID(),
            ZoneBounds.nativeColumn(new ChunkKey(-1,-1),"1.20.1",UUID.randomUUID()),"main","peer","1.20.1",BlockBoxManifest.State.ACTIVE,1,1));
        final TerrainCell stone = new TerrainCell(new State("minecraft:stone",Collections.emptyMap()),FULL,OPAQUE,0,0x93);
        final TerrainCell wet = new TerrainCell(ANONYMOUS,Collections.singletonList(Box.of(0,0,0,1,.375,1)),WATER,16,0xd4);
        final TerrainCell pool = new TerrainCell(ANONYMOUS,EMPTY,WATER,16,0x82);
        final int ports = 1 | (2<<3) | (4<<18);
        final TerrainCell external = new TerrainCell(State.reference("other:machine_frame"),FULL,OPAQUE,0,0xf0,ports);
        TerrainView upstream = new TerrainView(new TerrainView.Source() {
            public boolean loaded(Section key) { return true; }
            public TerrainCell sample(int x, int y, int z) {
                return x == 1 ? stone : x == 2 ? wet : x == 3 ? pool : x == 4 ? external : OPEN;
            }
        },false,state.view.bounds(),state.view.layout());
        Queue<byte[]> up = new ArrayDeque<>(), down = new ArrayDeque<>();
        for (int i=0; i<100 && state.view.read(1,64,1)==UNKNOWN; i++) {
            state.view.tick(down::poll,up::offer,Collections.emptyList());
            upstream.tick(up::poll,down::offer,Collections.emptyList());
        }
        check(stone.equals(state.view.read(1,64,1)),"Missing native fixture");
        check(ZoneWorld.reading()==null && ZoneWorld.enter(new Object())==null,"Scope leaked across worlds");
        check(external.equals(ZoneWorld.inspect(world,4,64,1)) && !external.state().exact()
            && ZoneWorld.inspect(world,-1,64,-1)==null,"Opaque public identity and native delegation");
        long at = ZoneCells.pack(4,64,1);
        check(ZoneWorld.ports(world,at)==ports && ZoneWorld.ports(new Object(),at)==0
            && external.capabilities(-1)==1 && external.capabilities(0)==2 && external.capabilities(5)==4
            && external.capabilities(3)==0,"Direction masks through a real terrain page");
        check(!ZoneWorld.machineTick(world) && ZoneWorld.blockEntity(world,-1,64,-1)==null,"Unexpected native replacement");
        ZoneWorld machine = ZoneWorld.enterMachine(world);
        try { check(ZoneWorld.machineTick(world) && !ZoneWorld.machineTick(new Object()),"Machine access scope"); }
        finally { ZoneWorld.exitMachine(machine); }
        check(!ZoneWorld.machineTick(world),"Leaked machine context");
        borrow = ZoneWorld.enter(world);
        check(borrow == state && ZoneWorld.reading()==state,"Missing world scope");
        ZoneWorld.exit(ZoneWorld.enter(world));
        check(ZoneWorld.reading()==state,"Nested scope lost parent");
        boolean[] leaked = {true};
        Thread other = new Thread(() -> leaked[0] = ZoneWorld.reading()!=null || ZoneWorld.enter(world)!=null
            || ZoneWorld.inspect(world,1,64,1)!=null);
        other.start();
        other.join();
        check(!leaked[0],"World view leaked across threads");
        checkPublication();
    }

    private void checkPublication() throws Exception {
        // The ordinary region ends at x=-16. The two new cells are in the neighbouring column.
        long first = ZoneCells.pack(-17,64,-1), second = ZoneCells.pack(-18,64,-1);
        BlockBoxManifest one = initial.single(first,true), both = one.single(second,true);
        BlockBoxManifest foreign = new BlockBoxManifest(UUID.randomUUID(),both.bounds(),"main","peer",
            initial.targetVersion(),BlockBoxManifest.State.ACTIVE,both.layoutRevision(),1);
        ZoneWorld.layoutChanged(new Object(),true,both);
        ZoneWorld.layoutChanged(world,false,both);
        ZoneWorld.layoutChanged(world,true,foreign);
        Thread worker = new Thread(() -> ZoneWorld.layoutChanged(world,true,both));
        worker.start();
        worker.join();
        check(state.view.layout()==initial.layoutRevision(),"Unrelated session changed terrain ownership");
        ZoneWorld.layoutChanged(world,true,both);
        ZoneWorld.layoutChanged(world,true,one);
        check(state.view.bounds()==both.bounds() && state.view.layout()==both.layoutRevision(),
            "Missed or rolled back the committed layout");
        for (int x=-18; x<=-16; x++)
            check(ZoneWorld.inspect(world,x,64,-1)==null,"Same-version neighbour is projected");
        check(ZoneWorld.inspect(world,-19,64,-1)==UNKNOWN,"Lost the outer boundary");
        ZoneWorld.layoutChanged(world,true,both.single(first,false));
        check(ZoneWorld.inspect(world,-17,64,-1)==UNKNOWN && ZoneWorld.inspect(world,-18,64,-1)==null,
            "Retirement changed a neighbouring cell");
    }

    void region(Class<?> type, Class<?> levelType) throws Exception {
        Object right = allocate(type), wrong = allocate(type);
        for (Field f : type.getDeclaredFields()) if (f.getType() == levelType) {
            f.setAccessible(true);
            f.set(right,world);
        }
        check(!state.sameRegion(wrong,type,levelType) && state.sameRegion(right,type,levelType),"Path cache world mismatch");
    }

    @Override public void close() {
        ZoneWorld.exit(borrow);
        check(ZoneWorld.reading()==null,"Unclosed world scope");
        ZoneWorld.detach(world);
        link.close();
    }
}
