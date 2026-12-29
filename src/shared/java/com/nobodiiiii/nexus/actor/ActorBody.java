package com.nobodiiiii.nexus.actor;

import java.io.*;
import java.util.Objects;
import java.util.UUID;

/** Public, server sampled facts only. Id is local to the publishing level and never a write permit. */
public record ActorBody(Key key, int flags, int vehicle, int pierce, String name, String team,
                        double x, double y, double z, Box bounds, Box collision,
                        double dx, double dy, double dz, float yaw, float pitch,
                        float radius, float health, float maximum, long companion, int fireTicks,
                        float absorption,int invulnerableTime,int hurtTime) {
    public ActorBody(Key key,int flags,int vehicle,int pierce,String name,String team,
                     double x,double y,double z,Box bounds,Box collision,double dx,double dy,double dz,
                     float yaw,float pitch,float radius,float health,float maximum,long companion,int fireTicks) {
        this(key,flags,vehicle,pierce,name,team,x,y,z,bounds,collision,dx,dy,dz,yaw,pitch,radius,health,maximum,
            companion,fireTicks,0,0,0);
    }
    public ActorBody(Key key,int flags,int vehicle,int pierce,String name,String team,
                     double x,double y,double z,Box bounds,Box collision,double dx,double dy,double dz,
                     float yaw,float pitch,float radius,float health,float maximum) {
        this(key,flags,vehicle,pierce,name,team,x,y,z,bounds,collision,dx,dy,dz,yaw,pitch,radius,health,maximum,0,0);
    }

    public static final int LIVING=1, PLAYER=2, PICK=4, PUSH=8, GHOST=16, SPECTATOR=32,
        GROUND=64, RIDER=128, MOUNT=256, CROUCH=512, SPRINT=1024, INVISIBLE=2048,
        CREATIVE=4096, ARROW=8192, PROJECTILE=16384, BLOCKING=32768, DEAD=65536,
        CLIMBING=131072, WATER=262144, FALL_FLYING=524288,
        PLAYER_INVULNERABLE=1<<20, INSTANT_BUILD=1<<21, INVENTORY_LENT=1<<22, BLOCKS_BUILDING=1<<23;
    public static final int INVULNERABLE=1<<24;
    private static final int MASK=(INVULNERABLE<<1)-1;
    private static final int COMBAT_TIMERS=1<<25, ABSORPTION=1<<26;

    // Native targeting and inventory queries read the abilities independently of the game mode.
    public static int playerFlags(boolean creative,boolean invulnerable,boolean instantBuild) {
        return PLAYER | (creative ? CREATIVE : 0) | (invulnerable ? PLAYER_INVULNERABLE : 0)
            | (instantBuild ? INSTANT_BUILD : 0);
    }

    /** The channel supplies world and instance identity. Life changes even for a same-UUID replacement. */
    public record Key(int id, UUID uuid, long life, long playerEpoch) {
        public Key {
            Objects.requireNonNull(uuid);
            if (life<=0 || playerEpoch<0) throw new IllegalArgumentException("Invalid actor lifetime");
        }
        public void write(DataOutput out) throws IOException {
            out.writeInt(id);
            out.writeLong(uuid.getMostSignificantBits());
            out.writeLong(uuid.getLeastSignificantBits());
            out.writeLong(life);
            out.writeLong(playerEpoch);
        }
        public static Key read(DataInput in) throws IOException {
            return new Key(in.readInt(),new UUID(in.readLong(),in.readLong()),in.readLong(),in.readLong());
        }
    }

    public record Box(double x0,double y0,double z0,double x1,double y1,double z1) {
        public Box {
            if (!(x0>=-30001024 && y0>=-30001024 && z0>=-30001024 && x1<=30001024 && y1<=30001024 && z1<=30001024
                && x1>=x0 && y1>=y0 && z1>=z0 && x1-x0<=1024 && y1-y0<=1024 && z1-z0<=1024))
                throw new IllegalArgumentException("Invalid actor bounds");
        }
        public boolean intersects(double ax,double ay,double az,double bx,double by,double bz) {
            return x0<bx && y0<by && z0<bz && x1>ax && y1>ay && z1>az;
        }
        void write(DataOutput out) throws IOException {
            out.writeDouble(x0); out.writeDouble(y0); out.writeDouble(z0);
            out.writeDouble(x1); out.writeDouble(y1); out.writeDouble(z1);
        }
        static Box read(DataInput in) throws IOException {
            return new Box(in.readDouble(),in.readDouble(),in.readDouble(),in.readDouble(),in.readDouble(),in.readDouble());
        }
    }

    public ActorBody {
        Objects.requireNonNull(key);
        Objects.requireNonNull(bounds);
        if ((flags&~MASK)!=0 || (flags&PLAYER)!=0 && (flags&LIVING)==0
                || (flags&PLAYER)==0 && (key.playerEpoch()!=0 || (flags&(PLAYER_INVULNERABLE|INSTANT_BUILD))!=0)
                || (flags&INVENTORY_LENT)!=0 && key.playerEpoch()<=0
                || pierce<0 || pierce>255
                || name.length()>64 || team.length()>128
                || !(Math.abs(x)<=30001024 && Math.abs(y)<=30001024 && Math.abs(z)<=30001024)
                || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch) || !(radius>=0 && radius<=1024)
                || !Float.isFinite(health) || !Float.isFinite(maximum) || !Float.isFinite(absorption))
            throw new IllegalArgumentException("Invalid actor description");
    }

    public boolean has(int flag) { return (flags&flag)!=0; }
    public boolean intersects(boolean shape,double x0,double y0,double z0,double x1,double y1,double z1) {
        return bounds.intersects(x0,y0,z0,x1,y1,z1)
            || shape && collision!=null && collision!=bounds && collision.intersects(x0,y0,z0,x1,y1,z1);
    }
    public int id() { return key.id(); }

    public void write(DataOutput out) throws IOException {
        key.write(out);
        out.writeInt(flags | (absorption==0 ? 0 : ABSORPTION) | (invulnerableTime==0 && hurtTime==0 ? 0 : COMBAT_TIMERS));
        out.writeInt(vehicle);
        out.writeByte(pierce);
        out.writeUTF(name);
        out.writeUTF(team);
        out.writeDouble(x); out.writeDouble(y); out.writeDouble(z);
        bounds.write(out);
        out.writeByte(collision==null ? 0 : bounds.equals(collision) ? 1 : 2);
        if (collision!=null && !bounds.equals(collision)) collision.write(out);
        out.writeDouble(dx); out.writeDouble(dy); out.writeDouble(dz);
        out.writeFloat(yaw); out.writeFloat(pitch); out.writeFloat(radius);
        out.writeFloat(health); out.writeFloat(maximum);
        out.writeLong(companion); out.writeInt(fireTicks);
        if (absorption!=0) out.writeFloat(absorption);
        if (invulnerableTime!=0 || hurtTime!=0) { out.writeInt(invulnerableTime); out.writeInt(hurtTime); }
    }

    public static ActorBody read(DataInput in) throws IOException {
        var key=Key.read(in);
        int flags=in.readInt(),vehicle=in.readInt(),pierce=in.readUnsignedByte();
        var name=in.readUTF();
        var team=in.readUTF();
        double x=in.readDouble(),y=in.readDouble(),z=in.readDouble();
        var bounds=Box.read(in);
        var collision=switch(in.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> bounds;
            case 2 -> Box.read(in);
            default -> throw new IOException("Invalid actor collision");
        };
        return new ActorBody(key,flags&~(ABSORPTION|COMBAT_TIMERS),vehicle,pierce,name,team,x,y,z,bounds,collision,
            in.readDouble(),in.readDouble(),in.readDouble(),in.readFloat(),in.readFloat(),
            in.readFloat(),in.readFloat(),in.readFloat(),in.readLong(),in.readInt(),
            (flags&ABSORPTION)==0 ? 0 : in.readFloat(),(flags&COMBAT_TIMERS)==0 ? 0 : in.readInt(),
            (flags&COMBAT_TIMERS)==0 ? 0 : in.readInt());
    }
}
