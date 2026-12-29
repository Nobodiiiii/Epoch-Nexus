package com.nobodiiiii.nexus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import java.net.URLClassLoader;
import java.net.URL;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.SimpleVerifier;
import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory;
import org.openjdk.nashorn.api.scripting.ScriptObjectMirror;

/** Exercise the packaged coremod against the 1.21.1 NeoForge-patched classes, without a game launch. */
public final class NeoHooksAudit {
    private static final Map<String,ClassNode> classes = new LinkedHashMap<>();
    private static ClassLoader installed;
    private static ClassNode load(String owner) {
        return classes.computeIfAbsent(owner.replace('.', '/'), key -> {
            try (var stream = installed != null && !key.startsWith("com/nobodiiiii/")
                    ? installed.getResourceAsStream(key + ".class")
                    : NeoHooksAudit.class.getResourceAsStream("/" + key + ".class")) {
                if (stream == null) throw new IllegalStateException("Missing " + key);
                ClassNode node = new ClassNode();
                new ClassReader(stream).accept(node, 0);
                return node;
            } catch (IOException error) { throw new IllegalStateException(error); }
        });
    }

    public static void main(String[] args) throws Exception {
        var engine = new NashornScriptEngineFactory().getScriptEngine(name ->
            name.startsWith("org.objectweb.asm.") || name.equals("net.neoforged.coremod.api.ASMAPI"));
        engine.eval(Files.readString(Path.of(args[0])));
        ScriptObjectMirror hooks = (ScriptObjectMirror)engine.eval("initializeCoreMod()");
        verify(hooks, "development");
        if (args.length > 1) {
            var urls = new URL[args.length - 1];
            for (int i = 1; i < args.length; i++) urls[i-1] = Path.of(args[i]).toUri().toURL();
            try (var loader = new URLClassLoader(urls, null)) {
                installed = loader;
                classes.clear();
                verify(hooks, "installed");
            } finally { installed = null; }
        }
    }

    private static int invocations(ClassNode type) {
        int count = 0;
        for (var method : type.methods)
            for (var node : method.instructions)
                if (node instanceof MethodInsnNode call && call.owner.startsWith("com/nobodiiiii/nexus/")) count++;
        return count;
    }

    // Session setup checks these runtime-visible annotations before accepting ownership.
    private static void requireFence(Class<?> owner, Class<?>... markers) {
        var node = load(Type.getInternalName(owner));
        for (var marker : markers) {
            var descriptor = Type.getDescriptor(marker);
            if (node.methods.stream().noneMatch(method -> method.visibleAnnotations != null
                    && method.visibleAnnotations.stream().anyMatch(a -> a.desc.equals(descriptor))))
                throw new AssertionError("Missing runtime fence on " + node.name + " " + descriptor);
        }
    }

    /** Native frame calls serve as ordered injection anchors for renderer extensions. */
    private static void verifyFrameCalls() {
        var tick = load("net/minecraft/client/Minecraft").methods.stream().filter(m -> m.name.equals("runTick")
            && m.desc.equals("(Z)V")).findFirst().orElseThrow();
        var anchors = Map.of(
            "clear", "com/mojang/blaze3d/systems/RenderSystem.clear(IZ)V",
            "bindWrite", "com/mojang/blaze3d/pipeline/RenderTarget.bindWrite(Z)V",
            "render", "net/minecraft/client/renderer/GameRenderer.render(Lnet/minecraft/client/DeltaTracker;Z)V",
            "blitToScreen", "com/mojang/blaze3d/pipeline/RenderTarget.blitToScreen(II)V",
            "updateDisplay", "com/mojang/blaze3d/platform/Window.updateDisplay()V",
            "limitDisplayFPS", "com/mojang/blaze3d/systems/RenderSystem.limitDisplayFPS(I)V");
        var events = new java.util.ArrayList<String>();
        for (var insn : tick.instructions) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneFramePresenter")
                    || (call.owner + "." + call.name + call.desc).equals(anchors.get(call.name)))
                events.add(call.name);
        }
        if (!events.equals(java.util.List.of("clear", "prepareFrame", "bindWrite", "beginRender", "render",
                "endRender", "endRender", "prepareBlit", "blitToScreen", "scheduleSwap", "updateDisplay",
                "afterSwap", "shouldLimit", "limitDisplayFPS")))
            throw new AssertionError("Wrong native frame hooks " + events);
    }

    private static void requireNativeCall(String owner, String method, String desc, String target) {
        var source = load(owner).methods.stream().filter(m -> m.name.equals(method) && m.desc.equals(desc))
            .findFirst().orElseThrow();
        int count = 0;
        for (var insn : source.instructions)
            if (insn instanceof MethodInsnNode call && target.equals(call.owner + "." + call.name + call.desc)) count++;
        if (count != 1) throw new AssertionError(owner + "." + method + " has " + count + " calls to " + target);
    }

    private static void verifyWorldCamera() {
        var renderer = load("net/minecraft/client/renderer/GameRenderer");
        var render = renderer.methods.stream().filter(m -> m.name.equals("renderLevel")
            && m.desc.equals("(Lnet/minecraft/client/DeltaTracker;)V")).findFirst().orElseThrow();
        var events = new java.util.ArrayList<String>();
        for (var insn : render.instructions) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("net/minecraft/client/Camera")
                && java.util.Set.of("setup", "rotation", "getPosition").contains(call.name)
                || call.owner.equals(renderer.name) && java.util.Set.of("getFov", "resetProjectionMatrix").contains(call.name)
                || call.owner.equals("com/nobodiiiii/nexus/ZoneNativeCamera")
                && java.util.Set.of("afterSetup", "afterFov", "projection", "align").contains(call.name))
                events.add(call.name);
        }
        if (!events.equals(java.util.List.of("setup", "afterSetup", "getFov", "afterFov", "projection",
                "resetProjectionMatrix", "rotation", "getPosition", "align")))
            throw new AssertionError("Wrong world camera hook order " + events);
    }

    private static void verify(ScriptObjectMirror hooks, String label) throws Exception {
        var failures = new java.util.ArrayList<String>();
        var called = new HashSet<String>();
        int applied = 0;
        for (String id : hooks.keySet()) {
            var hook = (ScriptObjectMirror)hooks.get(id);
            var target = (ScriptObjectMirror)hook.get("target");
            boolean method = target.get("type").equals("METHOD");
            String owner = target.get(method ? "class" : "name").toString();
            String name = String.valueOf(target.get("methodName"));
            String desc = String.valueOf(target.get("methodDesc"));
            try {
                var type = load(owner);
                Object input = type;
                if (method) {
                    var match = type.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst();
                    if (match.isEmpty()) throw new AssertionError("missing " + name + desc);
                    input = match.get();
                }
                int before = invocations(type);
                hook.callMember("transformer", input);
                if (invocations(type) <= before) throw new AssertionError("no Nexus invocation added");
                for (var m : type.methods) {
                    if (method && m != input) continue;
                    for (var i : m.instructions) {
                        if (!(i instanceof MethodInsnNode call) || !call.owner.startsWith("com/nobodiiiii/nexus/")) continue;
                        String site = call.owner + "." + call.name + call.desc;
                        if (!called.add(site)) continue;
                        var utility = load(call.owner);
                        if ((utility.access & org.objectweb.asm.Opcodes.ACC_PUBLIC) == 0)
                            throw new AssertionError("inaccessible hook owner " + site);
                        while (utility.methods.stream().noneMatch(candidate -> candidate.name.equals(call.name) && candidate.desc.equals(call.desc))
                               && utility.superName.startsWith("com/nobodiiiii/nexus/")) utility = load(utility.superName);
                        int flags = org.objectweb.asm.Opcodes.ACC_PUBLIC;
                        boolean isStatic = call.getOpcode() == org.objectweb.asm.Opcodes.INVOKESTATIC;
                        if (utility.methods.stream().noneMatch(candidate -> candidate.name.equals(call.name)
                                && candidate.desc.equals(call.desc) && (candidate.access & flags) == flags
                                && java.lang.reflect.Modifier.isStatic(candidate.access) == isStatic))
                            throw new AssertionError("missing or incompatible public hook " + site);
                    }
                    new Analyzer<>(new SimpleVerifier()).analyze(type.name, m);
                }
                applied++;
            } catch (Throwable problem) {
                failures.add(id + " " + owner + " " + problem);
            }
        }
        System.out.println("NeoForge " + label + " coremods: " + applied + "/" + hooks.size() + " transforms, " + called.size() + " bindings");
        if (!failures.isEmpty()) throw new AssertionError(String.join("\n", failures));
        verifyFrameCalls();
        requireNativeCall("net/minecraft/client/MouseHandler", "turnPlayer", "(D)V",
            "net/minecraft/client/player/LocalPlayer.turn(DD)V");
        requireNativeCall("com/mojang/blaze3d/vertex/VertexBuffer", "draw", "()V",
            "com/mojang/blaze3d/systems/RenderSystem.drawElements(III)V");
        requireNativeCall("com/mojang/blaze3d/systems/RenderSystem", "drawElements", "(III)V",
            "com/mojang/blaze3d/platform/GlStateManager._drawElements(IIIJ)V");
        System.out.println("PASS " + label + " native frame, turn and draw injection points and presentation order");
        verifyWorldCamera();
        System.out.println("PASS " + label + " camera setup, world FOV, projection and culling order");
        requireFence(net.minecraft.server.level.ServerLevel.class, ZoneTicketManager.NativeTickFence.class,
            ZoneTicketManager.NativeEntityFence.class);
        requireFence(net.minecraft.world.level.chunk.LevelChunk.class, ZoneTicketManager.NativeMutationFence.class,
            ZoneTicketManager.NativeTileLookupFence.class, ZoneTicketManager.NativeTileTickFence.class);
        requireFence(net.minecraft.world.level.block.entity.HopperBlockEntity.class, ZoneTicketManager.NativeContainerLookupFence.class);
        requireFence(net.minecraft.server.level.ServerPlayer.class, ZoneObserverSession.NativeObserverTickFence.class);
        requireFence(net.minecraft.client.server.IntegratedPlayerList.class, ZoneObserverSession.NativeObserverSaveFence.class);
        requireFence(net.minecraft.network.Connection.class, ZoneServerWake.PacketFence.class);
        requireFence(net.minecraft.network.protocol.PacketUtils.class, ZoneServerWake.PacketFence.class);
        requireFence(net.neoforged.neoforge.capabilities.BlockCapability.class, ModernPlatform.CapabilityFence.class);
        System.out.println("PASS " + label + " world, observer, packet and capability guards");
    }
}
