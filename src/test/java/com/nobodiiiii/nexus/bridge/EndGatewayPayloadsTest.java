package com.nobodiiiii.nexus.bridge;

public final class EndGatewayPayloadsTest {
    private static final String GATEWAY = "{Name:'minecraft:end_gateway'}";
    private static final String PORTAL = "{Name:'minecraft:end_portal'}";
    private static final String FULL = "{id:'minecraft:end_gateway',Age:4023L,ExitPortal:{X:-1028,Y:85,Z:2108},"
            + "ExactTeleport:1b,NexusEndGatewayCooldown:17}";
    private static final String CURRENT = "{id:'minecraft:end_gateway',Age:4080L}";

    public static void main(String[] args) throws Exception {
        BlockPayloads.Pair parked = BlockPayloads.convert(GATEWAY, FULL, "1.7.10");
        check(parked.rejected && GATEWAY.equals(parked.state) && FULL.equals(parked.payload),
                "1.7.10 lost original gateway state, exit or cooldown");
        for (String version : new String[] {"1.12.2", "1.16.5", "1.18.2", "1.20.1"}) {
            checkSamePayload(FULL, BlockPayloads.convert(GATEWAY, FULL, version));
            checkSamePayload(CURRENT, BlockPayloads.convert(GATEWAY, CURRENT, version));
            check(BlockPayloads.convert(GATEWAY, null, version).rejected, "Missing tile was treated as a newly unlinked gateway");
            check(BlockPayloads.convert(GATEWAY, "{id:'minecraft:end_portal'}", version).rejected,
                    "A separate End portal tile was activated as a gateway");
            check(BlockPayloads.cachedBlockEntityRequiresValidation(EndGatewayPayloads.ID, false, "", version),
                    "Native cache lost the runtime gateway format");
            check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, GATEWAY, version),
                    "A parked gateway could never retry its native reader");
        }
        check(!BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, GATEWAY, "1.7.10"),
                "Old same-version cache forced unsupported gateway reactivation");
        check(!BlockPayloads.convert(PORTAL, "{id:'minecraft:end_portal'}", "1.7.10").rejected,
                "The separate native End portal was treated as unavailable alongside the gateway");
    }

    private static void checkSamePayload(String payload, BlockPayloads.Pair pair) throws Exception {
        check(!pair.rejected && EndGatewayPayloads.ID.equals(SnbtFields.parse(pair.state).get("Name"))
                && SnbtFields.parse(payload).toString().equals(SnbtFields.parse(pair.payload).toString()),
                "Gateway state or typed payload changed before native verification");
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
