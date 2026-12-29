package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** An author-facing inventory of named public states. It contains no level, tile or item data. */
public final class MappingCatalog {
    private static final Gson JSON = new Gson();
    private final MigrationRules.Environment environment;
    private final Map<String,Object> blocks = new TreeMap<>();

    public MappingCatalog(MigrationRules.Environment environment) { this.environment = environment; }

    public static String fingerprint(String version,String loader,Map<String,String> mods,Collection<String> names) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var part : List.of(version,loader.toLowerCase(Locale.ROOT),JSON.toJson(new TreeMap<>(mods)),
                    JSON.toJson(new TreeSet<>(names)))) {
                digest.update(part.getBytes(StandardCharsets.UTF_8));
                digest.update((byte)0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public void properties(String name,Map<String,Set<String>> schema,boolean blockEntity) {
        if (schema == null) return;
        var normalized = new TreeMap<String,Set<String>>();
        schema.forEach((key,values) -> normalized.put(key,new TreeSet<>(values)));
        blocks.put(name,Map.of("properties",normalized,"hasBlockEntity",blockEntity));
    }

    public void metadata(String name, int accepted, int blockEntity) {
        var normal = new ArrayList<Integer>();
        var privateStates = new ArrayList<Integer>();
        for (int i=0; i<16; i++) {
            if ((blockEntity & (1<<i)) != 0) privateStates.add(i);
            else if ((accepted & (1<<i)) != 0) normal.add(i);
        }
        blocks.put(name,Map.of("meta",normal,"blockEntityMeta",privateStates));
    }

    public CompletableFuture<String> export() {
        return CompletableFuture.supplyAsync(() -> {
            var directory = CompatibilityRules.directory().resolveSibling("exports");
            var path = directory.resolve(environment.version() + "-" + environment.loader() + ".json");
            try {
                if (!AtomicFiles.inside(path,directory)) throw new IOException("注册表导出路径无效");
                var root = AtomicFiles.objectOf("schema",2,"version",environment.version(),"loader",environment.loader(),
                    "registry",environment.registry(),"mods",JSON.toJsonTree(environment.mods()),"blocks",JSON.toJsonTree(blocks));
                AtomicFiles.atomicJson(path,root);
                return "已导出 " + blocks.size() + " 个方块的注册信息\n" + path;
            } catch (IOException failure) { throw new CompletionException(failure); }
        });
    }
}
