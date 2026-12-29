package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class LegacyDrops extends ZoneDrops<EntityItem> {
    private final LegacyBox box;

    LegacyDrops(LegacyBox box) {
        super(box.manifest().directory(box.mainWorld()), box.manifest().zoneId(), box.manifest().scopeEpoch(),
            box.special(), LegacyBindings.VERSION, peer(box.manifest(), box.special()),true);
        ledger.bindBox(box.mainWorld(), box::manifest);
        this.box = box;
    }

    static boolean stock(Entity entity) {
        return entity.getClass() == EntityItem.class && !LegacyDropAccess.attached((EntityItem)entity);
    }

    @Override protected UUID id(EntityItem item) { return item.getUniqueID(); }
    @Override protected Point position(EntityItem item) { return new Point(item.posX, item.posY, item.posZ); }
    @Override protected UUID storageSpace(EntityItem item) {
        int x=(int)Math.floor(item.posX), z=(int)Math.floor(item.posZ);
        UUID id=box.spaces.column(x,z);
        return id==null ? box.manifest().bounds().storageSpace(x>>4,z>>4) : id;
    }
    @Override protected SpaceMotion.Point emission(EntityItem item,UUID space) {
        return ZoneWorld.emission(box.world,space,new SpaceMotion.Vector(item.posX,item.posY,item.posZ),
            new SpaceMotion.Vector(item.motionX,item.motionY,item.motionZ));
    }
    @Override protected boolean place(EntityItem item,SpaceMotion.Point target) {
        SpaceMotion.Vector p=target.physical(),v=target.velocity();
        // World.spawnEntity rejects an unloaded destination before registering the item.
        if (!LegacyBlocks.loaded(box.world,(int)Math.floor(p.x())>>4,(int)Math.floor(p.z())>>4)) return false;
        item.setLocationAndAngles(p.x(),p.y(),p.z(),item.rotationYaw,item.rotationPitch);
        item.motionX=v.x(); item.motionY=v.y(); item.motionZ=v.z();
        return true;
    }
    @Override protected boolean alive(EntityItem item) {
        return stock(item) && !item.isDead && box.world.getEntityByID(item.getEntityId()) == item
            && !LegacyStacks.empty(LegacyDropAccess.stack(item));
    }
    @Override protected void moveBack(EntityItem item, Point p) { item.setPosition(p.x(), p.y(), p.z()); }
    @Override protected int count(EntityItem entity) { return LegacyStacks.count(LegacyDropAccess.stack(entity)); }
    @Override protected void count(EntityItem entity, int amount) {
        LegacyStacks.count(LegacyDropAccess.stack(entity), amount);
    }

    List<EntityItem> eligible(List<EntityItem> items) {
        items.removeIf(e -> !alive(e) || LegacyDropAccess.delayed(e) || frozen(e)
            || !box.owns((int)Math.floor(e.posX), (int)Math.floor(e.posY), (int)Math.floor(e.posZ)));
        return items;
    }

    @Override protected void discard(EntityItem item) {
        item.setDead();
        LegacyBlocks.dirty(LegacyBlocks.chunk(box.world, item.chunkCoordX, item.chunkCoordZ));
    }

    private String identity(String name) {
        return box.owner.resident() != null && name.equals(LegacyPlatform.dropPlayer(box.owner.resident())) ? "@player" : name;
    }

    private static void identity(String player, NBTTagCompound tag, String field, String name) throws IOException {
        if (name.isEmpty()) return;
        if (name.equals("@player")) {
            if (player == null) throw new IOException("等待本地玩家身份");
            name = player;
        }
        LegacyPlatform.dropOwner(tag,field,name);
    }

    @Override protected Drop capture(EntityItem item, Point from, Point at) throws Exception {
        NBTTagCompound tag = new NBTTagCompound();
        item.writeEntityToNBT(tag);
        return new Drop(id(item), from, at, new Point(item.motionX, item.motionY, item.motionZ),
            LegacyItems.display(LegacyDropAccess.stack(item)).toString(), tag.getShort("Age"), item.lifespan,
            LegacyDropAccess.delay(item, tag), tag.getShort("Health") & 255, identity(LegacyPlatform.dropOwner(tag,"Owner")),
            identity(LegacyPlatform.dropOwner(tag,"Thrower")));
    }

    @Override protected EntityItem find(Drop drop, boolean target) throws Exception {
        Point p = target ? drop.at() : drop.from();
        LegacyBlocks.chunk(box.world, (int)Math.floor(p.x()) >> 4, (int)Math.floor(p.z()) >> 4);
        for (Object entry : box.world.loadedEntityList) {
            Entity e = (Entity)entry;
            if (!e.isDead && drop.id().equals(e.getUniqueID())) {
                if (!stock(e)) throw new IOException("掉落物 UUID 冲突");
                EntityItem item = (EntityItem)e;
                if (target && (!position(item).equals(p) || !LegacyDropAccess.stack(item).writeToNBT(new NBTTagCompound())
                    .equals(stack(drop).writeToNBT(new NBTTagCompound())))) throw new IOException("掉落物回执与实体不符");
                // 1.7 omits the pickup delay from its own entity tag.
                if (target) LegacyDropAccess.delay(item, drop.delay());
                return item;
            }
        }
        return null;
    }

    private static ItemStack stack(Drop drop) throws Exception {
        PortableItem portable = drop.stack();
        ItemStack stack = LegacyItems.project(portable);
        if (LegacyStacks.empty(stack) || LegacyStacks.count(stack) != portable.count()) throw new IOException("掉落物数量发生变化");
        return stack;
    }

    static EntityItem prepare(net.minecraft.world.WorldServer world, String player, Drop drop) throws Exception {
        Point p = drop.at(), v = drop.velocity();
        EntityItem item = new EntityItem(world, p.x(), p.y(), p.z(), stack(drop));
        NBTTagCompound tag = new NBTTagCompound();
        item.writeToNBT(tag);
        tag.setShort("Age", (short)drop.age());
        tag.setShort("Health", (short)drop.health());
        tag.setInteger("Lifespan", drop.lifespan());
        identity(player, tag, "Owner", drop.owner());
        identity(player, tag, "Thrower", drop.thrower());
        LegacyDropAccess.load(item, tag, drop.id());
        item.setPosition(p.x(), p.y(), p.z());
        LegacyDropAccess.delay(item, drop.delay());
        LegacyPlatform.velocity(item,v);
        NBTTagCompound saved = new NBTTagCompound();
        item.writeEntityToNBT(saved);
        if (!item.getUniqueID().equals(drop.id()) || !tag.getCompoundTag("Item").equals(saved.getCompoundTag("Item"))
            || saved.getShort("Age") != drop.age() || item.lifespan != drop.lifespan()
            || (saved.getShort("Health") & 255) != drop.health() || LegacyDropAccess.delay(item, saved) != drop.delay()
            || !LegacyPlatform.dropOwner(tag,"Owner").equals(LegacyPlatform.dropOwner(saved,"Owner")) || !LegacyPlatform.dropOwner(tag,"Thrower").equals(LegacyPlatform.dropOwner(saved,"Thrower")))
            throw new IOException("原生掉落物读回不符");
        return item;
    }

    @Override protected EntityItem spawn(Drop drop) throws Exception {
        EntityItem item = prepare(box.world, box.owner.resident() == null ? null : LegacyPlatform.dropPlayer(box.owner.resident()), drop);
        if (!LegacyDropAccess.spawn(box.world, item)) throw new IOException("掉落物生成被取消");
        return item;
    }

    @Override public void save(List<Drop> batch, boolean arriving) throws Exception {
        changed(batch,arriving);
    }
    @Override public void changed(List<Drop> batch, boolean arriving) throws Exception {
        for (Drop d : batch) {
            Point p = arriving ? d.at() : d.from();
            LegacyBlocks.dirty(LegacyBlocks.chunk(box.world, (int)Math.floor(p.x()) >> 4, (int)Math.floor(p.z()) >> 4));
        }
    }

    void evacuateCell(long packed, BlockBoxManifest after) throws IOException {
        int x = ZoneCells.x(packed), y = ZoneCells.y(packed), z = ZoneCells.z(packed);
        checkRetirement(x, y, z);
        List<EntityItem> drops = LegacyDropAccess.nearby(box.world, x, y, z, x+1, y+1, z+1);
        drops.removeIf(e -> !stock(e) || Math.floor(e.posX) != x || Math.floor(e.posY) != y || Math.floor(e.posZ) != z);
        evacuate(drops, after.bounds(), after.layoutRevision());
    }

    void evacuateArea(ZoneBounds part, ZoneBounds after, long revision) throws IOException {
        evacuate(inArea(part),after,revision);
    }

    com.nobodiiiii.nexus.box.BoxMigration.DropCheck checkArea(ZoneBounds part) {
        return checkDepartures(inArea(part));
    }

    private List<EntityItem> inArea(ZoneBounds part) {
        List<EntityItem> drops = new ArrayList<>();
        if (!part.cells().isEmpty()) {
            for (com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Slice page : part.spatial().sections()) {
                if (page.count(true) == 0) continue;
                for (EntityItem e : LegacyDropAccess.nearby(box.world,page.minX(),page.minY(),page.minZ(),
                        page.maxX(),page.maxY(),page.maxZ()))
                    if (stock(e) && inRetiredPage(page,e.posX,e.posY,e.posZ)) drops.add(e);
            }
            return drops;
        }
        for (Object entry : box.world.loadedEntityList) {
            Entity e = (Entity)entry;
            if (stock(e) && part.contains(e.posX, e.posY, e.posZ)) drops.add((EntityItem)e);
        }
        return drops;
    }
}
