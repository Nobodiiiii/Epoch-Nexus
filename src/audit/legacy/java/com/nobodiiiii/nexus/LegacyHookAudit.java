package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import java.io.*;
import java.util.*;
import java.util.jar.JarFile;

/** Inspect the real patched and SRG game binaries without starting a game, display, or login. */
public final class LegacyHookAudit {
    private static final String ROOT = "com/nobodiiiii/nexus/";
    private static final String[] CLASSES = {
        "client.Minecraft", "client.renderer.EntityRenderer", "client.gui.GuiScreen", "client.gui.inventory.GuiContainer",
        "client.renderer.entity.RenderManager", "client.renderer.tileentity.TileEntityRendererDispatcher",
        "world.World", "world.WorldServer", "world.chunk.Chunk", "world.ChunkCache", "entity.Entity", "entity.player.EntityPlayerMP",
        "network.NetHandlerPlayServer", "server.MinecraftServer", "server.integrated.IntegratedServer", "world.storage.SaveHandler",
        "server.integrated.IntegratedPlayerList"
    };
    private static final String[] CLASSIC_CLASSES = {
        "client.multiplayer.PlayerControllerMP", "server.management.ItemInWorldManager", "entity.EntityLivingBase",
        "network.play.server.S22PacketMultiBlockChange", "network.play.server.S23PacketBlockChange"
    };
    private final LegacyTransformer transformer = new LegacyTransformer();
    private final Set<String> available = new HashSet<>();
    private final Map<String,Integer> hooks = new TreeMap<>();

    private static byte[] bytes(String name, JarFile source) throws IOException {
        String entry = name.replace('.','/')+".class";
        try (InputStream in = source == null ? LegacyHookAudit.class.getClassLoader().getResourceAsStream(entry)
            : source.getInputStream(source.getJarEntry(entry))) {
            if (in == null) throw new IOException("Missing "+entry);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n=in.read(b))!=-1;) out.write(b,0,n);
            return out.toByteArray();
        }
    }

    private static ClassNode node(byte[] code) {
        ClassNode node = new ClassNode();
        new ClassReader(code).accept(node,0);
        return node;
    }

    private LegacyHookAudit() throws IOException {
        for (String owner : Arrays.asList("LegacyHooks","LegacyStartup","LegacyNative","LegacyScreenEvents","ScreenOverlay","LegacyMobTerrain","LegacyTerrainAccess","ActorLink","NativeActors")) {
            ClassNode type = node(bytes(ROOT+owner,null));
            for (Object entry : type.methods) {
                MethodNode m = (MethodNode)entry;
                if ((m.access & (Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC)) == (Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC))
                    available.add(type.name+"."+m.name+m.desc);
            }
        }
    }

    @SuppressWarnings({"unchecked","rawtypes"})
    private void inspect(String name, JarFile source) throws Exception {
        String type = "net.minecraft."+name;
        inspectClass(type,bytes(type,source));
    }

    private void inspectClass(String type, byte[] raw) throws Exception {
        byte[] patched = transformer.transform(type,type,raw);
        if (patched == raw) throw new AssertionError("Missing hooks on "+type);
        ClassNode node = node(patched);
        for (Object entry : node.methods) {
            MethodNode m = (MethodNode) entry;
            if (type.endsWith(".IntegratedServer") && Arrays.asList("startServer","init","func_71197_b").contains(m.name)
                    && m.desc.equals("()Z")) {
                if (!startupCall(m.instructions.getFirst().getNext(),"begin"))
                    throw new AssertionError("Missing integrated startup scope");
                for (AbstractInsnNode op : m.instructions.toArray())
                    if (op.getOpcode()==Opcodes.IRETURN && !startupCall(op.getPrevious(),"finish"))
                        throw new AssertionError("Unprotected integrated startup return");
            }
            boolean touched = false, terrain = false, actors = false;
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode target = (MethodInsnNode)op;
                if (!target.owner.startsWith(ROOT)) continue;
                if (!available.contains(target.owner+"."+target.name+target.desc))
                    throw new AssertionError("No matching public call target "+target.owner+"."+target.name+target.desc);
                if (target.name.equals("holdDisplay")) {
                    AbstractInsnNode branch = op.getNext(), pump = branch.getNext();
                    if (branch.getOpcode() != Opcodes.IFEQ || !(pump instanceof MethodInsnNode)
                            || !((MethodInsnNode)pump).name.equals("processMessages")
                            || pump.getNext().getOpcode() != Opcodes.RETURN)
                        throw new AssertionError("A held frame must pump events and return before the swap");
                }
                if (target.name.equals("swapped")) {
                    AbstractInsnNode previous = op.getPrevious();
                    if (!(previous instanceof MethodInsnNode) || !((MethodInsnNode)previous).owner.endsWith("/Display")
                            || !((MethodInsnNode)previous).name.equals("update"))
                        throw new AssertionError("Window handoff must follow Display.update");
                }
                if (target.name.equals("canOpenWorld")) {
                    if (!Arrays.asList("launchIntegratedServer","func_71371_a").contains(m.name)
                            || m.instructions.getFirst().getNext()!=op || op.getNext().getOpcode()!=Opcodes.IFNE
                            || op.getNext().getNext().getOpcode()!=Opcodes.RETURN)
                        throw new AssertionError("Selection must return before FML opens the save");
                }
                if (target.name.equals("movementPacket")) {
                    if (!Arrays.asList("processPlayer","func_147347_a","processPlayerAbilities","func_147348_a").contains(m.name))
                        throw new AssertionError("Unexpected movement handler " + m.name);
                    if (m.desc.contains("C03PacketPlayer")) verifyLanding(m,op);
                }
                if (target.name.equals("playerTick") && LegacyBindings.VERSION.equals("1.7.10"))
                    verifyObserverDelivery(m,op);
                if (target.name.equals("terrainProjection")) {
                    AbstractInsnNode next = op.getNext();
                    if (!(next instanceof MethodInsnNode) || !((MethodInsnNode)next).owner.endsWith("/RenderGlobal"))
                        throw new AssertionError("Projection must be restored immediately before terrain setup");
                    terrain = true;
                }
                if (target.name.equals("beginActors")) {
                    AbstractInsnNode draw = op.getNext(), after = draw.getNext();
                    if (!terrain || !(draw instanceof MethodInsnNode) || !((MethodInsnNode)draw).owner.endsWith("/RenderGlobal")
                            || !((MethodInsnNode)draw).desc.endsWith("/culling/ICamera;F)V")
                            || !(after instanceof MethodInsnNode) || !((MethodInsnNode)after).name.equals("endActors"))
                        throw new AssertionError("Actor stage must bracket the native renderEntities call");
                    actors = true;
                }
                if (target.name.equals("solidTerrain")) {
                    if (!terrain || actors || !"SOLID".equals(blockLayer(op.getPrevious())))
                        throw new AssertionError("Backing snapshot must immediately follow the original SOLID draw");
                    String following = null;
                    for (AbstractInsnNode next = op.getNext(); next != null && following == null; next = next.getNext())
                        following = blockLayer(next);
                    if (!"CUTOUT_MIPPED".equals(following) && !"CUTOUT".equals(following))
                        throw new AssertionError("Backing snapshot must precede cutout terrain");
                }
                if (target.name.equals("translucent")) {
                    AbstractInsnNode draw = op.getNext(), after = draw.getNext();
                    if (!terrain || !actors || !(draw instanceof MethodInsnNode) || !((MethodInsnNode)draw).owner.endsWith("/RenderGlobal")
                            || !(after instanceof MethodInsnNode) || !((MethodInsnNode)after).name.equals("afterTranslucent"))
                        throw new AssertionError("Unexpected translucent hook order in " + m.name);
                }
                hooks.merge(target.name,1,Integer::sum);
                touched = true;
            }
            if (touched) {
                try { new Analyzer(new BasicVerifier()).analyze(node.name,m); }
                catch (Exception failed) { throw new AssertionError(type+"."+m.name+m.desc,failed); }
            }
        }
    }

    private static String blockLayer(AbstractInsnNode op) {
        if (!(op instanceof MethodInsnNode)) return null;
        MethodInsnNode call = (MethodInsnNode)op;
        if (!call.owner.endsWith("/RenderGlobal") || !call.desc.startsWith("(Lnet/minecraft/util/BlockRenderLayer;"))
            return null;
        for (int i = 0; op != null && i < 20; i++, op = op.getPrevious()) {
            if (op instanceof FieldInsnNode) {
                FieldInsnNode field = (FieldInsnNode)op;
                if (field.owner.endsWith("/BlockRenderLayer")) return field.name;
            }
        }
        return null;
    }

    private static void verifyLanding(MethodNode method, AbstractInsnNode gate) {
        // The S08 echo arrives before READY. A gate at entry swallows it and vanilla
        // then resends the old landing on the next 20-tick retry.
        int match = -1, admission = method.instructions.indexOf(gate);
        for (AbstractInsnNode op : method.instructions.toArray()) {
            if (!(op instanceof FieldInsnNode)) continue;
            FieldInsnNode field = (FieldInsnNode)op;
            if (!field.name.equals("hasMoved") && !field.name.equals("field_147380_r")) continue;
            if (op.getOpcode() == Opcodes.PUTFIELD) match = method.instructions.indexOf(op);
            if (match >= 0 && op.getOpcode() == Opcodes.GETFIELD) {
                if (match < admission && admission < method.instructions.indexOf(op)
                        && gate.getNext().getOpcode() == Opcodes.IFNE && gate.getNext().getNext().getOpcode() == Opcodes.RETURN)
                    return;
                break;
            }
        }
        throw new AssertionError("Teleport acknowledgement must run before the movement and retry fence");
    }

    private static void verifySectionPath(String renderer, JarFile source) throws IOException {
        ClassNode type = node(bytes("net.minecraft.client.renderer." + renderer, source));
        for (Object entry : type.methods) {
            MethodNode method = (MethodNode)entry;
            for (AbstractInsnNode op : method.instructions.toArray()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode)op;
                if (call.name.equals("preRenderChunk") || call.name.equals("func_178003_a")) return;
            }
        }
        throw new AssertionError(renderer + " does not use the per-section render hook");
    }

    private void check(JarFile source, boolean color) throws Exception {
        hooks.clear();
        ClassNode mode = node(bytes("net.minecraft.server.management." +
            (color ? "PlayerInteractionManager" : "ItemInWorldManager"), source));
        Set<String> fields = new HashSet<>();
        for (Object field : mode.fields) fields.add(((FieldNode)field).name);
        if (!(fields.contains("isDestroyingBlock") || fields.contains("field_73088_d"))
            || !(fields.contains("durabilityRemainingOnBlock") || fields.contains("field_73094_o")))
            throw new AssertionError("Missing native mining cursor " + fields);
        for (String name : CLASSES) inspect(name,source);
        if (!color) for (String name : CLASSIC_CLASSES) inspect(name,source);
        inspect("world.chunk.storage.ExtendedBlockStorage",source);
        if (color) inspect("world.chunk.BlockStateContainer",source);
        if (hooks.getOrDefault("sectionBlock",0)!=(color ? 2 : 1) || !hooks.containsKey("sectionEmpty")
            || !hooks.containsKey("height") || !hooks.containsKey("sectionWritable")
            || !hooks.containsKey(color ? "paletteWritable" : "sectionMeta"))
            throw new AssertionError("Incomplete native section hooks");
        if (!color) {
            if (hooks.getOrDefault("playerTick",0) != 1) throw new AssertionError("Expected one native player tick hook");
            verifyWrappedUpdate(source);
        }
        inspect(color ? "client.particle.ParticleManager" : "client.particle.EffectRenderer", source);
        inspect("client.renderer.OpenGlHelper",source);
        if (color) {
            inspect("client.renderer.chunk.RenderChunk",source);
            if (!Integer.valueOf(1).equals(hooks.get("emitBlock"))) throw new AssertionError("Missing block mesh range");
            inspect("client.renderer.GlStateManager",source);
            inspect("client.renderer.ChunkRenderContainer",source);
            verifySectionPath("VboRenderList", source);
            verifySectionPath("RenderList", source);
        } else {
            inspect("client.renderer.RenderBlocks",source);
            inspect("client.renderer.Tessellator",source);
            if (!Integer.valueOf(1).equals(hooks.get("beginModel")) || !hooks.containsKey("endModel")
                    || !Integer.valueOf(1).equals(hooks.get("modelVertex"))) throw new AssertionError("Missing tessellator scope");
        }
        inspect(color ? "client.entity.EntityPlayerSP" : "client.entity.EntityClientPlayerMP",source);
        inspect(color ? "server.management.PlayerList" : "server.management.ServerConfigurationManager",source);
        inspect(color ? "world.ServerWorldEventHandler" : "world.WorldManager",source);
        if (!Integer.valueOf(1).equals(hooks.get("feedbackExclusion"))
                || !Integer.valueOf(1).equals(hooks.get("excludesCrackRecipient")))
            throw new AssertionError("Expected one feedback and one crack recipient hook");
        System.out.println("Hook counts: "+hooks);
        if (hooks.getOrDefault("solidTerrain", 0) != (color ? 1 : 0))
            throw new AssertionError("Expected a SOLID snapshot only in the layered classic renderer");
        if (color && !Integer.valueOf(1).equals(hooks.get("setListener")))
            throw new AssertionError("Missing single native sound listener hook");
        if (hooks.getOrDefault("waitBetweenTicks",0) != 1)
            throw new AssertionError("Missing integrated server idle boundary");
        if (hooks.getOrDefault("blocksInput",0) != 1) throw new AssertionError("Missing background mouse grab guard");
        if (hooks.getOrDefault("holdDisplay",0) != 1 || hooks.getOrDefault("swapped",0) != 1)
            throw new AssertionError("Missing display swap guard or confirmation");
        if (hooks.getOrDefault("block",0) < 3 || !color && hooks.getOrDefault("meta",0) < 3
            || hooks.getOrDefault("light",0) < 3 || !hooks.containsKey("combined") || !hooks.containsKey("collide")
            || !hooks.containsKey("lightChanged") || !hooks.containsKey("tileChanged") || hooks.getOrDefault("tile",0) < 3
            || hooks.getOrDefault("nativeCallback",0) != 2 || hooks.getOrDefault("nativeDevice",0)!=2
            || color && (!hooks.containsKey("ground") || !hooks.containsKey("chunkBlock"))
            || !hooks.containsKey("walk") || !hooks.containsKey("contact") || !hooks.containsKey("tickMob")
            || !hooks.containsKey("tickPassenger")) throw new AssertionError("Missing terrain projection hooks");
        if (!Integer.valueOf(1).equals(hooks.get("particleBorn")) || !Integer.valueOf(1).equals(hooks.get("renderParticle"))
                || !Integer.valueOf(1).equals(hooks.get("beginParticles")) || !hooks.containsKey("endParticles")
                || !color && !hooks.containsKey("particleDepth")) throw new AssertionError("Missing native particle scope");
        for (String name : Arrays.asList("drawWorld","limit","camera","terrainProjection","beginActors","endActors","drawActor","translucent","afterTranslucent","click","hold","paused","fullscreen",
                "cleanup","routed","blendFunc","blendFuncSeparate","bindFramebuffer","getEventKeyState","getEventCharacter","getEventButton","getEventY","getX","isKeyDown",
                "chunk","changed","placeBlock",color ? "write" : "mayWrite","scheduled","keepScheduled","tile","entity","playerTick",
                "playerActive","packet","clientActive","allowLan","canOpenWorld"))
            if (!hooks.containsKey(name)) throw new AssertionError("Missing hook "+name);
        if (!hooks.get("beginActors").equals(hooks.get("endActors")) || hooks.get("drawActor") < 3
                || color && (!hooks.containsKey("random") || !hooks.containsKey("transparentSection")) || !hooks.get("translucent").equals(hooks.get("afterTranslucent"))
                || hooks.get("canOpenWorld") != 1 || hooks.get("click") != 2 || !Integer.valueOf(2).equals(hooks.get("movementPacket"))
                || !Integer.valueOf(1).equals(hooks.get("playerCommand"))
                || hooks.get("packet") + hooks.get("movementPacket") + hooks.get("playerCommand") < 14 || hooks.get("scheduled") < 2
                || hooks.get("playerActive") < 5) throw new AssertionError("Insufficient hook coverage");
        System.out.println("PASS "+LegacyBindings.VERSION+" " + (source == null ? "patched MCP" : "SRG") +
            " camera, translucency, GUI events, private gameplay, packets, native writes and simulation");
    }

    private static final class Verifier extends ClassLoader {
        private final LegacyTransformer transformer = new LegacyTransformer();
        Verifier() { super(LegacyHookAudit.class.getClassLoader()); }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("net.minecraft") && !name.startsWith("cpw.mods.")) return super.loadClass(name,resolve);
            Class<?> type = findLoadedClass(name);
            if (type == null) {
                try {
                    byte[] code = transformer.transform(name,name,bytes(name,null));
                    type = defineClass(name,code,0,code.length);
                } catch (IOException failed) { throw new ClassNotFoundException(name,failed); }
            }
            if (resolve) resolveClass(type);
            return type;
        }
    }

    private static void verifyObserverTracking() throws IOException {
        Set<String> tracked = new HashSet<>(), followed = new HashSet<>();
        for (Object method : node(bytes(ROOT+"LegacyPlayer",null)).methods) {
            MethodNode m = (MethodNode)method;
            boolean moved = false;
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode)op;
                if (call.owner.equals(ROOT+"LegacyPlayer") && call.name.equals("follow")) followed.add(m.name);
                if (call.owner.equals(ROOT+"LegacyPlayers") && call.name.equals("teleport")
                        || call.owner.equals(ROOT+"LegacyAvatar") && call.name.equals("apply")) moved = true;
                if (call.owner.equals(ROOT+"LegacyPlayers") && call.name.equals("track")) {
                    if (!moved || !tracked.add(m.name)) throw new AssertionError("Unexpected watch update in "+m.name);
                }
            }
        }
        if (!followed.containsAll(Arrays.asList("join","tick")) || !tracked.containsAll(Arrays.asList("follow","install")))
            throw new AssertionError("Missing watch update before movement resumes "+followed+" "+tracked);
        System.out.println("PASS legacy observer join, camera follow and player landing move the native watch center");
    }

    @SuppressWarnings("unchecked")
    private static void verifyWrappedUpdate(JarFile source) throws Exception {
        String type = "net.minecraft.entity.player.EntityPlayerMP";
        ClassNode player = node(bytes(type,source));
        for (Object entry : player.methods.toArray()) {
            MethodNode body = (MethodNode)entry;
            if (!body.desc.equals("()V") || !Arrays.asList("onUpdate","func_70071_h_").contains(body.name)) continue;
            // A coremod can move the body and route the original entry through an external dispatcher.
            MethodNode wrapper = new MethodNode(Opcodes.ACC_PUBLIC,body.name,body.desc,null,null);
            body.name = "fixture$nativeTick";
            wrapper.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));
            wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"fixture/Dispatcher","update","(Ljava/lang/Object;)V",false));
            wrapper.instructions.add(new InsnNode(Opcodes.RETURN));
            player.methods.add(0,wrapper);
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            player.accept(writer);
            LegacyHookAudit wrapped = new LegacyHookAudit();
            wrapped.inspectClass(type,writer.toByteArray());
            if (wrapped.hooks.getOrDefault("playerTick",0) != 1)
                throw new AssertionError("Expected exactly one native tick hook behind the wrapper");
            System.out.println("PASS wrapped 1.7.10 player update hooks the renamed native body once");
            return;
        }
        throw new AssertionError("Missing player update fixture");
    }

    private static void verifyObserverDelivery(MethodNode m,AbstractInsnNode tick) {
        if (m.instructions.getFirst().getNext()!=tick || tick.getNext().getOpcode()!=Opcodes.IFEQ)
            throw new AssertionError("Native player must fall through, observer must branch");
        LabelNode delivery = ((JumpInsnNode)tick.getNext()).label;
        boolean simulation=false, observer=false, removals=false, pending=false, bulk=false, tiles=false;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op==delivery) observer=true;
            if (op instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode)op;
                if (call.owner.endsWith("/ItemInWorldManager") || call.owner.endsWith("/Container")) {
                    if (observer) throw new AssertionError("Observer ran native player simulation");
                    simulation=true;
                }
                if (pending && call.owner.endsWith("/S26PacketMapChunkBulk") && call.name.equals("<init>")) bulk=true;
                if (bulk && call.desc.equals("(Lnet/minecraft/tileentity/TileEntity;)V")) tiles=true;
            }
            if (observer && op instanceof FieldInsnNode) {
                String field = ((FieldInsnNode)op).name;
                if (Arrays.asList("destroyedItemsNetCache","field_71130_g").contains(field)) removals=true;
                if (removals && Arrays.asList("loadedChunks","field_71129_f").contains(field)) pending=true;
            }
        }
        if (!simulation || !tiles) throw new AssertionError("Missing observer chunk or tile delivery");
        System.out.println("PASS 1.7.10 frozen observer retains native removal, chunk and tile delivery without simulation");
    }

    private static boolean startupCall(AbstractInsnNode instruction,String name) {
        if (!(instruction instanceof MethodInsnNode)) return false;
        MethodInsnNode call = (MethodInsnNode)instruction;
        return call.owner.equals(ROOT+"LegacyStartup") && call.name.equals(name);
    }

    private static void startupRefusal() throws Exception {
        Object failed = new Object(), next = new Object();
        int[] calls = {0};
        Runnable abort = () -> { calls[0]++; throw new IllegalStateException("fixture abort"); };
        if (LegacyStartup.refuse(failed,abort)) throw new AssertionError("Accepted unguarded refusal");
        LegacyStartup.begin(failed);
        if (LegacyStartup.refuse(next,abort) || !LegacyStartup.refuse(failed,abort) || calls[0]!=0)
            throw new AssertionError("Refusal escaped the originating server");
        java.util.concurrent.FutureTask<Boolean> other = new java.util.concurrent.FutureTask<>(() -> LegacyStartup.finish(true,failed));
        new Thread(other).start();
        if (!other.get(3,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Wrong server thread");
        try { LegacyStartup.finish(true,failed); throw new AssertionError("Opened a refused save"); }
        catch (IllegalStateException expected) { if (!"fixture abort".equals(expected.getMessage())) throw expected; }
        if (calls[0]!=1 || LegacyStartup.refuse(failed,abort)) throw new AssertionError("Refusal state persisted");
        LegacyStartup.begin(next);
        if (!LegacyStartup.finish(true,next)) throw new AssertionError("Refusal blocked a fresh world");
        LegacyStartup.begin(next);
        if (LegacyStartup.finish(false,next)) throw new AssertionError("Bypassed a native refusal");
        System.out.println("PASS delayed FML cancellation, isolated server thread, cleanup and subsequent world start");
    }

    public static void main(String[] args) throws Exception {
        startupRefusal();
        verifyObserverTracking();
        boolean color = LegacyBindings.VERSION.equals("1.12.2");
        LegacyHookAudit audit = new LegacyHookAudit();
        audit.check(null,color);
        if (args.length>=1) try (JarFile source = new JarFile(args[0])) { audit.check(source,color); }
        if (args.length == 4) {
            audit.hooks.clear();
            String renderer = "net.minecraft.client.renderer.EntityRenderer";
            audit.inspectClass(renderer,LegacyRendererPatch.read(args[1],args[2],args[3],renderer));
            for (String point : Arrays.asList("camera","terrainProjection","beginActors","endActors","translucent","afterTranslucent"))
                if (!audit.hooks.containsKey(point)) throw new AssertionError("Renderer replacement removed "+point);
            System.out.println("PASS patched 1.12 EntityRenderer before/after translucent and camera, class file verified " + audit.hooks);
        }
        ClassLoader loader = new Verifier();
        Class.forName("net.minecraft.client.renderer."+(color ? "chunk.RenderChunk" : "RenderBlocks"),false,loader).getDeclaredMethods();
        if (!color) Class.forName("net.minecraft.client.renderer.Tessellator",false,loader).getDeclaredMethods();
        Class.forName("net.minecraft.client.particle."+(color ? "ParticleManager" : "EffectRenderer"),false,loader).getDeclaredMethods();
        if (color) Class.forName("net.minecraft.client.renderer.ChunkRenderContainer",false,loader).getDeclaredMethods();
        for (String name : CLASSES) Class.forName("net.minecraft."+name,false,loader).getDeclaredMethods();
        if (!color) for (String name : CLASSIC_CLASSES) Class.forName("net.minecraft."+name,false,loader).getDeclaredMethods();
        Class.forName("net.minecraft.client.entity."+(color ? "EntityPlayerSP" : "EntityClientPlayerMP"),false,loader).getDeclaredMethods();
        System.out.println("PASS JVM verification of the transformed game classes");
    }
}
