package com.nobodiiiii.nexus.bridge;

public final class ActorArrowAnchorTest {
    private static final String ICE = "{Name:'minecraft:packed_ice'}";
    private static final String OLD = "{inGround:1b,xTile:-1s,yTile:18s,zTile:3s,inTile:-82b,inData:0b,"
            + "life:741s,shake:2b,pickup:1b,damage:2.0d,Pos:[-0.65d,18.54d,3.34d]}";

    public static void main(String[] args) throws Exception {
        WorldObjects.Actor oldest = witnessed("1.7.10", OLD, ICE);
        ActorArrowAnchor.Terrain ice = (actor,anchor)->{
            check(anchor.x == -1 && anchor.y == 18 && anchor.z == 3 && anchor.belongsTo(new ChunkKey(-1,0)),
                    "Anchor did not retain signed coordinates and actual column");
            return new ActorArrowAnchor.Cell(ICE,"minecraft:packed_ice",174,0);
        };
        ActorArrowAnchor.Anchor parsed = ActorArrowAnchor.read(OLD,"1.7.10");
        check(parsed.numericBlockId == 174, "Source block byte was treated as signed");
        String next = new ActorNbt(oldest,"1.12.2",ice).input();
        SnbtFields newer = SnbtFields.parse(next);
        check("-1".equals(newer.raw("xTile")) && "18".equals(newer.raw("yTile"))
                && "minecraft:packed_ice".equals(newer.get("inTile")) && "741s".equals(newer.raw("life"))
                && "2b".equals(newer.raw("shake")) && "1b".equals(newer.raw("pickup")), "Old arrow state did not project");
        newer.raw("life","792s");
        WorldObjects.Actor current = witnessed("1.12.2",newer.toString(),ICE);
        SnbtFields back = SnbtFields.parse(new ActorNbt(current,"1.7.10",ice).input());
        check("-82b".equals(back.raw("inTile")) && "-1s".equals(back.raw("xTile")) && "792s".equals(back.raw("life")),
                "Return lost unsigned block encoding or replaced the live expiry timer");

        transitModern(oldest,ice);
        rejected(oldest, "1.12.2", null);
        rejected(oldest, "1.12.2", (actor,anchor)->null);
        rejected(oldest, "1.12.2", (actor,anchor)->new ActorArrowAnchor.Cell("{Name:'minecraft:stone'}","minecraft:stone",1,0));
        rejected(current, "1.7.10", (actor,anchor)->new ActorArrowAnchor.Cell(ICE,"minecraft:packed_ice",430,0));
        current.payload=newer.toString().replace("792s","1200s");
        rejected(current, "1.7.10", ice);
        current.payload=newer.toString().replace("-0.65d","0.65d");
        rejected(current, "1.7.10", ice);
        current.payload=newer.toString().replace("\"inData\":0b","\"inData\":1b");
        rejected(current, "1.7.10", ice);
        newer.put("ownerName","Shooter");
        current.payload=newer.toString();
        rejected(current, "1.7.10", ice);

        oldest.arrowAnchor=null;
        rejected(oldest, "1.12.2", ice);
        check(OLD.equals(new ActorNbt(oldest,"1.7.10").input()), "Historical origin state was changed");
    }

    private static void transitModern(WorldObjects.Actor oldest,ActorArrowAnchor.Terrain ice) throws Exception {
        oldest.payload=OLD.replace("3.34d","2.95d");
        ActorNbt outbound=new ActorNbt(oldest,"1.16.5",ice);
        SnbtFields placed=SnbtFields.parse(outbound.input());
        check(!placed.has("xTile") && !placed.has("inTile") && "minecraft:packed_ice".equals(placed.compound("inBlockState").get("Name"))
                && outbound.arrowAnchor!=null && ActorArrowAnchor.fromWitness(outbound.arrowAnchor).z==3,
                "Modern native option was not produced for the arrow just outside the collision face");
        check(ActorArrowAnchor.needsTerrain(oldest,"1.20.1"), "Old anchor should defer when the target column is absent");
        placed.raw("life","837s");
        placed.raw("LeftOwner","1b");
        WorldObjects.Actor modern=new WorldObjects.Actor();
        modern.uuid=oldest.uuid; modern.type=oldest.type; modern.version="1.16.5";
        modern.payload=placed.toString(); modern.arrowAnchor=outbound.arrowAnchor;
        ActorNbt intermediate=new ActorNbt(modern,"1.20.1");
        check(modern.arrowAnchor.equals(intermediate.arrowAnchor), "An unchanged modern attachment lost the original proof");
        modern.version="1.20.1";
        modern.payload=intermediate.input();
        SnbtFields returned=SnbtFields.parse(new ActorNbt(modern,"1.7.10",ice).input());
        check("-82b".equals(returned.raw("inTile")) && "3s".equals(returned.raw("zTile")) && "837s".equals(returned.raw("life"))
                && !returned.has("inBlockState") && !returned.has("LeftOwner"), "Modern return lost native coordinates or used stale life");
        modern.uuid=java.util.UUID.randomUUID().toString();
        rejected(modern,"1.7.10",ice);
        modern.uuid=oldest.uuid;

        SnbtFields modified=SnbtFields.parse(modern.payload);
        modified.raw("Pos","[-0.65d,18.54d,2.96d]");
        modern.payload=modified.toString();
        check(ActorArrowAnchor.retainModern(modern,modern.arrowAnchor)==null,
                "Movement within the collision probe kept the old exact placement");
        rejected(modern,"1.7.10",ice);
        modified.raw("inGround","0b");
        modern.payload=modified.toString();
        ActorNbt airborne=new ActorNbt(modern,"1.7.10",ice);
        SnbtFields flying=SnbtFields.parse(airborne.input());
        check(flying.integer("inGround",1)==0 && "-1s".equals(flying.raw("xTile")) && airborne.arrowAnchor==null,
                "Detached arrow restored old embedded coordinates");
        SnbtFields forge=new SnbtFields();
        forge.put(ActorNbt.CARRY,airborne.remainder());
        flying.raw("ForgeData",forge.toString());
        WorldObjects.Actor older=new WorldObjects.Actor();
        older.type=modern.type; older.version="1.7.10"; older.payload=flying.toString();
        ActorNbt recovered=new ActorNbt(older,"1.20.1",ice);
        check(SnbtFields.parse(recovered.input()).has("inBlockState") && recovered.arrowAnchor==null,
                "Inactive native block state was lost or recreated an attachment");

        oldest.payload=OLD.replace("3.34d","2.91d");
        rejected(oldest,"1.20.1",ice);
        oldest.payload=OLD;
    }

    private static WorldObjects.Actor witnessed(String version,String payload,String state) throws Exception {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.uuid=java.util.UUID.randomUUID().toString();
        actor.type="minecraft:arrow"; actor.version=version; actor.payload=payload;
        actor.arrowAnchor=ActorArrowAnchor.witness(ActorArrowAnchor.read(payload,version),state);
        return actor;
    }

    private static void rejected(WorldObjects.Actor actor,String target,ActorArrowAnchor.Terrain terrain) throws Exception {
        try {
            new ActorNbt(actor,target,terrain);
        } catch (java.io.IOException | IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unverified embedded arrow became active for " + target + ": " + actor.payload);
    }

    private static void check(boolean condition,String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
