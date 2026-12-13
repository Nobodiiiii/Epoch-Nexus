package com.nobodiiiii.nexus.bridge;

import java.util.Collections;

public final class BookMetadataTest {
    private static final String SIGNED = "minecraft:written_book";
    private static final String EDITABLE = "minecraft:writable_book";

    public static void main(String[] args) throws Exception {
        String jsonLooking = "{\"text\":\"This is literal\"}";
        SnbtFields native17 = SnbtFields.parse("{title:'Old book',author:'Author'}");
        native17.raw("pages", "[" + SnbtFields.quote(jsonLooking) + "]");
        String portable = BookMetadata.capture(SIGNED, native17.toString(), "1.7.10");
        check(onlyPage(portable).equals(SignPayloads.legacyLiteral(jsonLooking)), "1.7 text that looks like JSON was parsed");
        check(onlyPage(BookMetadata.project(SIGNED, portable, "1.7.10")).equals(jsonLooking), "1.7 page did not return as literal text");
        verifyUnsupported(SIGNED, "{title:'Book',author:'Author',pages:['{\"text\":\"Rich\",\"bold\":true}']}", "1.7.10");
        verifyUnsupported(SIGNED, "{title:'Book',author:'Author',generation:1,pages:['{\"text\":\"Copy\"}']}", "1.7.10");
        verifyUnsupported(EDITABLE, "{pages:['" + String.join("", Collections.nCopies(257, "x")) + "']}", "1.7.10");
        verifyUnsupported(EDITABLE, "{pages:['" + String.join("", Collections.nCopies(24000, "书")) + "']}", "1.12.2");

        SnbtFields signed = SnbtFields.parse("{pages:['{\"text\":\"One\"}','{\"text\":\"Two\"}'],title:'Plain',author:'Author',resolved:1b}");
        signed.put("filtered_title", "Safe title");
        SnbtFields signedFilters = new SnbtFields();
        signedFilters.put("0", SignPayloads.legacyLiteral("Filtered one"));
        signedFilters.put("1", SignPayloads.legacyLiteral("Filtered two"));
        signed.raw("filtered_pages", signedFilters.toString());
        for (String target : new String[]{"1.7.10", "1.12.2", "1.16.5"}) {
            SnbtFields live = SnbtFields.parse(BookMetadata.project(SIGNED, signed.toString(), target));
            check(!live.has("filtered_pages") && !live.has("filtered_title"), "Unsupported filter remained active in " + target);
            SnbtFields unchanged = SnbtFields.parse(BookMetadata.capture(SIGNED, live.toString(), target));
            check(unchanged.compound("filtered_pages").toString().equals(signedFilters.toString()), "Unchanged filter lost through " + target);
            check("Safe title".equals(unchanged.get("filtered_title")), "Unchanged title filter lost");

            live.put("title", "Edited");
            String second = target.equals("1.7.10") ? "Two" : SignPayloads.legacyLiteral("Two");
            String first = target.equals("1.7.10") ? "Changed" : SignPayloads.legacyLiteral("Changed");
            live.raw("pages", "[" + SnbtFields.quote(first) + "," + SnbtFields.quote(second) + "]");
            SnbtFields changed = SnbtFields.parse(BookMetadata.capture(SIGNED, live.toString(), target));
            check(!changed.has("filtered_title"), "An old title filter was restored after editing");
            check(!changed.compound("filtered_pages").has("0"), "An old page filter was restored after editing");
            check(signedFilters.get("1").equals(changed.compound("filtered_pages").get("1")), "An unchanged page filter was lost");
        }

        String writable = "{pages:['a','a','b'],filtered_pages:{'0':'first','1':'second','2':'last'}}";
        SnbtFields duplicate = SnbtFields.parse(BookMetadata.project(EDITABLE, writable, "1.16.5"));
        check(SnbtFields.parse(BookMetadata.capture(EDITABLE, duplicate.toString(), "1.16.5"))
                .compound("filtered_pages").has("0"), "Unchanged duplicate pages lost their original filters");
        duplicate.raw("pages", "['a','b']");
        check(!SnbtFields.parse(BookMetadata.capture(EDITABLE, duplicate.toString(), "1.16.5")).has("filtered_pages"),
                "A duplicate or moved page acquired uncertain old text");
        duplicate.raw("filtered_pages", "{'0':'current'}");
        SnbtFields current = SnbtFields.parse(BookMetadata.canonicalize(EDITABLE, duplicate.toString()));
        check("current".equals(current.compound("filtered_pages").get("0")), "Old filter overrode a current field");
        check(!SnbtFields.parse(BookMetadata.capture(SIGNED,
                BookMetadata.project(EDITABLE, writable, "1.12.2"), "1.12.2")).has("filtered_pages"),
                "Signing a writable book carried old filters into a different format");

        SnbtFields malformed = SnbtFields.parse(BookMetadata.project(EDITABLE, writable, "1.12.2"));
        malformed.raw("pages", "[0]");
        check(BookMetadata.canonicalize(EDITABLE, malformed.toString()).equals(malformed.toString()),
                "Malformed carried book was changed before it could go into an envelope");
        verifyUnsupported(EDITABLE, malformed.toString(), "1.20.1");

        check(BookMetadata.contextIndependent(signed.toString()), "Plain written pages needed a world to open");
        check(!BookMetadata.contextIndependent("{pages:['{\"selector\":\"@p\"}']}"), "Contextual page was treated as a literal");
        check(BlockPayloads.containerSlots("minecraft:chiseled_bookshelf") == 6, "Shelf capacity changed");
        check(BlockPayloads.containerSlots("minecraft:lectern") == 0, "Lectern entered the Items-list path");
        String lectern = "{Name:'minecraft:lectern',Properties:{has_book:'true',facing:'east',powered:'false'}}";
        check(BlockPayloads.convert(lectern, "{id:'minecraft:chiseled_bookshelf',Items:[]}", "1.20.1").rejected,
                "Lectern accepted a bookshelf payload");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("minecraft:lectern", false, "", "1.16.5"),
                "Lectern state could bypass native validation");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, lectern, "1.18.2"),
                "Parked lectern did not retry its book validation");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("minecraft:chiseled_bookshelf", false, "", "1.20.1"),
                "Shelf could bypass native occupancy and tag validation");
    }

    private static String onlyPage(String tag) throws Exception {
        String page = SnbtFields.list(SnbtFields.parse(tag).raw("pages")).get(0);
        return SnbtFields.parse("{Page:" + page + "}").get("Page");
    }

    private static void verifyUnsupported(String id, String tag, String target) throws Exception {
        try {
            BookMetadata.project(id, tag, target);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Invalid book could operate in " + target);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
