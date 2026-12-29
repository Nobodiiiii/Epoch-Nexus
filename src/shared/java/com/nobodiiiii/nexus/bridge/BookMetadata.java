package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** Native book pages and the filtered text that older editors cannot maintain. */
public final class BookMetadata {
    private static final String WRITTEN = "minecraft:written_book";
    private static final String FILTERS = "NexusBookFiltersV1";
    private static final String FILTERED_PAGES = "filtered_pages";
    private static final String FILTERED_TITLE = "filtered_title";

    private BookMetadata() {}

    public static boolean isBook(String id) { return WRITTEN.equals(id) || "minecraft:writable_book".equals(id); }

    public static String capture(String id, String raw, String source) throws IOException {
        if (!isBook(id)) return raw;
        if (!WRITTEN.equals(id) || !"1.7.10".equals(source)) return canonicalize(id, raw);
        SnbtFields tag = SnbtFields.parse(raw);
        if (tag.has("pages")) {
            List<String> converted = new ArrayList<>();
            for (String page : pages(tag)) converted.add(SignPayloads.legacyLiteral(page));
            writePages(tag, converted);
        }
        restoreFilters(id, tag);
        return tag.toString();
    }

    public static String canonicalize(String id, String raw) throws IOException {
        if (!isBook(id) || !raw.contains(FILTERS)) return raw;
        try {
            SnbtFields tag = SnbtFields.parse(raw);
            if (!tag.has(FILTERS)) return raw;
            restoreFilters(id, tag);
            return tag.toString();
        } catch (IOException malformed) {
            // Leave the full stack available to the envelope path if restoration is invalid.
            return raw;
        }
    }

    public static String project(String id, String raw, String target) throws IOException {
        if (!isBook(id)) return raw;
        try {
            SnbtFields tag = SnbtFields.parse(raw);
            restoreFilters(id, tag);
            boolean signed = WRITTEN.equals(id), literal = "1.7.10".equals(target);
            List<String> originals = pages(tag);
            List<String> projected = new ArrayList<>(originals.size());
            for (String page : originals) {
                String text = literal && signed ? ItemMetadata.plain(page) : page;
                if (text == null || text.length() > (literal ? 256 : 32767))
                    throw unsupported("Book page is unavailable in " + target);
                projected.add(fits(text));
            }
            if (tag.has("title")) {
                String title = fits(string(tag, "title"));
                if (signed && title.length() > (literal ? 16 : 32)) throw unsupported("Book title is too long");
            }
            if (tag.has("author")) fits(string(tag, "author"));
            if (signed && literal && tag.has("generation") && tag.integer("generation", 0) != 0)
                throw unsupported("1.7.10 cannot maintain a copied book's generation");
            checkFilters(tag, originals.size());
            if (!GameVersion.supports(target, GameVersion.Feature.FILTERED_BOOKS)) archiveFilters(id, tag, originals);
            if (literal && signed && tag.has("pages")) writePages(tag, projected);
            return tag.toString();
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Book metadata cannot be read in " + target, invalid);
        }
    }

    /** Literal pages do not need a player's or a level's context when a written book is opened. */
    public static boolean contextIndependent(String raw) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        for (String page : pages(tag)) if (ItemMetadata.plain(page) == null) return false;
        SnbtFields filtered = tag.compound(FILTERED_PAGES);
        for (String key : filtered.keys()) if (ItemMetadata.plain(string(filtered, key)) == null) return false;
        return true;
    }

    private static void checkFilters(SnbtFields tag, int pageCount) throws IOException {
        if (tag.has(FILTERED_TITLE)) {
            if (!tag.has("title")) throw unsupported("Filtered title has no source title");
            fits(string(tag, FILTERED_TITLE));
        }
        SnbtFields filtered = tag.compound(FILTERED_PAGES);
        for (String key : filtered.keys()) {
            if (index(key) >= pageCount) throw unsupported("Filtered page has no source page");
            if (fits(string(filtered, key)).length() > 32767) throw unsupported("Filtered page is too long");
        }
    }

    private static void archiveFilters(String id, SnbtFields tag, List<String> pages) throws IOException {
        if (!tag.has(FILTERED_TITLE) && !tag.has(FILTERED_PAGES)) return;
        SnbtFields archive = new SnbtFields();
        archive.put("Id", id);
        if (tag.has(FILTERED_TITLE)) {
            archive.raw("Title", entry(hash(string(tag, "title")), tag.raw(FILTERED_TITLE)).toString());
            tag.remove(FILTERED_TITLE);
        }
        if (tag.has(FILTERED_PAGES)) {
            SnbtFields filtered = tag.compound(FILTERED_PAGES), archived = new SnbtFields();
            List<String> hashes = pageHashes(id, pages);
            Map<String, Integer> occurrences = occurrences(hashes);
            String sequence = hash(String.join("/", hashes));
            for (String key : filtered.keys()) {
                String digest = hashes.get(index(key));
                SnbtFields pair = entry(digest, filtered.raw(key));
                // Identical pages cannot prove which copy kept the original filtered text after an edit.
                if (occurrences.get(digest) > 1) pair.put("Sequence", sequence);
                archived.raw(key, pair.toString());
            }
            archive.raw("Pages", archived.toString());
            tag.remove(FILTERED_PAGES);
        }
        tag.raw(FILTERS, archive.toString());
    }

    private static void restoreFilters(String id, SnbtFields tag) throws IOException {
        if (!tag.has(FILTERS)) return;
        SnbtFields archive = tag.compound(FILTERS);
        tag.remove(FILTERS);
        if (!id.equals(archive.get("Id"))) return;
        if (!tag.has(FILTERED_TITLE) && tag.has("title") && archive.has("Title")) {
            SnbtFields title = archive.compound("Title");
            if (hash(string(tag, "title")).equals(title.get("Source")))
                tag.put(FILTERED_TITLE, string(title, "Value"));
        }
        if (!tag.has(FILTERED_PAGES) && archive.has("Pages")) {
            SnbtFields archived = archive.compound("Pages"), restored = new SnbtFields();
            List<String> hashes = pageHashes(id, pages(tag));
            Map<String, Integer> occurrences = occurrences(hashes);
            String sequence = hash(String.join("/", hashes));
            for (String key : archived.keys()) {
                int index = index(key);
                if (index >= hashes.size()) continue;
                SnbtFields pair = archived.compound(key);
                String digest = hashes.get(index);
                boolean same = pair.has("Sequence") ? sequence.equals(pair.get("Sequence"))
                        : occurrences.get(digest) == 1;
                if (same && digest.equals(pair.get("Source"))) restored.put(key, string(pair, "Value"));
            }
            if (archived.empty() || !restored.empty()) tag.raw(FILTERED_PAGES, restored.toString());
        }
    }

    private static SnbtFields entry(String source, String raw) {
        SnbtFields pair = new SnbtFields();
        pair.put("Source", source);
        pair.raw("Value", raw);
        return pair;
    }

    private static List<String> pageHashes(String id, List<String> pages) {
        List<String> hashes = new ArrayList<>(pages.size());
        for (String page : pages) {
            String literal = WRITTEN.equals(id) ? ItemMetadata.plain(page) : page;
            hashes.add(hash(literal == null ? "J" + page : "T" + literal));
        }
        return hashes;
    }

    private static Map<String, Integer> occurrences(List<String> hashes) {
        Map<String, Integer> counts = new HashMap<>();
        for (String digest : hashes) counts.merge(digest, 1, Integer::sum);
        return counts;
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < value.length(); i++) {
                char unit = value.charAt(i);
                digest.update((byte) (unit >>> 8));
                digest.update((byte) unit);
            }
            return Base64.getEncoder().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static List<String> pages(SnbtFields tag) throws IOException {
        List<String> pages = new ArrayList<>();
        if (tag.has("pages")) for (String raw : SnbtFields.list(tag.raw("pages")))
            pages.add(string(SnbtFields.parse("{text:" + raw + "}"), "text"));
        return pages;
    }

    private static void writePages(SnbtFields tag, List<String> pages) {
        StringJoiner encoded = new StringJoiner(",", "[", "]");
        for (String page : pages) encoded.add(SnbtFields.quote(page));
        tag.raw("pages", encoded.toString());
    }

    private static String string(SnbtFields tag, String key) throws IOException {
        String raw = tag.raw(key);
        if (raw == null || !(raw.startsWith("\"") || raw.startsWith("'"))) throw new IOException("Invalid book field " + key);
        return tag.get(key);
    }

    private static int index(String key) throws IOException {
        try {
            int index = Integer.parseInt(key);
            if (index >= 0 && Integer.toString(index).equals(key)) return index;
        } catch (NumberFormatException ignored) {}
        throw new IOException("Invalid filtered book page index");
    }

    private static String fits(String value) {
        if (NbtStringParts.split(value).size() > 1) throw unsupported("Book text exceeds the native NBT string limit");
        return value;
    }

    private static IllegalArgumentException unsupported(String message) { return new IllegalArgumentException(message); }
}
