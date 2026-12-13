package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;

/** Validates root coordinates and ordered passenger UUIDs from a native entity snapshot. */
public final class ActorTreeIdentity {
    static final String RIDING="Riding", PASSENGERS="Passengers";

    public final ChunkKey column;
    public final double x, y, z;
    public final Set<UUID> members;
    private final Node root;

    private ActorTreeIdentity(double x, double y, double z, Set<UUID> members, Node root) {
        this.column = ChunkKey.at(x, z);
        this.x = x;
        this.y = y;
        this.z = z;
        this.members = Collections.unmodifiableSet(new LinkedHashSet<>(members));
        this.root = root;
    }

    public boolean sameRidingTree(ActorTreeIdentity other) {
        return other != null && sameTopology(root, other.root);
    }

    public boolean acceptsPlayerSeat(UUID vehicle, int seat, UUID player) {
        if (seat < 0 || members.contains(player)) return false;
        List<Node> remaining = new ArrayList<>();
        remaining.add(root);
        boolean found = false;
        for (int i = 0; i < remaining.size(); i++) {
            Node member = remaining.get(i);
            String type = member.type;
            if (type.equalsIgnoreCase("player") || type.equalsIgnoreCase("minecraft:player")) return false;
            if (member.uuid.equals(vehicle)) found = seat <= member.passengers.size();
            remaining.addAll(member.passengers);
        }
        return found;
    }

    static final class Node {
        final UUID uuid;
        final SnbtFields tag;
        final String type;
        final List<Node> passengers=new ArrayList<>();

        Node(UUID uuid,SnbtFields tag,String type) {
            this.uuid=uuid;
            this.tag=tag;
            this.type=type;
        }
    }

    /** Inspects the same native payload used by projection, including the full passenger UUID set. */
    public static ActorTreeIdentity parse(String uuid, String version, String payload) throws IOException {
        Map<UUID,Node> members = new LinkedHashMap<>();
        Node bottom = read(SnbtFields.parse(payload), legacy(version), members);
        Node root = legacy(version) ? top(bottom) : bottom;
        if (!root.uuid.toString().equals(uuid)) throw new IOException("Riding tree source root UUID differs from record");
        List<String> position = SnbtFields.list(root.tag.raw("Pos"));
        if (position.size() != 3) throw new IOException("Missing riding root position");
        try {
            double y = Double.parseDouble(position.get(1));
            if (!Double.isFinite(y)) throw new IllegalArgumentException("Invalid riding root height");
            return new ActorTreeIdentity(Double.parseDouble(position.get(0)), y, Double.parseDouble(position.get(2)), members.keySet(), root);
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid riding root position", invalid); }
    }

    static boolean legacy(String version) { return "1.7.10".equals(version); }

    static Node read(SnbtFields tag,boolean legacy,Map<UUID,Node> members) throws IOException {
        if (tag.has(legacy?PASSENGERS:RIDING)) throw new IOException("Unexpected riding tree encoding");
        UUID uuid=uuid(tag);
        String type=tag.get("id");
        if (type.isEmpty() || members.containsKey(uuid))
            throw new IOException("Missing entity identity or duplicate UUID in riding tree");
        SnbtFields detached=tag.copy();
        detached.remove(RIDING);
        detached.remove(PASSENGERS);
        Node node=new Node(uuid,detached,type);
        members.put(uuid,node);
        if (legacy) {
            Node bottom=node, rider=node;
            SnbtFields next=tag;
            while (next.has(RIDING)) {
                next=next.compound(RIDING);
                SnbtFields mount=next.copy();
                mount.remove(RIDING);
                bottom=read(mount,true,members);
                bottom.passengers.add(rider);
                rider=bottom;
            }
            return bottom;
        }
        if (tag.has(PASSENGERS)) for (String passenger:SnbtFields.list(tag.raw(PASSENGERS)))
            node.passengers.add(read(SnbtFields.parse(passenger),false,members));
        return node;
    }

    private static UUID uuid(SnbtFields tag) throws IOException {
        if (tag.has("UUID") && !tag.has("UUIDMost") && !tag.has("UUIDLeast"))
            return uuidArray(tag.raw("UUID"));
        if (!tag.has("UUID") && tag.has("UUIDMost") && tag.has("UUIDLeast")) {
            try {
                String most=tag.raw("UUIDMost"), least=tag.raw("UUIDLeast");
                if (most.matches("[-+]?[0-9]+[lL]") && least.matches("[-+]?[0-9]+[lL]"))
                    return new UUID(Long.parseLong(most.substring(0,most.length()-1)),
                            Long.parseLong(least.substring(0,least.length()-1)));
            } catch (NumberFormatException invalid) {
                throw new IOException("Invalid riding member UUID",invalid);
            }
        }
        throw new IOException("Missing or ambiguous riding member UUID");
    }

    static ChunkKey column(Node node) throws IOException {
        List<String> pos=SnbtFields.list(node.tag.raw("Pos"));
        if (pos.size()!=3) throw new IOException("Missing riding root position");
        try {
            return ChunkKey.at(Double.parseDouble(pos.get(0)),Double.parseDouble(pos.get(2)));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid riding root position",invalid);
        }
    }

    static Node top(Node bottom) throws IOException {
        Node node=bottom;
        while (!node.passengers.isEmpty()) {
            if (node.passengers.size()!=1) throw new IOException("Minecraft 1.7.10 can only store a single riding chain");
            node=node.passengers.get(0);
        }
        return node;
    }

    static boolean sameTopology(Node a,Node b) {
        if (!a.uuid.equals(b.uuid) || a.passengers.size()!=b.passengers.size()) return false;
        for (int i=0;i<a.passengers.size();i++)
            if (!sameTopology(a.passengers.get(i),b.passengers.get(i))) return false;
        return true;
    }

    static UUID uuidArray(String raw) throws IOException {
        if (raw == null || !raw.matches("\\[I;\\s*-?[0-9]+(?:\\s*,\\s*-?[0-9]+){3}\\s*\\]"))
            throw new IOException("Invalid native entity UUID");
        String[] ints = raw.substring(3, raw.length() - 1).split(",");
        try {
            return new UUID(uuidHalf(ints[0], ints[1]), uuidHalf(ints[2], ints[3]));
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid native entity UUID", invalid);
        }
    }

    private static long uuidHalf(String high, String low) {
        return (long) Integer.parseInt(high.trim()) << 32 | Integer.toUnsignedLong(Integer.parseInt(low.trim()));
    }

}
