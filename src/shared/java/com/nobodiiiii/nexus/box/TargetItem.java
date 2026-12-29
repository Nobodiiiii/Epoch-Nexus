package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;

/** Arguments of the native item query. A position and a hit position are distinct
 * arguments. No camera, reach, input binding or inventory operation is implied. */
public final class TargetItem {
    private TargetItem() {}

    /** Client-thread only, scoped to one world pair. Every call still runs on the
     * owner. Reuse only the conversion of an identical, already delivered unit. */
    public static final class Decoder<T> {
        private final java.util.Map<PortableItem,T> prototypes=new java.util.HashMap<>();
        private long tick;

        public T read(Result result,long now,java.util.function.Function<PortableItem,T> decode,
                      java.util.function.BiFunction<T,Integer,T> copy) {
            if (now!=tick) {
                prototypes.clear();
                tick=now;
            }
            T stack=prototypes.get(result.unit);
            if (stack==null) {
                stack=decode.apply(result.unit);
                if (stack==null) return null;
                if (prototypes.size()<32 && result.unit.identity().data().length()<=4096)
                    prototypes.put(result.unit,stack);
            } else Count.BLOCK_PICK_ITEM_REUSE.hit();
            return copy.apply(stack,result.count);
        }
    }

    public record BlockHit(long cell, Vector at, int face, boolean inside, boolean miss, int subHit, UUID space) {
        public BlockHit {
            if (face<0 || face>=6 || at==null) throw new IllegalArgumentException("Invalid item hit");
        }

        /** Unassigned cells of a private grid have no entry on the material side.
         * The spatial host must still confirm its current occupant at this address. */
        public boolean matches(BlockBoxManifest layout, UUID column, boolean host) {
            if (space==null) return true;
            if ((host || column!=null) && !space.equals(column)) return false;
            var bound=layout.boundSpace(cell);
            return bound==null ? !layout.claimed(cell) : space.equals(bound);
        }
    }

    /** The hit-aware overload can itself be called with a null target. */
    public record Block(long position, boolean detailed, BlockHit hit) {
        public UUID space() { return hit!=null && position==hit.cell ? hit.space : null; }
    }

    public record Query(long layout, long epoch, ActorBody player, Block block,
                        ActorBody.Key entity, Vector point) implements SpaceMotion.Request {
        public Query {
            if ((entity==null)==(block==null) || block!=null && point!=null
                    || player!=null && (block==null || !player.has(ActorBody.PLAYER))
                    || block!=null && !block.detailed && (block.hit!=null || player!=null))
                throw new IllegalArgumentException("Invalid target item arguments");
        }

        public void write(DataOutputStream out) throws IOException {
            out.writeLong(epoch);
            out.writeBoolean(entity!=null);
            if (entity!=null) {
                entity.write(out);
                out.writeBoolean(point!=null);
                if (point!=null) point.write(out);
                return;
            }
            out.writeLong(block.position);
            out.writeBoolean(block.detailed);
            if (!block.detailed) return;
            out.writeBoolean(player!=null);
            if (player!=null) player.write(out);
            var hit=block.hit;
            out.writeBoolean(hit!=null);
            if (hit==null) return;
            out.writeLong(hit.cell);
            hit.at.write(out);
            out.writeByte(hit.face);
            out.writeBoolean(hit.inside);
            out.writeBoolean(hit.miss);
            out.writeInt(hit.subHit);
            out.writeBoolean(hit.space!=null);
            if (hit.space!=null) BoxWire.uuid(out,hit.space);
        }

        public static Query read(long layout, DataInputStream in) throws IOException {
            long epoch=in.readLong();
            if (in.readBoolean()) return new Query(layout,epoch,null,null,ActorBody.Key.read(in),
                in.readBoolean() ? Vector.read(in) : null);
            long position=in.readLong();
            boolean detailed=in.readBoolean();
            var player=detailed && in.readBoolean() ? ActorBody.read(in) : null;
            var hit=detailed && in.readBoolean() ? new BlockHit(in.readLong(),Vector.read(in),in.readUnsignedByte(),
                in.readBoolean(),in.readBoolean(),in.readInt(),in.readBoolean() ? BoxWire.uuid(in) : null) : null;
            return new Query(layout,epoch,player,new Block(position,detailed,hit),null,null);
        }
    }

    /** No reply is a refusal. Native null and native empty are separate answers. */
    public record Result(PortableItem unit, int count) implements SpaceMotion.Answer {
        public static final Result EMPTY=new Result(null,0), ABSENT=new Result(null,-1);
        public int encodedSizeHint() {
            // Count, three length prefixes and limit. UTF-8 expansion is handled by the stream.
            return unit==null ? 4 : 20+unit.identity().id().length()+unit.identity().data().length()+unit.icon().length();
        }
        public Result {
            if (count < -1 || (unit==null)!=(count<=0) || unit!=null && (unit.count()!=1 || unit.slot()!=null))
                throw new IllegalArgumentException("Invalid target item");
        }

        public void write(DataOutputStream out) throws IOException {
            out.writeInt(count);
            if (unit==null) return;
            BoxWire.string(out,unit.identity().id());
            BoxWire.string(out,unit.identity().data());
            BoxWire.string(out,unit.icon());
            out.writeInt(unit.limit());
        }

        public static Result read(DataInputStream in) throws IOException {
            int count=in.readInt();
            if (count<=0) return new Result(null,count);
            var identity=new ItemIdentity(BoxWire.string(in,ZoneBoxLink.MAX_MESSAGE),BoxWire.string(in,ZoneBoxLink.MAX_MESSAGE));
            return new Result(new PortableItem(identity,1,null,BoxWire.string(in,80),in.readInt()),count);
        }
    }
}
