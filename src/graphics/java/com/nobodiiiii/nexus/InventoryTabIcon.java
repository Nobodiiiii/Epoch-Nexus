package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AppearanceTexture;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.NexusLog;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.zip.ZipFile;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** One immutable tab texture per game version. Vanilla artwork stays in its original client JAR. */
enum InventoryTabIcon {
    ACACIA(GameVersion.CLASSIC),
    GRASS(GameVersion.COLOR),
    SHROOMLIGHT(GameVersion.NETHER),
    AMETHYST(GameVersion.CAVES),
    CHERRY(GameVersion.TRAILS),
    TRIAL_SPAWNER(GameVersion.TRIALS);

    static final int SIZE = 96, DISPLAY = 16;
    // Vanilla block/block.json GUI transform: 0.625 scale, 30° pitch, 225° yaw.
    private static final double EDGE = SIZE * 0.625;
    private static final double DX = EDGE / Math.sqrt(2), DY = DX / 2, HEIGHT = EDGE * Math.cos(Math.toRadians(30));
    // 1.12.2 inventory tint comes from ColorizerGrass.getGrassColor(0.5, 1.0),
    // pixel (127, 127) in that client's textures/colormap/grass.png.
    private static final int GRASS_TINT = 0x7cbd6b, WHITE = 0xffffff;
    private final String version;
    private volatile int[] pixels;

    InventoryTabIcon(GameVersion game) {
        version = game.id();
    }

    static InventoryTabIcon forVersion(String version) {
        for (var icon : values()) if (icon.version.equals(version)) return icon;
        return null;
    }

    int[] pixels() { return pixels; }

    // Prepare before opening a world, including targets that have not joined the session yet.
    static void prepare(Path game) {
        if (!Features.HANDOFF_MANUAL && !Features.LEGACY_INVENTORY) return;
        Path parent = game.toAbsolutePath().normalize().getParent();
        Path versions = parent != null && parent.endsWith("versions") ? parent : game.resolve("versions");
        CompletableFuture.runAsync(() -> {
            var pending = EnumSet.allOf(InventoryTabIcon.class);
            if (!Files.isDirectory(versions)) {
                NexusLog.WARNING.log("Cannot locate game textures for inventory tabs in " + versions);
                return;
            }
            try (var profiles = Files.newDirectoryStream(versions)) {
                for (var profile : profiles) {
                    Path jar = profile.resolve(profile.getFileName() + ".jar");
                    if (!Files.isDirectory(profile, NOFOLLOW_LINKS) || !Files.isRegularFile(jar, NOFOLLOW_LINKS)) continue;
                    try (var archive = new ZipFile(jar.toFile())) {
                        for (var it = pending.iterator(); it.hasNext();) {
                            if (it.next().load(archive)) it.remove();
                        }
                        if (pending.isEmpty()) return;
                    } catch (IOException | RuntimeException failure) {
                        NexusLog.WARNING.log("Cannot load inventory tab artwork from " + profile, failure);
                    }
                }
                NexusLog.INFO.log("Using version labels for missing inventory artwork " + pending);
            } catch (IOException | RuntimeException failure) {
                NexusLog.WARNING.log("Cannot locate inventory tab artwork", failure);
            }
        });
    }

    private boolean load(ZipFile archive) throws IOException {
        // Keep every layer of an item model in the same client archive.
        switch (this) {
            case ACACIA -> {
                var top = texture(archive, "blocks/log_acacia_top", 0xa1a3d827L);
                if (top == null) return false;
                var side = texture(archive, "blocks/log_acacia", 0xa85d399dL);
                if (side == null) return false;
                pixels = render(top, side, null, null, WHITE);
            }
            case SHROOMLIGHT, AMETHYST -> {
                var block = this == SHROOMLIGHT ? texture(archive, "block/shroomlight", 0x56c8cf16L)
                    : texture(archive, "block/amethyst_block", 0x3a9a735bL);
                if (block == null) return false;
                pixels = render(block, block, null, null, WHITE);
            }
            case GRASS -> {
                var top = texture(archive, "blocks/grass_top", 0x6c5e9901L);
                if (top == null) return false;
                var side = texture(archive, "blocks/grass_side", 0xc243e2e8L);
                var overlay = texture(archive, "blocks/grass_side_overlay", 0x24cc6045L);
                if (side == null || overlay == null) return false;
                pixels = render(top, side, null, overlay, GRASS_TINT);
            }
            case CHERRY -> {
                var leaves = texture(archive, "block/cherry_leaves", 0x3f0282d1L);
                if (leaves == null) return false;
                pixels = render(leaves, leaves, leaves, null, WHITE);
            }
            case TRIAL_SPAWNER -> {
                var top = texture(archive, "block/trial_spawner_top_inactive", 0x6b129c58L);
                if (top == null) return false;
                var side = texture(archive, "block/trial_spawner_side_inactive", 0xfbcd62ddL);
                var bottom = texture(archive, "block/trial_spawner_bottom", 0xbd62d974L);
                if (side == null || bottom == null) return false;
                pixels = render(top, side, bottom, null, WHITE);
            }
        }
        return true;
    }

    // ZIP entry CRCs distinguish original PNG revisions even when a later game reuses the path.
    private static AppearanceTexture texture(ZipFile archive, String path, long crc) throws IOException {
        var entry = archive.getEntry("assets/minecraft/textures/" + path + ".png");
        if (entry == null || entry.getCrc() != crc || entry.getSize() > 4096) return null;
        try (var stream = archive.getInputStream(entry)) {
            return new AppearanceTexture(stream.readNBytes(4096));
        }
    }

    // Project at twice the output resolution. The interior shows through the leaves and cage.
    private static int[] render(AppearanceTexture top, AppearanceTexture side, AppearanceTexture bottom,
                                AppearanceTexture overlay, int tint) {
        var cube = new BufferedImage(SIZE * 2, SIZE * 2, BufferedImage.TYPE_INT_ARGB_PRE);
        var g = cube.createGraphics();
        try {
            g.scale(2, 2);
            g.translate(SIZE / 2.0, (SIZE - HEIGHT) / 2);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            if (bottom != null && (side.cutout || top.cutout)) {
                face(g, side, -DX, 0, DX, -DY, 0, HEIGHT, WHITE, 0.62);
                face(g, side, 0, -DY, DX, DY, 0, HEIGHT, WHITE, 0.55);
                face(g, bottom, 0, HEIGHT - DY, DX, DY, -DX, DY, WHITE, 0.48);
            }
            sides(g, side, WHITE);
            if (overlay != null) sides(g, overlay, tint);
            face(g, top, DX, 0, -DX, DY, -DX, -DY, tint, 1.0);
        } finally {
            g.dispose();
        }
        var icon = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        g = icon.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(cube, 0, 0, SIZE, SIZE, null);
        } finally {
            g.dispose();
        }
        return icon.getRGB(0, 0, SIZE, SIZE, null, 0, SIZE);
    }

    private static void sides(Graphics2D g, AppearanceTexture source, int tint) {
        face(g, source, -DX, 0, DX, DY, 0, HEIGHT, tint, 0.86);
        face(g, source, 0, DY, DX, -DY, 0, HEIGHT, tint, 0.70);
    }

    private static void face(Graphics2D g, AppearanceTexture source, double x, double y, double ux, double uy,
                             double vx, double vy, int tint, double light) {
        var face = new BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_ARGB);
        for (int j = 0; j < source.height; j++) for (int i = 0; i < source.width; i++) {
            int p = source.argb(i, j);
            int r = (int)((p >> 16 & 255) * (tint >> 16 & 255) / 255 * light);
            int green = (int)((p >> 8 & 255) * (tint >> 8 & 255) / 255 * light);
            int b = (int)((p & 255) * (tint & 255) / 255 * light);
            face.setRGB(i, j, (p & 0xff000000) | r << 16 | green << 8 | b);
        }
        var transform = new AffineTransform(ux / source.width, uy / source.width,
            vx / source.height, vy / source.height, x, y);
        g.drawImage(face, transform, null);
    }
}
