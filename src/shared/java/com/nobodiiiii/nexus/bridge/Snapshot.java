package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Player and world settings at a published terrain revision. */
public final class Snapshot {
    public int schema = 3;
    public String version = "";
    public String dimension = "minecraft:overworld";
    public String sourceInstance = "";
    public int x0, z0, sizeX = 16, sizeZ = 16;
    public double x, y, z;
    public float yaw, pitch;
    public long gameTime, dayTime;
    public String inventory = "[]";
    public int selectedSlot;
    public String playerUuid;
    public String playerPearlImpact;
    public Boolean playerAlive;
    public PearlDeath playerPearlDeath;
    public WorldExtras extras;
    public WorldProfile settings;
    public Map<String,String> playerExtensions = new TreeMap<>();
    public String vehicleId;
    public boolean sleeping;
    public int[] bed;

    /** A native lethal pearl result and whether Forge accepted the death callback. */
    public static final class PearlDeath {
        public final String projectile;
        public final Integer ticks;
        public final Boolean removed,deathAccepted;
        public final String experienceStage;
        public final Boolean experienceDropped;

        private PearlDeath(UUID projectile,int ticks,boolean removed,boolean deathAccepted,String experienceStage,Boolean experienceDropped) {
            this.projectile=projectile.toString(); this.ticks=ticks;
            this.removed=removed; this.deathAccepted=deathAccepted;
            this.experienceStage=experienceStage;
            this.experienceDropped=experienceDropped;
        }
    }

    public void capturePearlDeath(UUID projectile,int deathTicks,boolean removed) throws IOException {
        capturePearlDeath(projectile,deathTicks,removed,true);
    }

    public void capturePearlDeath(UUID projectile,int deathTicks,boolean removed,boolean deathAccepted) throws IOException {
        capturePearlDeath(projectile,deathTicks,removed,deathAccepted,null);
    }

    public void capturePearlDeath(UUID projectile,int deathTicks,boolean removed,boolean deathAccepted,String experienceStage) throws IOException {
        capturePearlDeath(projectile,deathTicks,removed,deathAccepted,experienceStage,null);
    }

    public void capturePearlDeath(UUID projectile,int deathTicks,boolean removed,boolean deathAccepted,String experienceStage,
            Boolean experienceDropped) throws IOException {
        playerAlive=false;
        playerPearlDeath=new PearlDeath(projectile,deathTicks,removed,deathAccepted,experienceStage,experienceDropped);
        validatePlayerLife();
    }

    public void requirePearlPlayer(UUID current) throws IOException {
        if ((playerPearlImpact!=null || playerPearlDeath!=null) && (current==null || !current.toString().equals(playerUuid)))
            throw new IOException("Player pearl checkpoint belongs to a different player");
    }

    public void requirePearlDeathVersion(String target) throws IOException {
        if (playerPearlDeath==null) return;
        if (!playerPearlDeath.projectile.equals(playerPearlImpact)) throw new IOException("Player death has no committed pearl receipt");
        if (!version.equals(target)) throw new IOException("Player pearl death requires its original native version");
    }
    public static String extensionOwner(String version) {
        return version + "/" + System.getProperty("nexus.instanceId", version);
    }
    public int minChunkX() { return Math.floorDiv(x0, 16); }
    public int minChunkZ() { return Math.floorDiv(z0, 16); }
    public int maxChunkX() { return Math.floorDiv(x0 + sizeX - 1, 16); }
    public int maxChunkZ() { return Math.floorDiv(z0 + sizeZ - 1, 16); }

    public void validate() throws IOException {
        if (schema != 3) throw new IOException("Unsupported snapshot schema " + schema);
        if (extras == null || settings == null) throw new IOException("Missing checkpoint environment or world settings");
        if (sizeX != 16 || sizeZ != 16 || x0 % 16 != 0 || z0 % 16 != 0)
            throw new IOException("Checkpoint requires one aligned arrival column");
        settings.validate();
        if (sleeping && (bed == null || bed.length != 3)) throw new IOException("Sleeping player has no bed position");
        if (vehicleId != null) try { UUID.fromString(vehicleId); }
        catch (IllegalArgumentException bad) { throw new IOException("Invalid player vehicle UUID", bad); }
        if (playerExtensions == null || playerExtensions.size() > 256) throw new IOException("Invalid player extension table");
        long bytes = 0;
        for (String value : playerExtensions.values()) {
            if (value == null || (bytes += value.length()) > 16L*1024*1024) throw new IOException("Oversized player extensions");
        }
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Float.isFinite(yaw) || !Float.isFinite(pitch))
            throw new IOException("Non-finite player camera");
        try {
            if (playerUuid == null || !UUID.fromString(playerUuid).toString().equals(playerUuid)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid snapshot player UUID", bad); }
        if (playerPearlImpact!=null) try {
            if (!UUID.fromString(playerPearlImpact).toString().equals(playerPearlImpact)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid snapshot player pearl identity", bad); }
        validatePlayerLife();
        if (selectedSlot < 0 || selectedSlot > 8) throw new IOException("Invalid selected slot");
        extras.validate();
    }

    private void validatePlayerLife() throws IOException {
        if (playerAlive==null || extras==null || extras.player==null || playerUuid==null) throw new IOException("Player life state needs a native checkpoint");
        SnbtFields player=SnbtFields.parse(extras.player);
        String raw=player.raw("Health");
        float health;
        try {
            if (raw==null || !raw.matches("[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?[fF]"))
                throw new NumberFormatException();
            health=Float.parseFloat(raw.substring(0,raw.length()-1));
        } catch (NumberFormatException bad) { throw new IOException("Invalid native player health tag",bad); }
        if (!Float.isFinite(health) || health<0 || !Boolean.valueOf(health>0).equals(playerAlive))
            throw new IOException("Player health differs from the native life state");
        PearlDeath death=playerPearlDeath;
        if (death==null) return;
        String ticks=player.raw("DeathTime");
        try {
            if (health!=0 || sleeping || vehicleId!=null || death.ticks==null || death.ticks<0
                    || death.removed==null || death.deathAccepted==null || death.ticks>Short.MAX_VALUE && !death.removed
                    || death.projectile==null || !UUID.fromString(death.projectile).toString().equals(death.projectile)
                    || ticks==null || !ticks.matches("-?[0-9]+[sS]") || player.integer("DeathTime",0)!=death.ticks.shortValue())
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid retained native pearl death state",bad); }
        String stage=death.experienceStage;
        boolean delayed="1.7.10".equals(version) || "1.12.2".equals(version);
        boolean settled="settled".equals(stage), immediate="immediate".equals(stage);
        if (stage!=null && !("pending".equals(stage) && delayed && death.ticks<20 && !death.removed
                || settled && delayed && death.ticks>=20
                || immediate && Arrays.asList("1.16.5","1.18.2","1.20.1","1.21.1").contains(version))
                || death.experienceDropped!=null && !settled && !immediate)
            throw new IOException("Invalid retained native pearl death experience stage");
    }
}
