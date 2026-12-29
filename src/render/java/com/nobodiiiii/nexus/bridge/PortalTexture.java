package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.imageio.ImageIO;

/** A sprite sheet with its Minecraft tick schedule. Static textures keep their full extent. */
public final class PortalTexture {
    public final int width, height;
    public final boolean translucent, cutout, interpolate;
    private final BufferedImage image;
    private final int[] frames, endTicks;
    private final int columns, duration;

    PortalTexture(byte[] png,byte[] metadata,boolean legacy) throws IOException {
        image=ImageIO.read(new ByteArrayInputStream(png));
        if(image==null || image.getWidth()>4096 || image.getHeight()>16384
                || (long)image.getWidth()*image.getHeight()>16_777_216)
            throw new IOException("Invalid appearance image");
        JsonObject animation=animation(metadata);
        int sheetWidth=image.getWidth(), sheetHeight=image.getHeight();
        if(animation==null) {
            width=sheetWidth; height=sheetHeight; columns=1;
            frames=new int[]{0}; endTicks=new int[]{1}; duration=1; interpolate=false;
        } else {
            int w=integer(animation,"width",0), h=integer(animation,"height",0);
            int defaultSize=legacy ? sheetWidth : Math.min(sheetWidth,sheetHeight);
            width=w>0 ? w : h>0 && !legacy ? sheetWidth : defaultSize;
            height=h>0 ? h : w>0 && !legacy ? sheetHeight : defaultSize;
            if(sheetWidth%width!=0 || sheetHeight%height!=0) throw new IOException("Texture frames do not fit the sheet");
            columns=sheetWidth/width;
            int available=columns*(sheetHeight/height);
            int frameTime=integer(animation,"frametime",1);
            if(available>65536 || frameTime<1 || frameTime>1_000_000) throw new IOException("Invalid frame timing");
            JsonArray sequence=animation.has("frames") ? animation.getAsJsonArray("frames") : null;
            int size=sequence==null || sequence.size()==0 ? available : sequence.size();
            if(size>65536) throw new IOException("Too many texture frames");
            frames=new int[size]; endTicks=new int[size];
            long ticks=0;
            for(int i=0;i<size;i++) {
                JsonElement entry=sequence==null || sequence.size()==0 ? null : sequence.get(i);
                int index=entry==null ? i : entry.isJsonObject() ? integer(entry.getAsJsonObject(),"index",-1) : integer(entry);
                int time=entry!=null && entry.isJsonObject() ? integer(entry.getAsJsonObject(),"time",frameTime) : frameTime;
                if(index<0 || index>=available || time<1 || time>1_000_000 || (ticks+=time)>Integer.MAX_VALUE)
                    throw new IOException("Invalid texture frame");
                frames[i]=index; endTicks[i]=(int)ticks;
            }
            duration=(int)ticks;
            interpolate=animation.has("interpolate") && animation.get("interpolate").getAsBoolean();
        }
        boolean blend=false, transparent=false;
        if(image.getColorModel().hasAlpha()) {
            int[] row=new int[sheetWidth];
            for(int y=0;y<sheetHeight && !(blend && transparent);y++) {
                image.getRGB(0,y,sheetWidth,1,row,0,sheetWidth);
                for(int pixel:row) {
                    int alpha=pixel>>>24;
                    transparent|=alpha<255;
                    blend|=alpha>0 && alpha<255;
                }
            }
        }
        translucent=blend;
        cutout=transparent;
    }

    static JsonObject animation(byte[] metadata) throws IOException {
        if(metadata==null) return null;
        try {
            return new JsonParser().parse(new String(metadata,StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonObject("animation");
        } catch(RuntimeException invalid) { throw new IOException("Invalid texture metadata",invalid); }
    }

    private static int integer(JsonObject object,String key,int absent) throws IOException {
        return object.has(key) ? integer(object.get(key)) : absent;
    }

    private static int integer(JsonElement element) throws IOException {
        if(!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
            throw new IOException("Expected integer in texture metadata");
        try { return element.getAsBigDecimal().intValueExact(); }
        catch(ArithmeticException invalid) { throw new IOException("Expected integer in texture metadata",invalid); }
    }

    public boolean animated() {
        for(int i=1;i<frames.length;i++) if(frames[i]!=frames[0]) return true;
        return false;
    }

    public int frame(long tick) {
        int phase=(int)Math.floorMod(tick,(long)duration);
        int index=Arrays.binarySearch(endTicks,phase+1);
        return frames[index<0 ? -index-1 : index];
    }

    int[] pixels(int frame) {
        return image.getRGB(frame%columns*width,frame/columns*height,width,height,null,0,width);
    }

    byte[] firstPng(byte[] original) throws IOException {
        if(width==image.getWidth() && height==image.getHeight()) return original;
        int frame=frames[0];
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        ImageIO.write(image.getSubimage(frame%columns*width,frame/columns*height,width,height),"png",out);
        return out.toByteArray();
    }
}
