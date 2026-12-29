package com.nobodiiiii.nexus.actor;

import java.io.*;
import java.util.Objects;

/** Native damage arguments. The receiver resolves both entities before invoking any damage code.
 * A registry key, when present, is authoritative. Older engines describe the public source flags. */
public record ActorDamage(String type,String message,int flags,Subject direct,Subject cause,Point position) {
    public static final int PROJECTILE=1, EXPLOSION=2, FIRE=4, BYPASS_ARMOR=8, BYPASS_MAGIC=16,
        BYPASS_INVUL=32, MAGIC=64, SCALES=128, THORNS=256, NO_AGGRO=512, FALL=1024, HELMET=2048,
        REGISTRY_ONLY=4096;
    private static final int MASK=(REGISTRY_ONLY<<1)-1;

    /** True when a reference passed back over the link must resolve to its original object. */
    public record Subject(ActorBody body,boolean atReceiver) {
        public Subject { Objects.requireNonNull(body); }
        boolean matches(ActorBody.Key key,boolean local) { return atReceiver==local && body.key().equals(key); }
    }
    public record Point(double x,double y,double z) {
        public Point {
            if (!(Math.abs(x)<=30001024 && Math.abs(y)<=30001024 && Math.abs(z)<=30001024))
                throw new IllegalArgumentException("Invalid damage position");
        }
    }
    public ActorDamage {
        if (type.length()>256 || message.isEmpty() || message.length()>256 || (flags&~MASK)!=0
                || direct!=null && cause!=null && direct.body().key().equals(cause.body().key()) && !direct.equals(cause))
            throw new IllegalArgumentException("Invalid damage source");
    }
    public boolean has(int flag) { return (flags&flag)!=0; }
    /** Legacy translation keys predate the damage registry. The receiving registry still has to
     * contain the resulting key. A namespaced source never falls back to another namespace. */
    public String registryName() { return type.isEmpty() ? legacyName() : type; }
    private String legacyName() {
        if (message.indexOf(':')>=0) return message;
        String path=switch(message) {
            case "mob" -> has(NO_AGGRO) ? "mob_attack_no_aggro" : has(PROJECTILE) ? "mob_projectile" : "mob_attack";
            case "player" -> "player_attack";
            case "explosion.player" -> "player_explosion";
            case "onFire" -> has(PROJECTILE) ? "unattributed_fireball" : "on_fire";
            case "anvil" -> "falling_anvil";
            case "dryout" -> "dry_out";
            default -> message.replaceAll("([A-Z])","_$1").toLowerCase(java.util.Locale.ROOT);
        };
        return "minecraft:"+path;
    }
    public boolean classic() {
        return position==null && !has(REGISTRY_ONLY)
            && (type.isEmpty() || type.startsWith("minecraft:") && type.equals(legacyName()));
    }
    boolean references(ActorBody.Key key,boolean atReceiver) {
        return direct!=null && direct.matches(key,atReceiver) || cause!=null && cause.matches(key,atReceiver);
    }

    // On ordinary attacks, both arguments are the calling entity. Never send the same body three times.
    private static void subject(DataOutput out,Subject subject,Subject prior,ActorBody actor)throws IOException {
        if (subject==null) out.writeByte(0);
        else if (subject.equals(prior)) out.writeByte(1);
        else if (!subject.atReceiver && subject.body.equals(actor)) out.writeByte(2);
        else {
            out.writeByte(subject.atReceiver?4:3);
            subject.body.write(out);
        }
    }
    private static Subject subject(DataInput in,Subject prior,ActorBody actor)throws IOException {
        return switch(in.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> {
                if (prior==null) throw new IOException("Missing direct entity");
                yield prior;
            }
            case 2 -> {
                if (actor==null) throw new IOException("Missing actor damage source");
                yield new Subject(actor,false);
            }
            case 3 -> new Subject(ActorBody.read(in),false);
            case 4 -> new Subject(ActorBody.read(in),true);
            default -> throw new IOException("Bad damage subject");
        };
    }
    void write(DataOutput out,ActorBody actor)throws IOException {
        out.writeUTF(type);out.writeUTF(message);out.writeShort(flags);
        subject(out,direct,null,actor);
        subject(out,cause,direct,actor);
        out.writeBoolean(position!=null);
        if (position!=null) {out.writeDouble(position.x);out.writeDouble(position.y);out.writeDouble(position.z);}
    }
    static ActorDamage read(DataInput in,ActorBody actor)throws IOException {
        var type=in.readUTF();
        var message=in.readUTF();
        int flags=in.readUnsignedShort();
        var direct=subject(in,null,actor);
        var cause=subject(in,direct,actor);
        Point point=switch(in.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> new Point(in.readDouble(),in.readDouble(),in.readDouble());
            default -> throw new IOException("Bad damage position");
        };
        return new ActorDamage(type,message,flags,direct,cause,point);
    }
}
