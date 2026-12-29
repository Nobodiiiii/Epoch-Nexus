package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public final class ModernDrops extends ZoneDrops<ItemEntity> {
    private final ServerLevel level;
    private final BlockBoxWorldStore.Session material;

    public ModernDrops(BlockBoxWorldStore.Session box) {
        super(box.manifest().directory(box.mainWorld()), box.manifest().zoneId(), box.manifest().scopeEpoch(),
            box.special(),Nexus.VERSION,peer(box.manifest(),box.special()),true);
        this.level=box.level();
        material=box.spatialHost() ? null : box;
        ledger.bindBox(box.mainWorld(), box::manifest);
    }

    ModernDrops(ServerLevel level, Path path, UUID zone, long epoch, boolean guest, String peer) {
        super(path,zone,epoch,guest,Nexus.VERSION,peer,false);
        this.level = level;
        material=null;
    }

    static ModernDrops columns(ServerLevel level, Path authority, String scope, long epoch, boolean guest, String peer) {
        UUID zone = UUID.fromString(scope.substring(5));
        var path = authority.resolve("column-drops").resolve(zone.toString());
        var drops = new ModernDrops(level, path, zone, epoch, guest, peer);
        drops.columnLease(epoch);
        return drops;
    }

    void columnLease(long epoch) { ledger.bindColumnLease(epoch); }

    static boolean stock(Entity entity) {
        return entity.getClass() == ItemEntity.class && entity.getType() == EntityType.ITEM
            && !entity.isPassenger() && !entity.isVehicle();
    }

    static ModernDrops current(ServerLevel level) {
        var box = BlockBoxWorldStore.session(level);
        return box != null && !box.archived() ? box.drops() : ZoneTicketManager.drops(level);
    }

    @Override protected UUID id(ItemEntity entity) { return entity.getUUID(); }
    @Override protected Point position(ItemEntity entity) { return new Point(entity.getX(), entity.getY(), entity.getZ()); }
    @Override protected UUID storageSpace(ItemEntity entity) {
        if (material==null) return null;
        int cx=entity.getBlockX()>>4, cz=entity.getBlockZ()>>4;
        var id=material.materialColumn(cx,cz);
        return id==null ? material.manifest().bounds().storageSpace(cx,cz) : id;
    }
    @Override protected SpaceMotion.Point emission(ItemEntity entity,UUID space) {
        var v=entity.getDeltaMovement();
        return ZoneWorld.emission(level,space,new SpaceMotion.Vector(entity.getX(),entity.getY(),entity.getZ()),
            new SpaceMotion.Vector(v.x,v.y,v.z));
    }
    @Override protected boolean place(ItemEntity entity,SpaceMotion.Point target) {
        var p=target.physical();
        if (!level.areEntitiesLoaded(ChunkPos.asLong((int)Math.floor(p.x())>>4,(int)Math.floor(p.z())>>4))) return false;
        var v=target.velocity();
        entity.moveTo(p.x(),p.y(),p.z());
        entity.setDeltaMovement(v.x(),v.y(),v.z());
        return true;
    }
    @Override protected boolean alive(ItemEntity entity) {
        return stock(entity) && entity.isAlive() && !entity.getItem().isEmpty() && level.getEntity(entity.getUUID()) == entity;
    }
    @Override protected void moveBack(ItemEntity entity, Point p) { entity.setPos(p.x(), p.y(), p.z()); }
    @Override protected void discard(ItemEntity entity) { entity.discard(); }
    @Override protected int count(ItemEntity entity) { return entity.getItem().getCount(); }
    @Override protected void count(ItemEntity entity, int amount) {
        var stack = entity.getItem().copy();
        stack.setCount(amount);
        entity.setItem(stack);
    }

    List<ItemEntity> nearby(AABB area) {
        return level.getEntitiesOfClass(ItemEntity.class, area, item -> stock(item) && alive(item)
            && !item.hasPickUpDelay() && !frozen(item) && ZoneTicketManager.ownsPosition(level, item.blockPosition()));
    }

    private String identity(CompoundTag tag, String key) {
        if (!tag.hasUUID(key)) return "";
        UUID id = tag.getUUID(key);
        for (var player : level.players())
            if (id.equals(player.getUUID()) || id.equals(ZoneObserverSession.relayPlayerId(player))) return "@player";
        return id.toString();
    }

    private void identity(CompoundTag tag, String key, String value) throws IOException {
        if (value.isEmpty()) return;
        if (value.equals("@player")) {
            if (level.players().size() != 1) throw new IOException("等待本地玩家身份");
            tag.putUUID(key, level.players().get(0).getUUID());
        } else tag.putUUID(key, UUID.fromString(value));
    }

    @Override protected Drop capture(ItemEntity entity, Point from, Point at) throws Exception {
        var tag = new CompoundTag();
        entity.addAdditionalSaveData(tag);
        var velocity = entity.getDeltaMovement();
        var item = ModernItems.carried(entity.getItem());
        return new Drop(id(entity), from, at, new Point(velocity.x, velocity.y, velocity.z),
            item.toString(), entity.getAge(), entity.lifespan,
            tag.getShort("PickupDelay"), tag.getShort("Health"), identity(tag, "Owner"), identity(tag, "Thrower"));
    }

    @Override protected ItemEntity find(Drop drop, boolean target) throws Exception {
        Point at = target ? arrival(drop.at()) : drop.from();
        int x = (int)Math.floor(at.x()) >> 4, z = (int)Math.floor(at.z()) >> 4;
        level.getChunk(x, z);
        if (!level.areEntitiesLoaded(ChunkPos.asLong(x,z))) throw new IOException("等待掉落物区块加载");
        var existing = level.getEntity(drop.id());
        if (existing == null) return null;
        if (!(existing instanceof ItemEntity item) || !stock(item)
            || target && (!position(item).equals(at) || !ModernPlatform.save(item.getItem()).equals(stack(drop))))
            throw new IOException("掉落物 UUID 冲突 " + drop.id());
        return item;
    }

    private Point arrival(Point at) throws IOException {
        if (!MovingPlots.enabled()) return at;
        int x = (int)Math.floor(at.x()), z = (int)Math.floor(at.z());
        var plot = MovingPlots.pose(level, x, z);
        if (plot == null) {
            if (MovingPlots.reserved(level,new ChunkPos(x>>4,z>>4))) throw new IOException("等待掉落物所属子世界加载");
            return at;
        }
        var point = plot.global(new net.minecraft.world.phys.Vec3(at.x(),at.y(),at.z()));
        return new Point(point.x,point.y,point.z);
    }

    private CompoundTag stack(Drop drop) throws Exception {
        var portable=drop.stack();
        var stack = ModernItems.project(portable,ItemTransfer.destination(level)).value();
        ItemStack item = ModernPlatform.parse(stack);
        if (item.isEmpty() || item.getCount() != portable.count() || !Nexus.preservesNbt(stack, ModernPlatform.save(item)))
            throw new IOException("掉落物内容无法无损恢复");
        return ModernPlatform.save(item);
    }

    ItemEntity prepare(Drop drop) throws Exception {
        Point at = drop.at(), v = drop.velocity();
        var item = new ItemEntity(EntityType.ITEM, level);
        var tag = new CompoundTag();
        tag.put("Item", stack(drop));
        tag.putShort("Age", (short)drop.age());
        tag.putShort("Health", (short)drop.health());
        tag.putShort("PickupDelay", (short)drop.delay());
        tag.putInt("Lifespan", drop.lifespan());
        identity(tag, "Owner", drop.owner());
        identity(tag, "Thrower", drop.thrower());
        item.readAdditionalSaveData(tag);
        item.setUUID(drop.id());
        item.setPos(at.x(), at.y(), at.z());
        item.setDeltaMovement(v.x(), v.y(), v.z());
        var saved = new CompoundTag();
        item.addAdditionalSaveData(saved);
        for (String field : tag.getAllKeys()) if (!tag.get(field).equals(saved.get(field)))
            throw new IOException("掉落物字段发生变化 " + field);
        return item;
    }

    @Override protected ItemEntity spawn(Drop drop) throws Exception {
        var item = prepare(drop);
        var plot = MovingPlots.pose(level, item.blockPosition().getX(), item.blockPosition().getZ());
        if (plot != null) {
            var at = plot.global(item.position());
            var velocity = plot.normal(item.getDeltaMovement());
            item.moveTo(at);
            item.setDeltaMovement(velocity);
        }
        if (!level.addFreshEntity(item)) throw new IOException("掉落物生成被取消");
        return item;
    }

    @Override public void save(List<Drop> batch, boolean arriving) throws Exception {
        StreamingWorld.saveDrops(level, batch, arriving);
    }

    public void evacuateCell(long packed, BlockBoxManifest after) throws IOException {
        var at = BlockPos.of(packed);
        checkRetirement(at.getX(), at.getY(), at.getZ());
        evacuate(level.getEntitiesOfClass(ItemEntity.class, new AABB(at),
            e -> stock(e) && e.blockPosition().equals(at)), after.bounds(), after.layoutRevision());
    }

    public void evacuateArea(ZoneBounds part, ZoneBounds after, long revision) throws IOException {
        evacuate(inArea(part),after,revision);
    }

    public BoxMigration.DropCheck checkArea(ZoneBounds part) throws IOException {
        for (var column : part.columns())
            if (!level.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(column.x,column.z)))
                throw new BoxMigration.Pending("选区内的实体尚未加载 " + column);
        return checkDepartures(inArea(part));
    }

    private java.util.List<ItemEntity> inArea(ZoneBounds part) {
        var drops = new java.util.ArrayList<ItemEntity>();
        if (!part.cells().isEmpty()) {
            for (var page : part.spatial().sections()) {
                if (page.count(true) == 0) continue;
                var bounds = new AABB(page.minX(),page.minY(),page.minZ(),page.maxX(),page.maxY(),page.maxZ());
                drops.addAll(level.getEntitiesOfClass(ItemEntity.class,bounds,e ->
                    stock(e) && inRetiredPage(page,e.getX(),e.getY(),e.getZ())));
            }
            return drops;
        }
        for (Entity entity : level.getAllEntities()) if (entity instanceof ItemEntity item && stock(item)
            && part.contains(item.getX(), item.getY(), item.getZ())) drops.add(item);
        return drops;
    }
}
