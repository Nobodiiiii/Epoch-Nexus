package com.nobodiiiii.nexus;

import com.google.gson.JsonParser;
import cpw.mods.modlauncher.api.ITransformer;
import net.minecraftforge.coremod.CoreModProvider;
import net.minecraftforge.forgespi.coremod.ICoreModFile;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarFile;

/** Register the shipped script with Forge, then apply its transformers to SRG classes offscreen. */
public final class LegacyHookAudit {
    private static Reader read(JarFile jar, String path) throws IOException {
        if (jar.getJarEntry(path) == null) throw new FileNotFoundException(path);
        return new InputStreamReader(jar.getInputStream(jar.getJarEntry(path)), StandardCharsets.UTF_8);
    }

    private static List<ITransformer<?>> register(JarFile mod) throws IOException {
        String path;
        try (Reader index = read(mod, "META-INF/coremods.json")) {
            path = new JsonParser().parse(index).getAsJsonObject().get("nexus_zones").getAsString();
        }
        CoreModProvider provider = new CoreModProvider();
        provider.addCoreMod(new ICoreModFile() {
            @Override public String getOwnerId() { return "epoch_nexus"; }
            @Override public Reader readCoreMod() throws IOException { return read(mod, path); }
            @Override public Path getPath() { return Paths.get(path); }
            @Override public Reader getAdditionalFile(String name) throws IOException { return read(mod, name); }
        });
        return provider.getCoreModTransformers();
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Map<String,byte[]> transformed = new LinkedHashMap<>();
        int calls = 0, movement = 0, command = 0, fullscreen = 0, borderless = 0, display = 0, selection = 0, waits = 0;
        int actorCalls = 0;
        int solidMarkers = 0, solidAnchors = 0, inputGuards = 0;
        try (JarFile jar = new JarFile(args[0]); JarFile mod = new JarFile(args[1])) {
            for (ITransformer<?> patch : register(mod)) {
                if (patch.targets().size() != 1) throw new AssertionError(patch.targets());
                ITransformer.Target target = patch.targets().iterator().next();
                if (target.getTargetType() != ITransformer.TargetType.CLASS) throw new AssertionError(target);
                String type = target.getClassName().replace('.','/');
                ClassNode cls = new ClassNode();
                try (InputStream in = jar.getInputStream(jar.getJarEntry(type + ".class"))) {
                    new ClassReader(in).accept(cls,0);
                }
                cls = ((ITransformer<ClassNode>)patch).transform(cls, null);
                int before = calls;
                for (MethodNode method : cls.methods) {
                    boolean changed = false;
                    for (AbstractInsnNode insn : method.instructions.toArray()) {
                        if (!(insn instanceof MethodInsnNode)) continue;
                        MethodInsnNode call = (MethodInsnNode)insn;
                        if (!call.owner.startsWith("com/nobodiiiii/nexus/")) continue;
                        if (call.name.equals("blocksInput")) {
                            if (method.instructions.getFirst() != call || call.getNext().getOpcode() != Opcodes.IFEQ
                                    || call.getNext().getNext().getOpcode() != Opcodes.RETURN)
                                throw new AssertionError("Local input guard must precede " + method.name);
                            inputGuards++;
                        }
                        if (call.name.equals("inputCondition")) {
                            if (!method.name.equals("func_213202_o")) throw new AssertionError(method.name);
                            waits++;
                        }
                        if (call.name.equals("canOpenWorld")) {
                            if (!method.name.equals("func_238191_a_") || !method.desc.equals("(Ljava/lang/String;)V")
                                    || method.instructions.getFirst().getNext()!=call
                                    || call.getNext().getOpcode()!=Opcodes.IFNE || call.getNext().getNext().getOpcode()!=Opcodes.RETURN)
                                throw new AssertionError("World selection must precede native server creation");
                            selection++;
                        }
                        if (call.name.equals("movementPacket")) {
                            if (!method.name.equals("func_147347_a") && !method.name.equals("func_147348_a"))
                                throw new AssertionError(method.name);
                            movement++;
                        }
                        if (call.name.equals("playerCommand")) {
                            if (!method.name.equals("func_147357_a")) throw new AssertionError(method.name);
                            command++;
                        }
                        if (call.name.equals("fullscreen")) {
                            if (!method.name.equals("func_198077_g")) throw new AssertionError(method.name);
                            fullscreen++;
                        }
                        if (call.name.equals("borderless")) {
                            if (!method.name.equals("func_198113_j")) throw new AssertionError(method.name);
                            borderless++;
                        }
                        if (call.name.equals("updateDisplay")) {
                            if (!method.name.equals("func_195542_b")) throw new AssertionError(method.name);
                            display++;
                        }
                        if (call.name.equals("markSolidLayer")) {
                            AbstractInsnNode dup = call.getPrevious();
                            if (!method.name.equals("func_228426_a_") || dup.getOpcode() != Opcodes.DUP
                                    || !(dup.getPrevious() instanceof MethodInsnNode)
                                    || !((MethodInsnNode)dup.getPrevious()).owner.equals("net/minecraft/client/renderer/RenderType"))
                                throw new AssertionError("Solid marker must preserve the native layer argument");
                            solidMarkers++;
                        }
                        if (call.name.equals("afterNativeTerrainLayer")) {
                            AbstractInsnNode draw = call.getPrevious();
                            if (!method.name.equals("func_228426_a_") || !(draw instanceof MethodInsnNode)
                                    || !((MethodInsnNode)draw).name.equals("func_228441_a_"))
                                throw new AssertionError("Solid anchor must follow the original terrain layer call");
                            solidAnchors++;
                        }
                        if (call.owner.endsWith("/NativeActors") || call.owner.endsWith("/ActorLink")
                                || call.owner.endsWith("/NativeActorEvents")) actorCalls++;
                        verify(mod, call);
                        calls++;
                        changed = true;
                    }
                    if (changed) new Analyzer<>(new BasicVerifier()).analyze(type,method);
                }
                if (calls == before) throw new AssertionError(type);
                ClassWriter writer = new ClassWriter(0);
                cls.accept(writer);
                transformed.put(type.replace('/','.'),writer.toByteArray());
            }
        }
        if (movement != 2 || command != 1 || fullscreen != 1 || borderless != 1 || display != 1
                || transformed.size() != 49 || actorCalls != 17 || inputGuards != 8 || calls - actorCalls - solidMarkers - solidAnchors - inputGuards != 215
                || selection != 1 || waits != 1
                || solidMarkers < 3 || solidMarkers != solidAnchors)
            throw new AssertionError(transformed.size() + " / " + calls);
        // Resolve all transformed classes against the production namespace in an isolated loader.
        // Requesting the declared methods forces JVM verification without running static initializers.
        List<java.net.URL> urls = new ArrayList<>();
        urls.add(new File(args[0]).toURI().toURL());
        urls.add(new File(args[1]).toURI().toURL());
        for (String path : System.getProperty("java.class.path").split(File.pathSeparator))
            urls.add(new File(path).toURI().toURL());
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(urls.toArray(new java.net.URL[0]),
                ClassLoader.getSystemClassLoader().getParent()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] code = transformed.get(name);
                return code == null ? super.findClass(name) : defineClass(name,code,0,code.length);
            }
        }) {
            for (String name : transformed.keySet()) Class.forName(name,false,loader).getDeclaredMethods();
        }
        System.out.println("PASS Forge 36 CoreMod registration, SRG transformations and JVM verification, "
            + transformed.size() + " classes, " + calls + " hook calls");
    }

    private static void verify(JarFile mod, MethodInsnNode hook) throws Exception {
        ClassNode cls = new ClassNode();
        try (InputStream in = mod.getInputStream(mod.getJarEntry(hook.owner + ".class"))) {
            new ClassReader(in).accept(cls,ClassReader.SKIP_CODE);
        }
        for (MethodNode method : cls.methods)
            if (method.name.equals(hook.name) && method.desc.equals(hook.desc)
                && (method.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) return;
        throw new AssertionError(hook.owner + "." + hook.name + hook.desc);
    }
}
