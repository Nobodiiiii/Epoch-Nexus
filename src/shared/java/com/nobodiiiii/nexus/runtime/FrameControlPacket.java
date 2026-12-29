package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.zone.ZoneCells;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One ordered frame update. Negative header lengths announce bounded binary
 * ownership attachments. Do not dispatch a camera until both maps have arrived. */
final class FrameControlPacket {
    static final int HEADER_BYTES = 96 * 1024;

    static void write(DataOutputStream out, JsonObject frame) throws IOException {
        var geometry = frame.getAsJsonObject("boxGeometry");
        String cells = null, retained = null;
        String generated=null;
        if (geometry != null && (geometry.has("singleBlocks") || geometry.has("generated"))) {
            // Keep the sender's snapshot intact for duplicate suppression.
            frame = frame.deepCopy();
            geometry = frame.getAsJsonObject("boxGeometry");
            if (geometry.has("singleBlocks")) cells = geometry.remove("singleBlocks").getAsString();
            if (geometry.has("generated")) generated=geometry.remove("generated").getAsString();
            if (geometry.has("retained")) retained = geometry.remove("retained").getAsString();
        }
        byte[] header = WorldJson.encode(frame);
        if (header.length > HEADER_BYTES) throw new IOException("Frame control exceeds byte budget");
        out.writeInt(cells == null && generated==null ? header.length : -header.length);
        out.write(header);
        if (generated!=null) {
            byte[] mask=Base64.getDecoder().decode(generated);
            if (mask.length==0 || mask.length>(8<<20)) throw new IOException("Frame terrain directory exceeds mount budget");
            out.writeInt(-mask.length);
            out.write(mask);
            if (cells==null) out.writeInt(0);
        }
        if (cells != null) {
            writeCells(out,cells);
            if (retained == null) out.writeInt(0);
            else if (retained.equals(cells)) out.writeInt(-1);
            else writeCells(out,retained);
        }
        out.flush();
    }

    private static void writeCells(DataOutputStream out, String cells) throws IOException {
        if (cells.length() > (ZoneCells.MAX_BINARY_BYTES + 2) / 3 * 4)
            throw new IOException("Frame ownership exceeds byte budget");
        byte[] raw = Base64.getDecoder().decode(cells);
        checkLength(raw.length);
        out.writeInt(raw.length);
        out.write(raw);
    }

    static JsonObject read(DataInputStream in) throws IOException {
        int n = in.readInt();
        int length = Math.abs(n);
        if (length < 2 || length > HEADER_BYTES) throw new IOException("Frame control exceeds byte budget");
        byte[] header = new byte[length];
        in.readFully(header);
        var frame = JsonParser.parseString(new String(header,StandardCharsets.UTF_8)).getAsJsonObject();
        var geometry = frame.getAsJsonObject("boxGeometry");
        if (geometry != null && (geometry.has("singleBlocks") || geometry.has("retained") || geometry.has("generated")))
            throw new IOException("Unexpected inline ownership");
        if (n < 0) {
            if (geometry == null || frame.has("cellChanges") || frame.has("columns"))
                throw new IOException("Missing or conflicting frame geometry");
            int bytes=in.readInt();
            if (bytes<0) {
                if (bytes<-(8<<20)) throw new IOException("Invalid frame terrain directory");
                byte[] mask=new byte[-bytes];
                in.readFully(mask);
                geometry.addProperty("generated",Base64.getEncoder().encodeToString(mask));
                bytes=in.readInt();
                if (bytes==0) return frame;
            }
            var cells = readCells(in,bytes);
            geometry.addProperty("singleBlocks",cells);
            int retained = in.readInt();
            if (retained != 0) geometry.addProperty("retained",retained == -1 ? cells : readCells(in,retained));
        }
        return frame;
    }

    private static String readCells(DataInputStream in,int n) throws IOException {
        checkLength(n);
        byte[] raw = new byte[n];
        in.readFully(raw);
        return Base64.getEncoder().encodeToString(raw);
    }

    private static void checkLength(int n) throws IOException {
        if (n < 1 || n > ZoneCells.MAX_BINARY_BYTES) throw new IOException("Invalid frame ownership size");
    }

    private FrameControlPacket() {}
}
