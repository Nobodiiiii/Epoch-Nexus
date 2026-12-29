package com.nobodiiiii.nexus.hooks;

import com.nobodiiiii.nexus.Features;
import net.minecraft.launchwrapper.IClassTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AnalyzerAdapter;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/**
 * LaunchWrapper runs this after runtime deobfuscation. Use descriptor strings so no game
 * types need loading while the class loader is defining the vanilla classes.
 */
public final class LegacyTransformer implements IClassTransformer {
    private static final Set<String> INJECTED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static boolean injected(String method) { return INJECTED.contains(method); }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.METHOD)
    public @interface NativeTickPath { String value(); }

    public static void requireTickHooks(Class<?> world,Class<?> server) {
        if (!COLOR) {
            for (String name:new String[]{"LegacyNative.scheduled","LegacyNative.tile","LegacyNative.keepScheduled",
                    "LegacyNative.queueTick","LegacyHooks.mayWrite","LegacyHooks.loginData","LegacyHooks.tickingDimensions"})
                if (!injected(name)) throw new IllegalStateException("Missing native 1.7.10 hook "+name);
            return;
        }
        Set<String> missing=names("updateEntities","immediateBlockTick","updateBlocks","updateBlockTick","tickUpdates");
        for (Class<?> type:new Class<?>[]{world,server}) for (java.lang.reflect.Method method:type.getDeclaredMethods()) {
            NativeTickPath marker=method.getAnnotation(NativeTickPath.class);
            if (marker!=null) missing.remove(marker.value());
        }
        if (!missing.isEmpty()) throw new IllegalStateException("Missing native 1.12 tick gates "+missing);
        if (!injected("LegacyNative.keepScheduled") || !injected("LegacyNative.write") || !injected("LegacyNative.queueTick"))
            throw new IllegalStateException("Missing native 1.12 scheduled tick retention or write fence");
        if (!injected("LegacyHooks.loginData")) throw new IllegalStateException("Missing native 1.12 player load hook");
        if (!injected("LegacyHooks.tickingDimensions")) throw new IllegalStateException("Missing native 1.12 world entry gate");
    }
    private static volatile String drawFailure;
    public static String drawFailure() { return drawFailure; }

    private static final String BASE = "com/nobodiiiii/nexus/";
    private static final String HOOK = BASE+"LegacyHooks", NATIVE = BASE+"LegacyNative", EVENTS = BASE+"LegacyScreenEvents";
    private static final String TERRAIN = BASE+"LegacyTerrainAccess", MOB = BASE+"LegacyMobTerrain";
    private static final String OBJ = "Ljava/lang/Object;", COLOR_POS = OBJ+OBJ, CLASSIC_POS = OBJ+"III";
    private static final boolean COLOR = LegacyPlugin.COLOR;
    private static final String INPUT_HOOKS = "com.cleanroommc.client.input.InputHooks";
    private static final String MOUSE_TURN = "(Lnet/minecraft/client/entity/EntityPlayerSP;FF)V";
    private static volatile boolean eventTurns;

    public static void requireEventTurns(ClassLoader loader) {
        if (!eventTurns) return;
        // Resolve the loader's native event dispatcher outside class transformation.
        try {
            Class.forName(INPUT_HOOKS,false,loader);
        } catch (ClassNotFoundException missing) {
            throw new IllegalStateException("Missing native mouse turn dispatcher",missing);
        }
        if (!injected("LegacyNative.turn")) throw new IllegalStateException("Missing native mouse turn after input event");
    }
    private static final String POS = COLOR ? COLOR_POS : CLASSIC_POS;
    private static final byte[] INPUT = "org/lwjgl/input/".getBytes(StandardCharsets.US_ASCII);
    private static final String DISPLAY = "org/lwjgl/opengl/Display";
    private static final byte[] DISPLAY_API = DISPLAY.getBytes(StandardCharsets.US_ASCII);
    private static final Set<String> MOUSE = names("getX()I","getY()I","getEventX()I","getEventY()I","getEventDX()I","getEventDY()I",
        "getEventButton()I","getEventButtonState()Z","isButtonDown(I)Z","getEventDWheel()I");
    private static final Set<String> KEYS = names("getEventKey()I","getEventCharacter()C","getEventKeyState()Z","isRepeatEvent()Z","isKeyDown(I)Z");
    private static final Set<String> PLAY = names(
        "processUseEntity","func_147340_a","processPlayerDigging","func_147345_a","processPlayerBlockPlacement","processTryUseItem","func_147346_a",
        "processHeldItemChange","func_147355_a","processInput","func_147358_a","processTryUseItemOnBlock","func_184337_a",
        "processVehicleMove","func_184338_a","processSteerBoat","func_184340_a","processUpdateSign","func_147343_a",
        "processAnimation","func_147350_a","handleAnimation","func_175087_a","processChatMessage","func_147354_a");
    private static final Set<String> MENU = names("processClickWindow","func_147351_a","processCloseWindow","func_147356_a",
        "processPlaceRecipe","func_194308_a",
        "processCreativeInventoryAction","func_147344_a","processEnchantItem","func_147338_a","processConfirmTransaction","func_147339_a");
    private static final Set<String> CLIENT = names("net.minecraft.client.Minecraft","net.minecraft.client.renderer.EntityRenderer",
        COLOR ? "net.minecraft.client.particle.ParticleManager" : "net.minecraft.client.particle.EffectRenderer",
        "net.minecraft.client.renderer.OpenGlHelper","net.minecraft.client.renderer.GlStateManager",
        "net.minecraft.client.renderer.ChunkRenderContainer",
        COLOR ? "net.minecraft.client.renderer.chunk.RenderChunk" : "net.minecraft.client.renderer.RenderBlocks",
        "net.minecraft.client.renderer.Tessellator",
        "net.minecraft.client.renderer.entity.RenderManager","net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher",
        "net.minecraft.client.gui.GuiScreen","net.minecraft.client.entity.EntityPlayerSP","net.minecraft.client.entity.EntityClientPlayerMP");
    private static final Set<String> SERVER = names("net.minecraft.world.World","net.minecraft.world.WorldServer","net.minecraft.world.chunk.Chunk",
        "net.minecraft.world.chunk.storage.ExtendedBlockStorage","net.minecraft.world.chunk.BlockStateContainer",
        "net.minecraft.world.ChunkCache","net.minecraft.entity.Entity",
        COLOR ? "net.minecraft.block.state.BlockStateContainer$StateImplementation" : "net.minecraft.block.Block",
        COLOR ? "net.minecraft.server.management.PlayerInteractionManager" : "net.minecraft.server.management.ItemInWorldManager",
        "net.minecraft.entity.EntityLivingBase",
        "net.minecraft.entity.player.EntityPlayerMP","net.minecraft.network.NetHandlerPlayServer",
        "net.minecraft.server.MinecraftServer","net.minecraft.server.integrated.IntegratedServer","net.minecraft.server.management.ServerConfigurationManager",
        "net.minecraft.server.management.PlayerList","net.minecraft.server.integrated.IntegratedPlayerList","net.minecraft.world.storage.SaveHandler",
        "net.minecraft.world.ServerWorldEventHandler","net.minecraft.world.WorldManager");

    private static Set<String> names(String... entries) { return new HashSet<>(Arrays.asList(entries)); }
    private static boolean windowApi(byte[] code) {
        for (int i=0; i<=code.length-INPUT.length; i++) {
            if (code[i] != INPUT[0]) continue;
            if (matches(code,i,INPUT) || COLOR && matches(code,i,DISPLAY_API)) return true;
        }
        return false;
    }

    private static boolean matches(byte[] code, int offset, byte[] name) {
        if (offset + name.length > code.length) return false;
        for (int j=1; j<name.length; j++) if (code[offset+j] != name[j]) return false;
        return true;
    }

    private static boolean skippedPackage(String type) {
        return type.startsWith("com.nobodiiiii.nexus.") || type.startsWith("org.lwjgl.")
            || type.startsWith("java.") || type.startsWith("javax.") || type.startsWith("sun.")
            || type.startsWith("jdk.") || type.startsWith("com.sun.")
            || type.startsWith("org.objectweb.asm.") || type.startsWith("com.google.")
            || type.startsWith("io.netty.") || type.startsWith("org.apache.")
            || type.startsWith("scala.") || type.startsWith("kotlin.")
            || type.startsWith("net.minecraftforge.fml.") || type.startsWith("cpw.mods.fml.");
    }

    @Override public byte[] transform(String name, String transformedName, byte[] code) {
        String type = transformedName == null ? name : transformedName;
        if (type == null || code == null || skippedPackage(type)) return code;
        if (!Features.SESSION && !is(type,"net.minecraft.server.integrated.IntegratedServer","net.minecraft.client.Minecraft")) return code;
        boolean client = CLIENT.contains(type) || is(type,"net.minecraft.client.network.NetHandlerPlayClient",
            "net.minecraft.client.renderer.RenderGlobal") || COLOR && is(type, INPUT_HOOKS,
            "net.minecraft.client.renderer.BlockFluidRenderer",
            "net.minecraft.client.renderer.BlockModelRenderer",
            "net.minecraft.client.renderer.BlockModelRenderer$AmbientOcclusionFace",
            "net.minecraftforge.client.model.pipeline.BlockInfo")
            || Features.BLOCK_USE && type.equals("net.minecraft.client.multiplayer.PlayerControllerMP");
        boolean server = SERVER.contains(type) || COLOR && Features.BLOCK_USE && type.equals("net.minecraft.network.NetworkManager")
            || COLOR && is(type,"net.minecraft.block.Block","net.minecraft.network.play.server.SPacketBlockChange",
            "net.minecraft.network.play.server.SPacketMultiBlockChange$BlockUpdateData") || is(type,
            "net.minecraftforge.common.ForgeHooks","net.minecraft.world.gen.ChunkProviderServer","net.minecraftforge.common.chunkio.ChunkIOProvider",
            "net.minecraft.world.chunk.storage.AnvilChunkLoader","net.minecraft.world.chunk.storage.RegionFile")
            || !COLOR && is(type,"net.minecraft.server.management.PlayerManager$PlayerInstance",
                "net.minecraft.network.play.server.S23PacketBlockChange","net.minecraft.network.play.server.S22PacketMultiBlockChange");
        if (!client && !server && !windowApi(code)) return code;
        ClassReader reader = new ClassReader(code);
        ClassNode node = new ClassNode();
        boolean worldTicks = COLOR && is(type,"net.minecraft.world.World","net.minecraft.world.WorldServer");
        boolean expanded = worldTicks || !COLOR && type.equals("net.minecraft.world.gen.ChunkProviderServer") || type.equals("net.minecraft.world.World") || COLOR && type.equals("net.minecraft.world.ChunkCache")
            || type.equals("net.minecraft.client.renderer.EntityRenderer");
        reader.accept(node,expanded ? ClassReader.EXPAND_FRAMES : 0);
        boolean changed = false;
        String owner = type.substring(type.lastIndexOf('.')+1);
        if (Features.ENTITY_QUERY && server && owner.equals("Entity")) changed |= actorConstructor(node);
        if (server && owner.equals("EntityPlayerMP")) {
            keepObserverDelivery(node);
            changed = true;
        }
        boolean screen = type.startsWith("net.minecraft.client.gui.") || node.superName != null && node.superName.startsWith("net/minecraft/client/gui/");
        boolean glWrapper = client && is(owner,"EntityRenderer","GlStateManager","OpenGlHelper")
            || !COLOR && type.startsWith("net.minecraft.client.gui.");
        for (Object entry : node.methods) {
            MethodNode m = (MethodNode)entry;
            if ((m.access & (ACC_ABSTRACT|ACC_NATIVE)) != 0) continue;
            if (!Features.SESSION) {
                if (client && is(m.name,"launchIntegratedServer","func_71371_a")) changed |= client(owner,m);
                if (server && is(m.name,"startServer","init","func_71197_b") && m.desc.equals("()Z")) changed |= server(owner,m);
                continue;
            }
            if (worldTicks) changed |= nativeTicks(node.name,m);
            if (owner.equals("RegionFile")) changed |= regionStorage(node,m);
            if (owner.equals("MinecraftServer") && is(m.name,"updateTimeLightAndEntities","func_71190_q")) {
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKESTATIC) {
                    MethodInsnNode site=(MethodInsnNode)op;
                    if (site.owner.equals("net/minecraftforge/common/DimensionManager") && site.name.equals("getIDs")
                            && site.desc.equals("(Z)[Ljava/lang/Integer;")) {
                        m.instructions.insert(site,list(ref(0),call(HOOK,"tickingDimensions",
                            "([Ljava/lang/Integer;"+OBJ+")[Ljava/lang/Integer;")));
                        changed=true;
                    }
                }
            }
            if (expanded) {
                if (owner.equals("EntityRenderer") && (COLOR ? is(m.name,"renderWorldPass","func_175068_a") && m.desc.equals("(IFJ)V")
                        : is(m.name,"renderWorld","func_78471_a") && m.desc.equals("(FJ)V")))
                    changed |= environment(node.name,m);
                if (is(m.name,"getLightFromNeighborsFor","func_175705_a","getLightForExt","func_175629_a")
                        && m.desc.equals(LIGHT_FOR)) changed |= neighborLight(node.name,m);
                // Existing entry guards emit SAME frames. Use absolute FULL
                // frames for every expanded frame before adding those guards.
                for (AbstractInsnNode op=m.instructions.getFirst();op!=null;op=op.getNext())
                    if (op instanceof FrameNode && ((FrameNode)op).type==F_NEW) ((FrameNode)op).type=F_FULL;
            }
            if (client) changed |= client(owner,m);
            else if (server) changed |= server(owner,m);
            boolean routeInput = Features.MENU && (screen || glWrapper || screenCallback(m));
            if (COLOR || routeInput) changed |= inputs(m, glWrapper, routeInput);
        }
        if (!changed && COLOR && owner.equals("BlockFluidRenderer"))
            System.err.println("[Epoch Nexus] [Error] Missing BlockFluidRenderer.renderFluid: cross-zone liquid mesh unavailable");
        if (!changed) return code;
        // Preserve all existing stack maps. Computing common superclasses here can recursively load Minecraft.
        ClassWriter writer = new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        byte[] transformed = writer.toByteArray();
        if (client || server) for (Object entry : node.methods) {
            for (AbstractInsnNode op = ((MethodNode)entry).instructions.getFirst(); op != null; op = op.getNext()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode)op;
                if (call.owner.equals(NATIVE) || call.owner.equals(HOOK) || call.owner.equals(TERRAIN))
                    INJECTED.add(call.owner.substring(BASE.length()) + "." + call.name);
                if (call.owner.equals(NATIVE) && call.name.equals("recreate"))
                    INJECTED.add("LegacyNative.recreate." + owner);
            }
        }
        return transformed;
    }

    private static boolean is(String name, String... choices) {
        for (String allowed : choices) if (name.equals(allowed)) return true;
        return false;
    }
    private static boolean screenCallback(MethodNode m) {
        if ((m.access & ACC_STATIC) != 0) return false;
        return m.desc.equals("()V") && is(m.name,"handleMouseInput","func_146274_d","handleKeyboardInput","func_146282_l")
            || m.desc.equals("(IIF)V") && is(m.name,"drawScreen","func_73863_a")
            || m.desc.equals("(III)V") && is(m.name,"mouseClicked","func_73864_a")
            || m.desc.equals("(CI)V") && is(m.name,"keyTyped","func_73869_a");
    }
    private static MethodInsnNode call(String owner, String method, String desc) {
        return new MethodInsnNode(INVOKESTATIC,owner,method,desc,false);
    }
    private static VarInsnNode ref(int slot) { return new VarInsnNode(ALOAD,slot); }
    private static InsnList list(AbstractInsnNode... instructions) {
        InsnList result = new InsnList();
        for (AbstractInsnNode instruction : instructions) result.add(instruction);
        return result;
    }
    private static InsnList position() {
        return COLOR ? list(ref(0),ref(1)) : list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3));
    }

    /** Every new branch re-enters with the original locals and an empty operand stack. */
    private static boolean guard(MethodNode method, InsnList predicate, boolean passWhenTrue) {
        return guard(method,predicate,passWhenTrue,null);
    }
    private static boolean hasLeadingFrame(MethodNode method) {
        for (AbstractInsnNode p=method.instructions.getFirst(); p!=null && p.getOpcode()<0; p=p.getNext()) {
            if (p instanceof FrameNode) return true;
        }
        return false;
    }

    private static boolean guard(MethodNode method, InsnList predicate, boolean passWhenTrue, InsnList fallback) {
        LabelNode run = new LabelNode();
        predicate.add(new JumpInsnNode(passWhenTrue ? IFNE : IFEQ,run));
        if (fallback != null) predicate.add(fallback);
        else switch (Type.getReturnType(method.desc).getSort()) {
            case Type.VOID: predicate.add(new InsnNode(RETURN)); break;
            case Type.BOOLEAN:
            case Type.INT: predicate.add(new InsnNode(ICONST_0)); predicate.add(new InsnNode(IRETURN)); break;
            case Type.OBJECT: predicate.add(new InsnNode(ACONST_NULL)); predicate.add(new InsnNode(ARETURN)); break;
            default: throw new IllegalStateException("Unexpected legacy hook descriptor "+method.desc);
        }
        predicate.add(run);
        if (!hasLeadingFrame(method)) predicate.add(new FrameNode(F_SAME,0,null,0,null));
        method.instructions.insert(predicate);
        return true;
    }

    private static boolean inputs(MethodNode m, boolean glWrapper, boolean routeInput) {
        boolean changed = false;
        for (AbstractInsnNode p=m.instructions.getFirst(); p!=null; p=p.getNext()) {
            if (p.getOpcode()!=INVOKESTATIC || !(p instanceof MethodInsnNode)) continue;
            MethodInsnNode n=(MethodInsnNode)p;
            // Clients query the displayed game even outside GUI callbacks. Keep physical
            // keyboard and mouse reads scoped to their existing input routes.
            if (COLOR && n.owner.equals(DISPLAY) && n.name.equals("isActive") && n.desc.equals("()Z")) {
                m.instructions.insert(n,call(HOOK,"displayActive","(Z)Z"));
                changed=true;
            }
            if (!routeInput) continue;
            if (n.owner.equals("org/lwjgl/input/Mouse") && MOUSE.contains(n.name+n.desc)
                || n.owner.equals("org/lwjgl/input/Keyboard") && KEYS.contains(n.name+n.desc)) {
                n.owner=EVENTS;
                changed=true;
            } else if (glWrapper && n.owner.startsWith("org/lwjgl/opengl/") && (n.name.equals("glBlendFunc") && n.desc.equals("(II)V")
                    || n.name.equals("glBlendFuncSeparate") && n.desc.equals("(IIII)V")
                    || n.name.equals("glBindFramebuffer") && n.desc.equals("(II)V"))) {
                n.owner = BASE+"ScreenOverlay";
                n.name = n.name.equals("glBindFramebuffer") ? "bindFramebuffer" :
                    n.name.equals("glBlendFunc") ? "blendFunc" : "blendFuncSeparate";
                changed=true;
            }
        }
        return changed;
    }

    private static InsnList deferPrediction(boolean block) {
        return list(ref(1),ref(block ? 6 : 3),block ? ref(3) : new InsnNode(ACONST_NULL),
            call(BASE+"ZoneHeldUse","deferPrediction","("+OBJ+"Ljava/lang/Enum;"+OBJ+")Z"));
    }

    private static boolean clientPrediction(MethodNode m, boolean block) {
        Origins origins=block ? new Origins("net/minecraft/client/multiplayer/PlayerControllerMP",m) : null;
        int checks=0, uses=0;
        // Work backwards so insertion preserves the original indices in Origins.
        for (AbstractInsnNode op=m.instructions.getLast(); op!=null; op=op.getPrevious()) {
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode site=(MethodInsnNode)op;
            if (!block) {
                if (!site.owner.equals("net/minecraft/util/CooldownTracker") || !is(site.name,"hasCooldown","func_185141_a")) continue;
                // The air packet is already sent. Take the native PASS path before
                // Forge's air callback when the owner must continue this hand.
                AbstractInsnNode branch=nextCode(site);
                if (branch==null || branch.getOpcode()!=IFEQ) throw new IllegalStateException("Missing native air PASS branch");
                InsnList gate=deferPrediction(false);
                gate.add(new InsnNode(IOR));
                m.instructions.insertBefore(branch,gate);
                uses++;
                continue;
            }
            // Preserve first-use, block activation and the original play packet.
            // The preflight can reject before send; both item paths already have
            // a Forge skip edge returning the actual block interaction result.
            boolean check=site.owner.equals("net/minecraft/item/ItemBlock") && is(site.name,"canPlaceBlockOnSide","func_179222_a");
            if (!check && !(site.owner.equals("net/minecraft/item/ItemStack") && is(site.name,"onItemUse","func_179546_a"))) continue;
            AbstractInsnNode start=origins.input(site,check ? 5 : 8);
            AbstractInsnNode skip=check ? nextCode(site) : previousCode(start);
            if (start==null || start.getOpcode()!=ALOAD || origins.at(start).getStackSize()!=0
                    || skip==null || skip.getOpcode()!=(check ? IFNE : IF_ACMPEQ))
                throw new IllegalStateException("Missing native prediction branch for "+site.name);
            InsnList gate=deferPrediction(true);
            gate.add(new JumpInsnNode(IFNE,((JumpInsnNode)skip).label));
            m.instructions.insertBefore(start,gate);
            if (check) checks++; else uses++;
        }
        if (checks!=(block ? 1 : 0) || uses!=(block ? 2 : 1))
            throw new IllegalStateException("Unexpected native client prediction sites in "+m.name+": "+checks+"/"+uses);
        m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
        return true;
    }

    // The classic controller sends C08 after the support callback. Keep that send and
    // its actual success branch. Only the continuation on the owner's stack is deferred.
    private static boolean classicPrediction(MethodNode m,boolean block) {
        Origins origins=block ? new Origins("net/minecraft/client/multiplayer/PlayerControllerMP",m) : null;
        int checks=0,sends=0;
        for (AbstractInsnNode op=m.instructions.getLast();op!=null;op=op.getPrevious()) {
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode site=(MethodInsnNode)op;
            if (block && site.owner.equals("net/minecraft/item/ItemBlock") && site.name.equals("func_150936_a")) {
                AbstractInsnNode start=origins.input(site,7), skip=nextCode(site);
                if (start==null || start.getOpcode()!=ALOAD || origins.at(start).getStackSize()!=0
                        || skip==null || skip.getOpcode()!=IFNE)
                    throw new IllegalStateException("Missing native placement preflight");
                m.instructions.insertBefore(start,list(ref(1),ref(8),call(NATIVE,"deferPrediction","("+OBJ+OBJ+")Z"),
                    new JumpInsnNode(IFNE,((JumpInsnNode)skip).label)));
                checks++;
            }
            if (!site.owner.equals("net/minecraft/client/network/NetHandlerPlayClient")
                    || !is(site.name,"addToSendQueue","func_147297_a")) continue;
            if (block) {
                AbstractInsnNode success=nextCode(nextCode(site));
                if (success.getOpcode()!=IFEQ) throw new IllegalStateException("Missing native support result");
                AbstractInsnNode stack=nextCode(((JumpInsnNode)success).label);
                AbstractInsnNode test=nextCode(stack);
                if (stack.getOpcode()!=ALOAD || ((VarInsnNode)stack).var!=3 || test.getOpcode()!=IFNONNULL)
                    throw new IllegalStateException("Missing native empty-stack branch");
                LabelNode empty=new LabelNode();
                m.instructions.insertBefore(test,list(new JumpInsnNode(IFNULL,empty),ref(1),ref(8),
                    call(NATIVE,"deferPrediction","("+OBJ+OBJ+")Z"),new JumpInsnNode(IFEQ,((JumpInsnNode)test).label),
                    empty,new FrameNode(F_SAME,0,null,0,null)));
                m.instructions.remove(test);
            } else {
                LabelNode proceed=new LabelNode();
                m.instructions.insert(site,list(ref(1),new InsnNode(ACONST_NULL),call(NATIVE,"deferPrediction","("+OBJ+OBJ+")Z"),
                    new JumpInsnNode(IFEQ,proceed),new InsnNode(ICONST_0),new InsnNode(IRETURN),
                    proceed,new FrameNode(F_SAME,0,null,0,null)));
            }
            sends++;
        }
        if (sends!=1 || checks!=(block ? 1 : 0))
            throw new IllegalStateException("Unexpected native prediction sites in "+m.name+": "+checks+"/"+sends);
        m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
        return true;
    }

    private static boolean client(String owner, MethodNode m) {
        String particlePacket="net/minecraft/network/play/server/"+(COLOR ? "SPacketParticles" : "S2APacketParticles");
        if (owner.equals("NetHandlerPlayClient") && is(m.name,"handleParticles","func_147289_a")
                && m.desc.equals("(L"+particlePacket+";)V")) {
            // Retain the native distribution, count, options and offsets. Both
            // the single and spread paths read the same packet's three getters.
            boolean changed=false;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode site=(MethodInsnNode)op;
                if (!site.owner.equals(particlePacket) || !site.desc.equals("()D")) continue;
                int axis=is(site.name,"getXCoordinate","func_149220_d") ? 0
                    : is(site.name,"getYCoordinate","func_149226_e") ? 1
                    : is(site.name,"getZCoordinate","func_149225_f") ? 2 : -1;
                if (axis<0) continue;
                m.instructions.insert(site,list(ref(1),new InsnNode(ICONST_0+axis),
                    call(NATIVE,"spacePacketCoordinate","(D"+OBJ+"I)D")));
                changed=true;
            }
            return changed;
        }
        if (owner.equals("RenderGlobal") && is(m.name,"renderEntities","func_180446_a","func_147589_a")
                && m.desc.equals("(Lnet/minecraft/entity/"+(COLOR ? "Entity" : "EntityLivingBase")
                    +";Lnet/minecraft/client/renderer/culling/ICamera;F)V")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode site=(MethodInsnNode)op;
                if (!COLOR && site.owner.equals("net/minecraft/client/renderer/EntityRenderer")
                        && is(site.name,"disableLightmap","func_78483_a") && site.desc.equals("(D)V")) {
                    m.instructions.insertBefore(site,list(ref(2),new VarInsnNode(FLOAD,3),call(NATIVE,"spaceRender","("+OBJ+"F)V")));
                    return true;
                }
                if (COLOR && site.owner.equals("net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher")
                        && site.name.equals("drawBatch") && site.desc.equals("(I)V")) {
                    m.instructions.insert(site,list(ref(2),new VarInsnNode(FLOAD,3),call(NATIVE,"spaceRender","("+OBJ+"F)V")));
                    return true;
                }
            }
        }
        if (!COLOR && owner.equals("RenderGlobal") && is(m.name,"doSpawnParticle","func_72726_b")
                && m.desc.equals("(Ljava/lang/String;DDDDDD)Lnet/minecraft/client/particle/EntityFX;")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==DCMPL) {
                AbstractInsnNode square=previousCode(op),a=previousCode(square),b=previousCode(a),distance=previousCode(b);
                if (square.getOpcode()!=DMUL || a.getOpcode()!=DLOAD || b.getOpcode()!=DLOAD
                        || ((VarInsnNode)a).var!=((VarInsnNode)b).var || distance.getOpcode()!=DADD) continue;
                m.instructions.insert(distance,list(new VarInsnNode(DLOAD,2),new VarInsnNode(DLOAD,4),
                    new VarInsnNode(DLOAD,6),call(NATIVE,"spaceDistance","(DDDD)D")));
                return true;
            }
        }
        if (COLOR && owner.equals("RenderGlobal") && is(m.name,"spawnParticle0","func_190571_b")
                && m.desc.equals("(IZZDDDDDD[I)Lnet/minecraft/client/particle/Particle;")) {
            // Transform the computed squared distance, retaining the native
            // distance limit, particle settings and the factory's input values.
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==DADD) {
                AbstractInsnNode limit=nextCode(op);
                if (!(limit instanceof LdcInsnNode) || !(((LdcInsnNode)limit).cst instanceof Double)) continue;
                AbstractInsnNode compare=nextCode(limit);
                if (compare==null || compare.getOpcode()!=DCMPL) continue;
                m.instructions.insert(op,list(new VarInsnNode(DLOAD,4),new VarInsnNode(DLOAD,6),
                    new VarInsnNode(DLOAD,8),call(NATIVE,"spaceDistance","(DDDD)D")));
                return true;
            }
        }
        if (owner.equals("Minecraft") && is(m.name,"runTick","func_71407_l")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode site=(MethodInsnNode)op;
                if (site.owner.equals("net/minecraft/client/multiplayer/WorldClient")
                        && is(site.name,"doVoidFogParticles","func_73029_E") && site.desc.equals("(III)V")) {
                    m.instructions.insert(site,call(NATIVE,"spaceAnimate","()V"));
                    if (COLOR) return true;
                    break; // The classic input key loop is in this same method.
                }
            }
        }
        if (COLOR && owner.equals("InputHooks") && m.name.equals("onMouseTurn") && m.desc.equals(MOUSE_TURN))
            return filterEventTurn(m);
        if (!COLOR && Features.BLOCK_USE && owner.equals("PlayerControllerMP")) {
            if (is(m.name,"onPlayerRightClick","func_78760_a")) return classicPrediction(m,true);
            if (is(m.name,"sendUseItem","func_78769_a")) return classicPrediction(m,false);
        }
        if (COLOR && Features.BLOCK_USE && owner.equals("PlayerControllerMP")) {
            if (is(m.name,"processRightClickBlock","func_187099_a")) return clientPrediction(m,true);
            if (is(m.name,"processRightClick","func_187101_a")) return clientPrediction(m,false);
        }
        if (COLOR && owner.equals("RenderGlobal") && is(m.name,"renderBlockLayer","func_174977_a")
                && m.desc.equals(LAYER_DRAW)) return observeMeshes(m);
        if (COLOR && owner.equals("BlockFluidRenderer") && is(m.name,"renderFluid","func_178270_a")
                && m.desc.equals("(Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/block/state/IBlockState;"
                    + "Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/client/renderer/BufferBuilder;)Z")) {
            m.instructions.insert(list(ref(1),ref(3),call(NATIVE,"fluidView","("+OBJ+OBJ+")"+OBJ),
                new TypeInsnNode(CHECKCAST,"net/minecraft/world/IBlockAccess"),new VarInsnNode(ASTORE,1)));
            return true;
        }
        if (COLOR && owner.equals("BlockModelRenderer") && is(m.name,"renderModelFlat","func_187497_c"))
            return flatLightHook(m);
        if (COLOR && owner.equals("BlockModelRenderer$AmbientOcclusionFace")
                && is(m.name,"updateVertexBrightness","func_187491_a")) return aoFaceHook(m);
        if (COLOR && owner.equals("BlockInfo")) {
            if (m.name.equals("updateLightMatrix") && m.desc.equals("()V")) return blockInfoMatrixHook(m);
            if (m.name.equals("updateFlatLighting") && m.desc.equals("()V")) return flatLightHook(m);
        }
        if (COLOR && owner.equals("RenderChunk") && is(m.name,"rebuildChunk","func_178581_b")) {
            MethodInsnNode site = null;
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (op.getOpcode() != INVOKEVIRTUAL) continue;
                MethodInsnNode draw = (MethodInsnNode)op;
                if (draw.owner.equals("net/minecraft/client/renderer/BlockRendererDispatcher")
                        && is(draw.name,"renderBlock","func_175018_a")
                        && draw.desc.equals("(Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/util/math/BlockPos;"
                            + "Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/client/renderer/BufferBuilder;)Z")) {
                    if (site != null) return missingDraw("ambiguous block draw");
                    site = draw;
                }
            }
            if (site == null) return missingDraw("missing block draw");
            // Keep the dispatcher's invocation and its boolean result in the caller.
            // A failed draw has no emitted range and leaves no thread-local state.
            int args = m.maxLocals;
            m.maxLocals += 5;
            InsnList before = new InsnList();
            for (int i=3; i>=0; --i) before.add(new VarInsnNode(ASTORE, args+i));
            before.add(list(ref(args),ref(args+1),ref(args+3),call(NATIVE,"beginBlock","("+OBJ+OBJ+OBJ+")"+OBJ),
                new VarInsnNode(ASTORE,args+4)));
            for (int i=0; i<4; ++i) before.add(ref(args+i));
            m.instructions.insertBefore(site,before);
            m.instructions.insert(site,list(ref(args+4),call(NATIVE,"emitBlock","("+OBJ+")V")));
            return true;
        }
        if (!COLOR && owner.equals("RenderBlocks") && (is(m.name,"renderBlockLiquid","func_147721_p")
                && m.desc.equals("(Lnet/minecraft/block/Block;III)Z") || is(m.name,"getLiquidHeight","func_147729_a")
                && m.desc.equals("(IIILnet/minecraft/block/material/Material;)F"))) {
            // Do not mutate RenderBlocks.blockAccess. A nested renderer or a failed
            // native callback must still see its own unmodified region.
            int views=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==GETFIELD) {
                FieldInsnNode field=(FieldInsnNode)op;
                if (!field.owner.equals("net/minecraft/client/renderer/RenderBlocks")
                        || !field.desc.equals("Lnet/minecraft/world/IBlockAccess;")) continue;
                m.instructions.insert(op,list(call(NATIVE,"fluidView","("+OBJ+")"+OBJ),
                    new TypeInsnNode(CHECKCAST,"net/minecraft/world/IBlockAccess")));
                views++;
            }
            if (views==0) System.err.println("[Epoch Nexus] [Error] Missing native liquid reads in RenderBlocks."+m.name);
            return views!=0;
        }
        if (!COLOR && owner.equals("RenderBlocks") && is(m.name,"renderBlockByRenderType","func_147805_b")
                && m.desc.equals("(Lnet/minecraft/block/Block;III)Z")) {
            m.instructions.insert(list(ref(0),ref(1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4),
                call(NATIVE,"beginModel","("+OBJ+OBJ+"III)V")));
            for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode() == IRETURN)
                m.instructions.insertBefore(op,call(NATIVE,"endModel","()V"));
            return true;
        }
        if (!COLOR && owner.equals("Tessellator") && is(m.name,"addVertex","func_78377_a") && m.desc.equals("(DDD)V")) {
            m.instructions.insert(list(ref(0),new VarInsnNode(DLOAD,1),new VarInsnNode(DLOAD,3),new VarInsnNode(DLOAD,5),
                call(NATIVE,"modelVertex","("+OBJ+"DDD)V")));
            return true;
        }
        if (owner.equals("Minecraft")) {
            if (is(m.name,"launchIntegratedServer","func_71371_a")
                    && m.desc.equals("(Ljava/lang/String;Ljava/lang/String;Lnet/minecraft/world/WorldSettings;)V"))
                return guard(m,list(ref(1),call(HOOK,"canOpenWorld","(Ljava/lang/String;)Z")),true);
            if (is(m.name,"clickMouse","func_147116_af")) return guard(m,list(new InsnNode(ICONST_1),call(HOOK,"click","(Z)Z")),false);
            if (is(m.name,"rightClickMouse","func_147121_ag") && m.desc.equals("()V")) {
                // Only the block controller subtracts the storage BlockPos to obtain packet offsets.
                Origins origins=COLOR ? new Origins("net/minecraft/client/Minecraft",m) : null;
                FieldInsnNode hit=null;
                JumpInsnNode skip=null;
                MethodInsnNode hands=null, air=null;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (COLOR && op.getOpcode()==INVOKESTATIC && ((MethodInsnNode)op).name.equals("values")
                            && ((MethodInsnNode)op).desc.equals("()[Lnet/minecraft/util/EnumHand;")) {
                        if (hands!=null) throw new IllegalStateException("Ambiguous right-click hand loop");
                        hands=(MethodInsnNode)op;
                    }
                    if (COLOR && origins.rightClickGate(op)) {
                        if (skip!=null) throw new IllegalStateException("Ambiguous native right-click delay gate");
                        skip=(JumpInsnNode)op;
                    }
                    if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                    MethodInsnNode method=(MethodInsnNode)op;
                    if (!method.owner.equals("net/minecraft/client/multiplayer/PlayerControllerMP")) continue;
                    if (!COLOR && is(method.name,"sendUseItem","func_78769_a")) {
                        if (air!=null) throw new IllegalStateException("Ambiguous native air fallback");
                        air=method;
                    }
                    if (COLOR && is(method.name,"processRightClick","func_187101_a")
                            && method.desc.equals("(Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/world/World;"
                                +"Lnet/minecraft/util/EnumHand;)Lnet/minecraft/util/EnumActionResult;")) {
                        if (air!=null) throw new IllegalStateException("Ambiguous native air fallback");
                        air=method;
                    }
                    if (COLOR ? !is(method.name,"processRightClickBlock","func_187099_a")
                            : !is(method.name,"onPlayerRightClick","func_78760_a")) continue;
                    if (COLOR && !method.desc.equals("(Lnet/minecraft/client/entity/EntityPlayerSP;Lnet/minecraft/client/multiplayer/WorldClient;"
                            +"Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/EnumFacing;Lnet/minecraft/util/math/Vec3d;"
                            +"Lnet/minecraft/util/EnumHand;)Lnet/minecraft/util/EnumActionResult;")) continue;
                    AbstractInsnNode point=COLOR ? origins.input(op,1) : previousCode(op);
                    if (point==null || point.getOpcode()!=GETFIELD) continue;
                    FieldInsnNode field=(FieldInsnNode)point;
                    String hitOwner=COLOR ? "net/minecraft/util/math/RayTraceResult" : "net/minecraft/util/MovingObjectPosition";
                    if (!field.owner.equals(hitOwner) || !is(field.name,"hitVec","field_72307_f")) continue;
                    if (hit!=null) throw new IllegalStateException("Ambiguous native block hit point");
                    hit=field;
                }
                if (hit==null) throw new IllegalStateException("Missing native block hit point");
                if (!COLOR) {
                    if (Features.BLOCK_USE) {
                        if (air==null) throw new IllegalStateException("Missing native air fallback");
                        m.instructions.insertBefore(air,list(new InsnNode(ICONST_1),call(NATIVE,"airFallback","(Z)V")));
                        m.instructions.insert(air,list(new InsnNode(ICONST_0),call(NATIVE,"airFallback","(Z)V")));
                    }
                    m.instructions.insertBefore(hit,call(TERRAIN,"blockPoint","("+OBJ+")"+OBJ));
                    m.instructions.set(hit,new TypeInsnNode(CHECKCAST,"net/minecraft/util/Vec3"));
                    return guard(m,list(new InsnNode(ICONST_0),call(HOOK,"click","(Z)Z")),false);
                }
                if (skip==null) throw new IllegalStateException("Missing native right-click delay gate");
                if (hands==null) throw new IllegalStateException("Missing native right-click hand loop");
                if (Features.BLOCK_USE) {
                    if (air==null) throw new IllegalStateException("Missing native air fallback");
                    m.instructions.insertBefore(air,list(new InsnNode(DUP),call(HOOK,"airFallback","(Ljava/lang/Enum;)V")));
                    m.instructions.insert(air,list(new InsnNode(ACONST_NULL),call(HOOK,"airFallback","(Ljava/lang/Enum;)V")));
                }
                m.instructions.insert(hands,list(call(HOOK,"hands","([Ljava/lang/Object;)[Ljava/lang/Object;"),
                    new TypeInsnNode(CHECKCAST,"[Lnet/minecraft/util/EnumHand;")));
                // Keep the original field read and its evaluated value available to other transformers.
                m.instructions.insertBefore(hit,new InsnNode(DUP));
                m.instructions.insert(hit,list(call(TERRAIN,"blockPoint","("+OBJ+OBJ+")"+OBJ),
                    new TypeInsnNode(CHECKCAST,"net/minecraft/util/math/Vec3d")));
                m.instructions.insert(skip,list(new InsnNode(ICONST_0),call(HOOK,"click","(Z)Z"),new JumpInsnNode(IFNE,skip.label)));
                return true;
            }
            if (COLOR ? is(m.name,"runTickMouse","func_184124_aB","runTickKeyboard","func_184118_az")
                    : is(m.name,"runTick","func_71407_l")) {
                boolean changed=false;
                int uses=0;
                MethodInsnNode held=null;
                for (AbstractInsnNode op:m.instructions.toArray()) {
                    if (op.getOpcode()==INVOKESTATIC) {
                        MethodInsnNode n=(MethodInsnNode)op;
                        if (n.owner.equals("net/minecraft/client/settings/KeyBinding") && is(n.name,"setKeyBindState","func_74510_a")) {
                            m.instructions.set(op,call(NATIVE,"useKey","(IZ)V"));
                            changed=true;
                        } else if (n.owner.equals("org/lwjgl/input/Mouse") && n.name.equals("getEventDWheel")) {
                            m.instructions.insert(op,call(NATIVE,"wheel","(I)I"));
                            changed=true;
                        }
                    } else if (!COLOR && op.getOpcode()==INVOKEVIRTUAL) {
                        AbstractInsnNode key=op.getPrevious();
                        if (key==null || key.getOpcode()!=GETFIELD || !is(((FieldInsnNode)key).name,"keyBindUseItem","field_74313_G")) continue;
                        if (uses>0 && is(((MethodInsnNode)op).name,"isKeyDown","getIsKeyPressed","func_151470_d")) held=(MethodInsnNode)op;
                        if (!is(((MethodInsnNode)op).name,"isPressed","func_151468_f")) continue;
                        m.instructions.set(op,call(HOOK,"consumeUse","("+OBJ+")Z"));
                        uses++;
                    }
                }
                if (!COLOR) {
                    if (uses!=2 || held==null) throw new IllegalStateException("Missing use key dispatch");
                    m.instructions.set(held,call(HOOK,"repeatUse","("+OBJ+")Z"));
                    changed=true;
                }
                return changed;
            }
            if (COLOR && is(m.name,"processKeyBinds","func_184117_aA")) {
                int uses=0;
                MethodInsnNode held=null;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                    AbstractInsnNode key=previousCode(op);
                    if (key==null || key.getOpcode()!=GETFIELD || !is(((FieldInsnNode)key).name,"keyBindUseItem","field_74313_G")) continue;
                    if (uses>0 && is(((MethodInsnNode)op).name,"isKeyDown","func_151470_d")) held=(MethodInsnNode)op;
                    if (!is(((MethodInsnNode)op).name,"isPressed","func_151468_f")) continue;
                    m.instructions.set(op,call(HOOK,"consumeUse","("+OBJ+")Z"));
                    uses++;
                }
                if (uses!=2 || held==null) throw new IllegalStateException("Missing use key dispatch");
                m.instructions.set(held,call(HOOK,"repeatUse","("+OBJ+")Z"));
                return true;
            }
            if (is(m.name,"sendClickBlockToController","func_147115_a")) return guard(m,list(new VarInsnNode(ILOAD,1),call(HOOK,"hold","(Z)Z")),false);
            if (Features.BORDERLESS && is(m.name,"toggleFullscreen","func_71352_k")) return guard(m,list(call(HOOK,"fullscreen","()Z")),false);
            if (is(m.name,"setIngameFocus","func_71381_h")) return guard(m,list(call(HOOK,"blocksInput","()Z")),false);
            if (is(m.name,"updateDisplay",COLOR ? "func_175601_h" : "func_147120_f") && m.desc.equals("()V")) {
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode() != INVOKESTATIC) continue;
                    MethodInsnNode swap = (MethodInsnNode)op;
                    if (is(swap.owner,"org/lwjgl/opengl/Display","org/lwjglx/opengl/Display")
                            && swap.name.equals("update") && swap.desc.equals("()V")) {
                        m.instructions.insert(op,call(HOOK,"swapped","()V"));
                        return guard(m,list(call(HOOK,"holdDisplay","()Z")),false,
                            list(call(swap.owner,"processMessages","()V"),new InsnNode(RETURN)));
                    }
                }
            }
            if (is(m.name,"shutdownMinecraftApplet","func_71405_e")) { m.instructions.insert(call(HOOK,"cleanup","()V")); return true; }
            if (is(m.name,"runGameLoop","func_71411_J")) {
                boolean changed = false;
                if (!COLOR) {
                    m.instructions.insert(call(NATIVE,"drainInput","()V"));
                    changed = true;
                }
                for (AbstractInsnNode p : m.instructions.toArray()) {
                    if (!COLOR && p.getOpcode()==PUTFIELD && is(((FieldInsnNode)p).name,"isGamePaused","field_71445_n")) {
                        m.instructions.insertBefore(p,call(HOOK,"paused","(Z)Z"));
                        changed = true;
                    } else if (p.getOpcode()==INVOKESTATIC) {
                        MethodInsnNode n = (MethodInsnNode)p;
                        if (n.owner.equals("org/lwjgl/opengl/Display") && n.name.equals("sync") && n.desc.equals("(I)V")) {
                            m.instructions.set(n,call(HOOK,"limit","(I)V"));
                            changed = true;
                        }
                    } else if (p.getOpcode()==INVOKEVIRTUAL) {
                        MethodInsnNode n = (MethodInsnNode)p;
                        if (Features.AUDIO && n.owner.equals("net/minecraft/client/audio/SoundHandler")
                                && is(n.name,"setListener","func_147691_a")
                                && n.desc.equals(COLOR ? "(Lnet/minecraft/entity/Entity;F)V" : "(Lnet/minecraft/entity/player/EntityPlayer;F)V")) {
                            m.instructions.set(n,call(HOOK,"setListener","("+OBJ+OBJ+"F)V"));
                            changed = true;
                        }
                    }
                }
                return changed;
            }
        } else if (owner.equals("EntityRenderer")) {
            if (is(m.name,"updateCameraAndRender",COLOR ? "func_181560_a" : "func_78480_b")) {
                if (COLOR) return filterTurns(m);
                int count=0;
                String playerOwner="net/minecraft/client/entity/EntityClientPlayerMP";
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                    MethodInsnNode n=(MethodInsnNode)op;
                    if (n.owner.equals(playerOwner) && is(n.name,"turn","setAngles","func_70082_c")
                            && n.desc.equals("(FF)V")) {
                        m.instructions.set(op,call(NATIVE,"turn","("+OBJ+"FF)V"));
                        count++;
                    }
                }
                if (count!=2) throw new IllegalStateException("Missing native filtered mouse turns");
                return true;
            }
            if (is(m.name,"setupCameraTransform","func_78479_a") && m.desc.equals("(FI)V")) {
                for (AbstractInsnNode n : m.instructions.toArray()) if (n.getOpcode()==RETURN)
                    m.instructions.insertBefore(n,list(new VarInsnNode(FLOAD,1),call(HOOK,"camera","(F)V")));
                return true;
            }
            if (is(m.name,"renderWorld","func_78471_a") && m.desc.equals("(FJ)V")) {
                render(m);
                return guard(m,list(call(HOOK,"drawWorld","()Z")),true);
            }
            if (is(m.name,"renderWorldPass","func_175068_a")) return render(m);
        } else if (owner.equals(COLOR ? "ParticleManager" : "EffectRenderer")) {
            return particles(m);
        } else if (actorDispatcher(owner, m)) {
            return guard(m,list(ref(1),call(HOOK,"drawActor","("+OBJ+")Z")),true);
        } else if (COLOR && owner.equals("ChunkRenderContainer") && is(m.name,"preRenderChunk","func_178003_a")
                && m.desc.equals("(Lnet/minecraft/client/renderer/chunk/RenderChunk;)V")) {
            m.instructions.insert(list(ref(1),call(NATIVE,"transparentSection","("+OBJ+")V")));
            return true;
        } else if (owner.equals("GuiScreen") && is(m.name,"handleInput","func_146269_k")) {
            // 1.7 has no GuiScreenEvent.MouseInputEvent. Filter the same native
            // iteration before GuiContainer dispatches to both buttons and slots.
            if (!COLOR && (Features.LEGACY_INVENTORY || Features.HANDOFF_MANUAL))
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                    MethodInsnNode site=(MethodInsnNode)op;
                    if (is(site.name,"handleMouseInput","func_146274_d") && site.desc.equals("()V"))
                        m.instructions.set(site,call(NATIVE,"mouseInput","("+OBJ+")V"));
                }
            return guard(m,list(call(EVENTS,"routed","()Z")),false);
        } else if (owner.equals(COLOR ? "EntityPlayerSP" : "EntityClientPlayerMP") && is(m.name,"onUpdate","func_70071_h_"))
            return guard(m,list(call(HOOK,"clientActive","()Z")),true);
        return false;
    }

    private static boolean filterTurns(MethodNode m) {
        String player = "net/minecraft/client/entity/EntityPlayerSP";
        MethodInsnNode[] turns = new MethodInsnNode[2];
        int count = 0;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()!=INVOKEVIRTUAL && op.getOpcode()!=INVOKESTATIC) continue;
            MethodInsnNode call = (MethodInsnNode)op;
            if (call.getOpcode()==INVOKESTATIC) {
                if (!call.owner.equals(INPUT_HOOKS.replace('.','/')) || !call.name.equals("onMouseTurn")
                        || !call.desc.equals(MOUSE_TURN)) continue;
            } else {
                if (!player.equals(call.owner) || !"(FF)V".equals(call.desc)) continue;
                // 1.12.2 maps vg.c(FF)V on Entity, inherited by EntityPlayerSP.
                // A direct-owner remap can leave the inherited name in an SRG body.
                if (!is(call.name,"turn","func_70082_c") && !inheritedTurn(m,call)) continue;
            }
            if (count==turns.length) throw new IllegalStateException("Ambiguous native filtered mouse turns");
            turns[count++]=call;
        }
        if (count!=turns.length || !turns[0].name.equals(turns[1].name))
            throw new IllegalStateException("Missing native filtered mouse turns");
        AbstractInsnNode jump=nextCode(turns[0]);
        if (jump==null || jump.getOpcode()!=GOTO || previousCode(((JumpInsnNode)jump).label)!=turns[1])
            throw new IllegalStateException("Missing common native mouse turn continuation");
        if (turns[0].getOpcode()==INVOKESTATIC) {
            // Both native branches delegate to a cancelable event. Consume only its final angles.
            eventTurns=true;
            return false;
        }
        return guardTurns(m,((JumpInsnNode)jump).label,turns);
    }

    private static boolean filterEventTurn(MethodNode m) {
        MethodInsnNode turn=null;
        LabelNode canceled=null;
        for (AbstractInsnNode op:m.instructions.toArray()) {
            if (op.getOpcode()==IFNE) canceled=((JumpInsnNode)op).label;
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode call=(MethodInsnNode)op;
            if (!call.owner.equals("net/minecraft/client/entity/EntityPlayerSP") || !call.desc.equals("(FF)V")
                    || !is(call.name,"turn","func_70082_c","c")) continue;
            if (turn!=null) throw new IllegalStateException("Ambiguous native mouse turn after input event");
            turn=call;
        }
        if (turn==null || canceled==null || previousCode(canceled)!=turn)
            throw new IllegalStateException("Missing native mouse turn or cancellation target");
        return guardTurns(m,canceled,turn);
    }

    private static boolean guardTurns(MethodNode m, LabelNode done, MethodInsnNode... turns) {
        int actor=m.maxLocals, x=actor+1, y=actor+2;
        m.maxLocals+=3;
        for (MethodInsnNode turn : turns) {
            if (turn.name.equals("c")) turn.name="func_70082_c";
            // Replay the actual operands once. The borrowed input path alone
            // consumes this turn and can replay it if the remote owner declines.
            m.instructions.insertBefore(turn,list(new VarInsnNode(FSTORE,y),new VarInsnNode(FSTORE,x),new VarInsnNode(ASTORE,actor),
                ref(actor),new VarInsnNode(FLOAD,x),new VarInsnNode(FLOAD,y),call(NATIVE,"turn","("+OBJ+"FF)Z"),
                new JumpInsnNode(IFEQ,done),ref(actor),new VarInsnNode(FLOAD,x),new VarInsnNode(FLOAD,y)));
        }
        return true;
    }

    private static boolean inheritedTurn(MethodNode method, MethodInsnNode call) {
        if (!method.name.equals("func_181560_a") || !call.name.equals("c")) return false;
        AbstractInsnNode op=call;
        for (int opcode : new int[]{FMUL,I2F,ILOAD,FLOAD,FLOAD,GETFIELD}) {
            op=previousCode(op);
            if (op==null || op.getOpcode()!=opcode) return false;
        }
        FieldInsnNode player=(FieldInsnNode)op;
        return player.owner.equals("net/minecraft/client/Minecraft") && player.name.equals("field_71439_g")
            && player.desc.equals("L"+call.owner+";");
    }

    private static boolean missingDraw(String reason) {
        if (COLOR) drawFailure = reason;
        System.err.println("[Epoch Nexus] [Error] Cannot verify native scene capture: " + reason);
        return false;
    }

    private static boolean particles(MethodNode m) {
        String particle = "net/minecraft/client/particle/" + (COLOR ? "Particle" : "EntityFX");
        if (is(m.name, "addEffect", "func_78873_a") && m.desc.equals("(L"+particle+";)V")) {
            InsnList birth=list(ref(1),call(HOOK,"particleBorn","("+OBJ+")V"));
            birth.add(list(ref(1),call(NATIVE,"spaceBorn","("+OBJ+")V")));
            m.instructions.insert(birth);
            return true;
        }
        if (!is(m.name, "renderParticles", "func_78874_a") || !m.desc.equals("(Lnet/minecraft/entity/Entity;F)V")) return false;
        String signature = COLOR ? "(Lnet/minecraft/client/renderer/BufferBuilder;Lnet/minecraft/entity/Entity;FFFFFF)V"
            : "(Lnet/minecraft/client/renderer/Tessellator;FFFFFF)V";
        MethodInsnNode draw = null;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode call = (MethodInsnNode)op;
            if (call.owner.equals(particle) && call.desc.equals(signature) && is(call.name,"renderParticle","func_180434_a","func_70539_a")) {
                if (draw != null) return missingDraw("ambiguous particle draw");
                draw = call;
            }
        }
        // A replacement renderer without the native per-particle call cannot certify its pixels.
        if (draw == null) return missingDraw("missing particle draw");
        if (COLOR) {
            // Branch to the same framed continuation as a successful draw. Leave
            // the original receiver, arguments and invoke available to redirects.
            AbstractInsnNode continuation = nextCode(draw), load = draw;
            if (continuation == null || continuation.getOpcode() != GOTO)
                return missingDraw("missing particle loop continuation");
            for (int i=0; i<9; ++i) {
                load = previousCode(load);
                if (load == null || load.getOpcode() != (i<6 ? FLOAD : ALOAD))
                    return missingDraw("unexpected particle draw arguments");
            }
            m.instructions.insertBefore(load,list(ref(((VarInsnNode)load).var),call(NATIVE,"renderParticle","("+OBJ+")Z"),
                new JumpInsnNode(IFEQ,((JumpInsnNode)continuation).label)));
        } else m.instructions.set(draw,call(NATIVE,"renderParticle","("+OBJ+OBJ+"FFFFFF)V"));
        m.instructions.insert(call(HOOK,"beginParticles","()V"));
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()==RETURN) m.instructions.insertBefore(op,call(HOOK,"endParticles","()V"));
            if (!COLOR && op.getOpcode()==INVOKESTATIC) {
                MethodInsnNode call = (MethodInsnNode)op;
                if (call.owner.equals("org/lwjgl/opengl/GL11") && call.name.equals("glDepthMask") && call.desc.equals("(Z)V"))
                    m.instructions.insertBefore(op,call(HOOK,"particleDepth","(Z)Z"));
            }
        }
        return true;
    }

    private static boolean actorDispatcher(String owner, MethodNode m) {
        if (owner.equals("RenderManager")) {
            return is(m.name,"renderEntitySimple","func_147937_a") && m.desc.equals("(Lnet/minecraft/entity/Entity;F)Z")
                || is(m.name,"renderEntityStatic","func_147936_a","func_188388_a")
                    && m.desc.equals("(Lnet/minecraft/entity/Entity;FZ)" + (COLOR ? "V" : "Z"))
                || is(m.name,"renderMultipass","func_188389_a") && m.desc.equals("(Lnet/minecraft/entity/Entity;F)V");
        }
        return owner.equals("TileEntityRendererDispatcher") && is(m.name,"render","renderTileEntity","func_147544_a","func_180546_a")
            && m.desc.equals(COLOR ? "(Lnet/minecraft/tileentity/TileEntity;FI)V" : "(Lnet/minecraft/tileentity/TileEntity;F)V");
    }

    private static final String LAYER_DRAW="(Lnet/minecraft/util/BlockRenderLayer;DILnet/minecraft/entity/Entity;)I";

    // Follow the compiled object actually returned for a visible section.
    // Do not walk the private frustum or enqueue a replacement mesh.
    private static boolean observeMeshes(MethodNode m) {
        MethodInsnNode site=null;
        ArrayList<MethodInsnNode> counts=new ArrayList<>();
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()==INVOKEINTERFACE) {
                MethodInsnNode size=(MethodInsnNode)op;
                AbstractInsnNode previous=previousCode(op);
                if (size.owner.equals("java/util/List") && size.name.equals("size") && size.desc.equals("()I")
                        && previous instanceof FieldInsnNode && previous.getOpcode()==GETFIELD
                        && is(((FieldInsnNode)previous).name,"renderInfos","field_72755_R")) counts.add(size);
            }
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode read=(MethodInsnNode)op;
            if (!read.owner.equals("net/minecraft/client/renderer/chunk/RenderChunk")
                    || !is(read.name,"getCompiledChunk","func_178571_g")
                    || !read.desc.equals("()Lnet/minecraft/client/renderer/chunk/CompiledChunk;")) continue;
            if (site!=null) return missingDraw("ambiguous native compiled-section read");
            site=read;
        }
        if (site==null) return missingDraw("missing native compiled-section read");
        if (counts.isEmpty()) return missingDraw("missing native visible-section count");
        for (MethodInsnNode count : counts)
            m.instructions.insert(count,list(new InsnNode(DUP),ref(1),call(NATIVE,"meshPass","(I"+OBJ+")V")));
        m.instructions.insertBefore(site,new InsnNode(DUP));
        m.instructions.insert(site,list(new InsnNode(DUP_X1),ref(1),call(NATIVE,"mesh","("+OBJ+OBJ+OBJ+")V")));
        return true;
    }

    private static String directLayer(MethodInsnNode draw) {
        AbstractInsnNode actor=previousCode(draw),pass=previousCode(actor),time=previousCode(pass);
        if (time==null || actor.getOpcode()!=ALOAD || pass.getOpcode()!=ILOAD) return null;
        if (time.getOpcode()==F2D) {
            time=previousCode(time);
            if (time==null || time.getOpcode()!=FLOAD) return null;
        } else if (time.getOpcode()!=DLOAD) return null;
        AbstractInsnNode field=previousCode(time);
        if (field==null || field.getOpcode()!=GETSTATIC) return null;
        FieldInsnNode value=(FieldInsnNode)field;
        return value.owner.equals("net/minecraft/util/BlockRenderLayer") ? value.name : null;
    }

    private static void layerDraw(MethodNode m, MethodInsnNode draw) {
        String layer=directLayer(draw);
        if ("SOLID".equals(layer)) {
            m.instructions.insert(draw,call(HOOK,"solidTerrain","()V"));
        } else if ("TRANSLUCENT".equals(layer)) {
            m.instructions.insertBefore(draw,call(HOOK,"translucent","()V"));
            m.instructions.insert(draw,call(HOOK,"afterTranslucent","()V"));
        } else if ("CUTOUT".equals(layer) || "CUTOUT_MIPPED".equals(layer)) {
            m.instructions.insert(draw,list(new InsnNode("CUTOUT".equals(layer) ? ICONST_0 : ICONST_1),
                call(HOOK,"cutoutTerrain","(Z)V")));
        } else {
            // For a computed layer or a renderer loop, use the evaluated enum
            // value. Retain the receiver and return count on the original stack.
            int temp=m.maxLocals;
            m.maxLocals+=5;
            m.instructions.insertBefore(draw,list(new VarInsnNode(ASTORE,temp),new VarInsnNode(ISTORE,temp+1),
                new VarInsnNode(DSTORE,temp+2),new InsnNode(DUP),new VarInsnNode(ASTORE,temp+4),
                new InsnNode(DUP),call(NATIVE,"beforeLayer","("+OBJ+")V"),
                new VarInsnNode(DLOAD,temp+2),new VarInsnNode(ILOAD,temp+1),ref(temp)));
            m.instructions.insert(draw,list(ref(temp+4),call(NATIVE,"afterLayer","("+OBJ+")V")));
        }
    }

    // Both classic passes draw sky, low clouds and precipitation. 1.12 also draws a world border.
    // Guard just the world pass's calls, leaving other views and the surrounding GL state alone.
    private static boolean environment(String owner, MethodNode m) {
        AnalyzerAdapter frame=new AnalyzerAdapter(owner,m.access,m.name,m.desc,null);
        int sky=0, clouds=0, rain=0, border=0;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()==INVOKEVIRTUAL || op.getOpcode()==INVOKESPECIAL) {
                MethodInsnNode draw=(MethodInsnNode)op;
                boolean global=draw.owner.equals("net/minecraft/client/renderer/RenderGlobal");
                boolean renderer=draw.owner.equals(owner);
                boolean match=true;
                if (global && is(draw.name,"renderSky",COLOR ? "func_174976_a" : "func_72714_a")
                        && draw.desc.equals(COLOR ? "(FI)V" : "(F)V")) sky++;
                else if (renderer && is(draw.name,"renderCloudsCheck",COLOR ? "func_180437_a" : "func_82829_a")
                        && draw.desc.equals("(Lnet/minecraft/client/renderer/RenderGlobal;"+(COLOR ? "FIDDD)V" : "F)V"))) clouds++;
                else if (renderer && is(draw.name,"renderRainSnow","func_78474_d") && draw.desc.equals("(F)V")) rain++;
                else if (global && is(draw.name,"renderWorldBorder","func_180449_a")
                        && draw.desc.equals("(Lnet/minecraft/entity/Entity;F)V")) border++;
                else match=false;
                if (match) guardEnvironment(m,draw,frame);
            }
            op.accept(frame);
        }
        if (sky!=1 || clouds!=2 || rain!=1 || border!=(COLOR ? 1 : 0))
            System.err.println("[Epoch Nexus] [Error] Unexpected world environment calls: sky="+sky
                +", clouds="+clouds+", rain="+rain+", border="+border);
        return sky+clouds+rain+border>0;
    }

    private static void guardEnvironment(MethodNode m, MethodInsnNode draw, AnalyzerAdapter frame) {
        if (frame.stack==null || frame.stack.size()!=(Type.getArgumentsAndReturnSizes(draw.desc)>>2)) {
            missingDraw("unexpected world environment operands "+draw.name+draw.desc);
            return;
        }
        Object[] locals=frameLocals(frame).toArray(), stack=frameTypes(frame.stack).toArray();
        LabelNode run=new LabelNode(), done=new LabelNode();
        InsnList before=list(call(HOOK,"drawEnvironment","()Z"),new JumpInsnNode(IFNE,run));
        // Drop only the evaluated arguments and receiver. Do not re-evaluate any expression.
        for (int i=stack.length-1;i>=0;i--)
            before.add(new InsnNode(stack[i]==DOUBLE || stack[i]==LONG ? POP2 : POP));
        before.add(list(new JumpInsnNode(GOTO,done),run,new FrameNode(F_FULL,locals.length,locals,stack.length,stack)));
        m.instructions.insertBefore(draw,before);
        InsnList after=list(done);
        if (!followingFrame(draw)) after.add(new FrameNode(F_FULL,locals.length,locals,0,new Object[0]));
        m.instructions.insert(draw,after);
    }

    private static boolean render(MethodNode m) {
        boolean changed = false;
        for (AbstractInsnNode p : m.instructions.toArray()) {
            if (!(p instanceof MethodInsnNode)) continue;
            MethodInsnNode n = (MethodInsnNode)p;
            if (n.owner.equals(COLOR ? "net/minecraft/client/particle/ParticleManager" : "net/minecraft/client/particle/EffectRenderer")
                    && is(n.name,"renderLitParticles","func_78872_b") && n.desc.equals("(Lnet/minecraft/entity/Entity;F)V")) {
                m.instructions.set(n,call(NATIVE,"litParticles","("+OBJ+OBJ+"F)V"));
                changed=true;
                continue;
            }
            if (!n.owner.equals("net/minecraft/client/renderer/RenderGlobal")) continue;
            if (is(n.name,"renderEntities","func_147589_a","func_180446_a")
                    && n.desc.endsWith("Lnet/minecraft/client/renderer/culling/ICamera;F)V")) {
                m.instructions.insertBefore(n,call(HOOK,"beginActors","()V"));
                m.instructions.insert(n,call(HOOK,"endActors","()V"));
                changed = true;
                continue;
            }
            // Sky and low clouds reset the projection after the camera/frustum hook.
            if (is(n.name,"setupTerrain","func_174970_a","clipRenderersByFrustum","func_72729_a")) {
                m.instructions.insertBefore(n,call(HOOK,"terrainProjection","()V"));
                changed = true;
                continue;
            }
            if (!is(n.name,"sortAndRender","func_72719_a","renderBlockLayer","func_174977_a","func_174982_a")) continue;
            if (COLOR) {
                if (n.getOpcode()==INVOKEVIRTUAL && n.desc.equals(LAYER_DRAW)) {
                    layerDraw(m,n);
                    changed=true;
                }
                continue;
            }
            boolean translucent = false;
            int count = 0;
            for (AbstractInsnNode value=previousCode(n); value!=null && count++<20; value=previousCode(value)) {
                if (value.getOpcode()==ICONST_0 || value.getOpcode()==ICONST_1) {
                    translucent = value.getOpcode()==ICONST_1;
                    break;
                }
            }
            if (!translucent) continue;
            // No dependency on temporary local slots, the renderer implementation or its return type.
            m.instructions.insertBefore(n,call(HOOK,"translucent","()V"));
            m.instructions.insert(n,call(HOOK,"afterTranslucent","()V"));
            changed = true;
        }
        return changed;
    }

    private static boolean query(MethodNode m, InsnList args, String name, String parameters, boolean integer) {
        int local = m.maxLocals++;
        LabelNode resume = new LabelNode();
        args.add(call(TERRAIN,name,"("+parameters+")"+(integer ? "I" : OBJ)));
        args.add(new VarInsnNode(integer ? ISTORE : ASTORE, local));
        args.add(new VarInsnNode(integer ? ILOAD : ALOAD, local));
        args.add(new JumpInsnNode(integer ? IFLT : IFNULL,resume));
        args.add(new VarInsnNode(integer ? ILOAD : ALOAD,local));
        if (name.equals("chunk") && !integer) args.add(call(TERRAIN,"previous","("+OBJ+")"+OBJ));
        if (!integer) args.add(new TypeInsnNode(CHECKCAST,Type.getReturnType(m.desc).getInternalName()));
        args.add(new InsnNode(integer ? IRETURN : ARETURN));
        args.add(resume);
        if (!hasLeadingFrame(m)) args.add(new FrameNode(F_SAME,0,null,0,null));
        m.instructions.insert(args);
        return true;
    }

    private static final String LIGHTMAP_DESC = "(Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/util/math/BlockPos;)I";

    private static boolean flatLightHook(MethodNode m) {
        boolean changed = false;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode() != INVOKEINTERFACE) continue;
            MethodInsnNode call = (MethodInsnNode) op;
            if (call.owner.equals("net/minecraft/block/state/IBlockState")
                    && is(call.name, "getPackedLightmapCoords", "func_185889_a")
                    && call.desc.equals(LIGHTMAP_DESC)) {
                m.instructions.set(op, call(TERRAIN, "opticFlatLightmap", "(" + OBJ + OBJ + OBJ + ")I"));
                changed = true;
            }
        }
        return changed;
    }

    private static boolean blockInfoMatrixHook(MethodNode m) {
        int posSlot = -1;
        boolean changed = false;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode() != INVOKEINTERFACE) continue;
            MethodInsnNode call = (MethodInsnNode) op;
            if (!call.owner.equals("net/minecraft/block/state/IBlockState")) continue;
            if (call.name.equals("getLightOpacity") && call.desc.equals(LIGHTMAP_DESC)) {
                AbstractInsnNode prev = previousCode(op);
                if (prev instanceof VarInsnNode && prev.getOpcode() == ALOAD) posSlot = ((VarInsnNode) prev).var;
                m.instructions.set(op, call(TERRAIN, "opticStateOpacity", "(" + OBJ + OBJ + OBJ + ")I"));
                changed = true;
            } else if (is(call.name, "getPackedLightmapCoords", "func_185889_a") && call.desc.equals(LIGHTMAP_DESC)) {
                m.instructions.set(op, call(TERRAIN, "opticLightmap", "(" + OBJ + OBJ + OBJ + ")I"));
                changed = true;
            } else if (is(call.name, "getAmbientOcclusionLightValue", "func_185892_j") && call.desc.equals("()F")) {
                if (posSlot < 0) throw new IllegalStateException("Missing BlockInfo position slot");
                m.instructions.insertBefore(op, list(ref(0),
                    new FieldInsnNode(GETFIELD, "net/minecraftforge/client/model/pipeline/BlockInfo",
                        "world", "Lnet/minecraft/world/IBlockAccess;"),
                    ref(posSlot)));
                m.instructions.set(op, call(TERRAIN, "opticAo", "(" + OBJ + OBJ + OBJ + ")F"));
                changed = true;
            }
        }
        return changed;
    }

    private static boolean aoFaceHook(MethodNode m) {
        boolean changed = false;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode() != INVOKEINTERFACE) continue;
            MethodInsnNode call = (MethodInsnNode) op;
            if (call.owner.equals("net/minecraft/block/state/IBlockState")
                    && is(call.name, "getPackedLightmapCoords", "func_185889_a")
                    && call.desc.equals(LIGHTMAP_DESC)) {
                m.instructions.set(op, call(TERRAIN, "opticFlatLightmap", "(" + OBJ + OBJ + OBJ + ")I"));
                changed = true;
            } else if (call.owner.equals("net/minecraft/world/IBlockAccess")
                    && is(call.name, "getBlockState", "func_180495_p")
                    && call.desc.equals("(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;")) {
                AbstractInsnNode next = nextCode(op);
                if (next == null || next.getOpcode() != INVOKEINTERFACE) continue;
                MethodInsnNode prop = (MethodInsnNode) next;
                if (!prop.owner.equals("net/minecraft/block/state/IBlockState")) continue;
                if (is(prop.name, "getAmbientOcclusionLightValue", "func_185892_j") && prop.desc.equals("()F")) {
                    m.instructions.remove(op);
                    m.instructions.set(prop, call(TERRAIN, "opticAoAt", "(" + OBJ + OBJ + ")F"));
                    changed = true;
                } else if (is(prop.name, "isTranslucent", "func_185895_e") && prop.desc.equals("()Z")) {
                    m.instructions.remove(op);
                    m.instructions.set(prop, call(TERRAIN, "opticTranslucentAt", "(" + OBJ + OBJ + ")Z"));
                    changed = true;
                } else if (is(prop.name, "isOpaqueCube", "func_185914_p") && prop.desc.equals("()Z")) {
                    m.instructions.remove(op);
                    m.instructions.set(prop, call(TERRAIN, "opticOpaqueCubeAt", "(" + OBJ + OBJ + ")Z"));
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static final String LIGHT_FOR="(Lnet/minecraft/world/EnumSkyBlock;Lnet/minecraft/util/math/BlockPos;)I";

    // Keep the sky, bounds and neighbor-brightness branches. The direct
    // alternative calls Chunk.getLightFor, which a lighting engine can replace.
    private static boolean neighborLight(String owner, MethodNode m) {
        AnalyzerAdapter frame=new AnalyzerAdapter(owner,m.access,m.name,m.desc,null);
        boolean hooked=false;
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/world/chunk/Chunk") && is(n.name,"getLightFor","func_177413_a")
                        && n.desc.equals(LIGHT_FOR)) {
                    if (frame.stack==null || frame.stack.size()!=3)
                        throw new IllegalStateException("Unexpected chunk light operands in "+owner+"."+m.name);
                    int mode=m.maxLocals, pos=mode+1;
                    m.maxLocals+=2;
                    LabelNode local=new LabelNode(), done=new LabelNode();
                    ArrayList<Object> locals=frameLocals(frame);
                    Object[] original=locals.toArray();
                    for (int i=frame.locals.size();i<mode;i++) locals.add(TOP);
                    locals.add(frame.stack.get(1));
                    locals.add(frame.stack.get(2));
                    m.instructions.insertBefore(op,list(new VarInsnNode(ASTORE,pos),new VarInsnNode(ASTORE,mode),
                        new InsnNode(DUP),ref(mode),ref(pos),call(TERRAIN,"light","("+OBJ+OBJ+OBJ+")I"),
                        new InsnNode(DUP),new JumpInsnNode(IFLT,local),new InsnNode(SWAP),new InsnNode(POP),
                        new JumpInsnNode(GOTO,done),local,new FrameNode(F_FULL,locals.size(),locals.toArray(),2,
                            new Object[]{frame.stack.get(0),INTEGER}),new InsnNode(POP),ref(mode),ref(pos)));
                    InsnList after=list(done);
                    if (!followingFrame(op)) after.add(new FrameNode(F_FULL,original.length,original,1,new Object[]{INTEGER}));
                    m.instructions.insert(op,after);
                    hooked=true;
                }
            }
            op.accept(frame);
        }
        return hooked;
    }

    private static boolean reads(String owner, MethodNode m) {
        if (!COLOR && owner.equals("Chunk") && is(m.name,"canBlockSeeTheSky","func_76619_d") && m.desc.equals("(III)Z")) {
            for (AbstractInsnNode n:m.instructions.toArray()) if (n.getOpcode()==IRETURN) {
                InsnList pos=position();
                pos.add(call(TERRAIN,"canSeeSky","(Z"+CLASSIC_POS+")Z"));
                m.instructions.insertBefore(n,pos);
            }
            return true;
        }
        if (!COLOR && owner.equals("World") && is(m.name,"computeLightValue","func_98179_a","updateLightByType","func_147463_c",
                "notifyBlocksOfNeighborChange","func_147459_d","func_147441_b","func_147453_f")) {
            boolean changed=false;
            for (AbstractInsnNode n:m.instructions.toArray()) if (n.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode site=(MethodInsnNode)n;
                if (site.owner.equals("net/minecraft/block/Block") && is(site.name,"getLightOpacity","getLightValue")
                        && site.desc.equals("(Lnet/minecraft/world/IBlockAccess;III)I")) {
                    m.instructions.set(n,call(TERRAIN,site.name.equals("getLightValue") ? "emission" : "opacity","("+OBJ+CLASSIC_POS+")I"));
                    changed=true;
                } else if (site.owner.equals("net/minecraft/world/World") && is(site.name,"notifyBlockOfNeighborChange","func_147460_e")
                        && site.desc.equals("(IIILnet/minecraft/block/Block;)V")) {
                    m.instructions.insertBefore(n,list(new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3)));
                    m.instructions.set(n,call(TERRAIN,"neighborChanged","("+CLASSIC_POS+OBJ+"III)V"));
                    changed=true;
                } else if (site.owner.equals("net/minecraft/block/Block") && site.name.equals("onNeighborChange")
                        && site.desc.equals("(Lnet/minecraft/world/IBlockAccess;IIIIII)V")) {
                    m.instructions.set(n,call(TERRAIN,"neighborOutput","("+OBJ+CLASSIC_POS+"III)V"));
                    changed=true;
                }
            }
            return changed;
        }
        if (owner.equals("Chunk") && is(m.name,"getHeightValue","func_76611_b") && m.desc.equals("(II)I")) {
            for (AbstractInsnNode n : m.instructions.toArray()) if (n.getOpcode()==IRETURN)
                m.instructions.insertBefore(n,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),
                    call(TERRAIN,"height","(I"+OBJ+"II)I")));
            return true;
        }
        if (owner.equals("World") && is(m.name,"markTileEntityChunkModified","func_147476_b","markChunkDirty","func_175646_b")) {
            InsnList code = position();
            code.add(call(TERRAIN,"tileChanged","("+POS+")V"));
            m.instructions.insert(code);
            return true;
        }
        if (owner.equals("Chunk") && is(m.name,"setLightFor","func_177431_a","setLightValue","func_76633_a")) {
            m.instructions.insert(COLOR ? list(ref(0),ref(2),call(TERRAIN,"lightChanged","("+OBJ+OBJ+")V"))
                : list(ref(0),new VarInsnNode(ILOAD,3),call(TERRAIN,"lightChanged","("+OBJ+"I)V")));
            return true;
        }
        if (COLOR && is(owner,"World","ChunkCache") && m.desc.endsWith("Lnet/minecraft/util/EnumFacing;)I")) {
            if (is(m.name,"getStrongPower","func_175627_a"))
                return query(m,list(ref(0),ref(1),ref(2)),"directSignal",POS+OBJ,true);
            if (is(m.name,"getRedstonePower","func_175651_c"))
                return query(m,list(ref(0),ref(1),ref(2)),"signal",POS+OBJ,true);
        }
        if (!COLOR && is(owner,"World","ChunkCache") && m.desc.equals("(IIII)I")) {
            if (is(m.name,"isBlockProvidingPowerTo","func_72879_k"))
                return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4)),"directSignal",CLASSIC_POS+"I",true);
            if (is(m.name,"getIndirectPowerLevelTo","func_72878_l"))
                return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4)),"signal",CLASSIC_POS+"I",true);
        }
        if (owner.equals("World") && is(m.name,"destroyBlock","func_175655_b","func_147480_a")) {
            if (COLOR) return query(m,list(ref(0),ref(1),new VarInsnNode(ILOAD,2)),"destroy",POS+"Z",true);
            return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4)),"destroy",CLASSIC_POS+"Z",true);
        }
        if ((owner.equals("World") || owner.equals("Chunk"))
                && is(m.name,"getTileEntity","func_147438_o","func_175625_s","func_177424_a","func_150806_e")) {
            InsnList check = position();
            check.add(call(TERRAIN,"nativeCallback","("+POS+")Z"));
            InsnList reply = position();
            reply.add(call(TERRAIN,"tile","("+POS+")"+OBJ));
            reply.add(new TypeInsnNode(CHECKCAST,Type.getReturnType(m.desc).getInternalName()));
            reply.add(new InsnNode(ARETURN));
            return guard(m,check,true,reply);
        }
        if (owner.equals("Chunk") && is(m.name,"addTileEntity","func_177426_a","func_150812_a",
                "removeTileEntity","func_150805_f","func_177425_e") && m.desc.startsWith(COLOR ? "(Lnet/minecraft/util/math/BlockPos;" : "(III")) {
            InsnList check = position();
            check.add(call(TERRAIN,"nativeDevice","("+POS+")Z"));
            return guard(m,check,true);
        }
        if (COLOR) {
            if (owner.equals("Chunk") && is(m.name,"getBlockState","func_186032_a") && m.desc.startsWith("(III)"))
                return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3)),
                    "chunkBlock",OBJ+"III",false);
            if (is(m.name,"getBlockState","func_180495_p","func_177435_g") && m.desc.startsWith("(Lnet/minecraft/util/math/BlockPos;)"))
                return query(m,position(),"block",POS,false);
            if (is(m.name,"getLightFor","func_175628_b","func_175642_b","func_177413_a") && m.desc.equals(LIGHT_FOR))
                return query(m,list(ref(0),ref(1),ref(2)),"light",OBJ+POS,true);
            if (owner.equals("World") && is(m.name,"checkLight","func_175664_x")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;)Z")) {
                m.instructions.insert(list(ref(0),ref(1),call(TERRAIN,"observeLightCheck","("+OBJ+OBJ+")V")));
                return true;
            }
            if (owner.equals("World") && is(m.name,"checkLightFor","func_180500_c")
                    && m.desc.equals("(Lnet/minecraft/world/EnumSkyBlock;Lnet/minecraft/util/math/BlockPos;)Z")) {
                int opacities = 0;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode() != INVOKEVIRTUAL) continue;
                    MethodInsnNode call = (MethodInsnNode) op;
                    if (call.owner.equals("net/minecraft/block/Block") && call.name.equals("getLightOpacity")
                            && call.desc.equals("(Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/util/math/BlockPos;)I")) {
                        m.instructions.set(op, call(TERRAIN, "opticBlockOpacity", "(" + OBJ + OBJ + OBJ + OBJ + ")I"));
                        opacities++;
                    }
                }
                if (opacities != 1) throw new IllegalStateException("Missing World.checkLightFor opacity site: " + opacities);
                lightCheckScope(m);
                return true;
            }
            if (owner.equals("World") && is(m.name,"getRawLight","func_175638_a")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/world/EnumSkyBlock;)I")) {
                int lights = 0, opacities = 0;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode() != INVOKEVIRTUAL) continue;
                    MethodInsnNode call = (MethodInsnNode) op;
                    if (!call.owner.equals("net/minecraft/block/Block")
                            || !call.desc.equals("(Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/util/math/BlockPos;)I")) continue;
                    if (call.name.equals("getLightValue")) {
                        m.instructions.set(op, call(TERRAIN, "opticBlockLight", "(" + OBJ + OBJ + OBJ + OBJ + ")I"));
                        lights++;
                    } else if (call.name.equals("getLightOpacity")) {
                        m.instructions.set(op, call(TERRAIN, "opticBlockOpacity", "(" + OBJ + OBJ + OBJ + OBJ + ")I"));
                        opacities++;
                    }
                }
                if (lights != 1 || opacities != 1)
                    throw new IllegalStateException("Missing World.getRawLight optical sites: " + lights + "/" + opacities);
                return true;
            }
            if (owner.equals("Chunk") && is(m.name,"getBlockLightOpacity","func_150808_b")
                    && m.desc.equals("(III)I")) {
                nativeOpacityScope(m);
                return true;
            }
            if (owner.equals("Chunk") && is(m.name,"canSeeSky","func_177444_d")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;)Z")) {
                for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode() == IRETURN)
                    m.instructions.insertBefore(op, list(ref(0), ref(1), call(TERRAIN, "canSeeSky", "(Z" + OBJ + OBJ + ")Z")));
                return true;
            }
            if (owner.equals("Chunk") && (is(m.name,"relightBlock","func_76615_h") && m.desc.equals("(III)V")
                    || is(m.name,"generateSkylightMap","func_76603_b") && m.desc.equals("()V"))) {
                boolean changed = false;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode() != INVOKEVIRTUAL) continue;
                    MethodInsnNode call = (MethodInsnNode) op;
                    if (call.owner.equals("net/minecraft/world/chunk/storage/ExtendedBlockStorage")
                            && is(call.name, "setSkyLight", "func_76657_c") && call.desc.equals("(IIII)V")) {
                        m.instructions.insertBefore(op, ref(0));
                        m.instructions.set(op, call(TERRAIN, "setSkyLight", "(" + OBJ + "IIII" + OBJ + ")V"));
                        changed = true;
                    }
                }
                return changed;
            }
            if (owner.equals("Chunk") && is(m.name,"getLightSubtracted","func_177443_a")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;I)I")) {
                for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode() == IRETURN)
                    m.instructions.insertBefore(op, list(ref(0), ref(1), new VarInsnNode(ILOAD, 2),
                        call(TERRAIN, "emptySubtractedLight", "(I" + OBJ + OBJ + "I)I")));
                return query(m,list(ref(0),ref(1),new VarInsnNode(ILOAD,2)),"combined",OBJ+OBJ+"I",true);
            }
            if (owner.equals("Chunk") && is(m.name,"isEmptyBetween","func_76606_c") && m.desc.equals("(II)Z")) {
                boolean changed=false;
                for (AbstractInsnNode op : m.instructions.toArray()) {
                    if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                    MethodInsnNode call=(MethodInsnNode)op;
                    if (!call.owner.equals("net/minecraft/world/chunk/storage/ExtendedBlockStorage")
                            || !is(call.name,"isEmpty","func_76663_a") || !call.desc.equals("()Z")) continue;
                    m.instructions.insertBefore(op,new InsnNode(DUP));
                    m.instructions.insert(op,call(TERRAIN,"emptyInRange","("+OBJ+"Z)Z"));
                    changed=true;
                }
                return changed;
            }
            // The single-position overload reads undarkened light. The boolean
            // overload first selects neighbors, then passes the real sky subtraction.
            if (owner.equals("World") && is(m.name,"getLight","func_175699_k")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;)I"))
                return query(m,list(ref(0),ref(1),new InsnNode(ICONST_0)),"combined",OBJ+OBJ+"I",true);
        } else {
            if (is(m.name,"getBlock","func_147439_a","func_150810_a") && m.desc.startsWith("(III)"))
                return query(m,position(),"block",POS,false);
            if (is(m.name,"getBlockMetadata","func_72805_g","func_76628_c"))
                return query(m,position(),"meta",POS,true);
            if (is(m.name,"getSavedLightValue","func_72972_b","func_76614_a","getSkyBlockTypeBrightness","func_72925_a",
                    "getSpecialBlockBrightness","func_72810_a","func_72812_b"))
                return query(m,list(ref(0),ref(1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4)),
                    "light",OBJ+POS,true);
            if (owner.equals("World") && is(m.name,"getBlockLightValue","func_72957_l","getBlockLightValue_do","func_72849_a"))
                return query(m,position(),"combined",POS,true);
        }
        return false;
    }

    /** Keep the view's lifetime out of the global counter, Forge constructors and capabilities. */
    private static boolean actorConstructor(ClassNode type) {
        if (type.interfaces.contains(BASE+"ActorLink$Guarded")) return false;
        boolean counter=false, events=false;
        for(Object entry:type.methods) {
            MethodNode m=(MethodNode)entry;
            if (!m.name.equals("<init>")) continue;
            for(AbstractInsnNode node:m.instructions.toArray()) {
                AbstractInsnNode next = nextCode(node), prev = previousCode(node), prev2 = previousCode(prev);
                if(node.getOpcode()==IADD && next instanceof FieldInsnNode
                        && next.getOpcode()==PUTSTATIC && ((FieldInsnNode)next).owner.equals(type.name)
                        && prev!=null && prev.getOpcode()==ICONST_1 && prev2!=null && prev2.getOpcode()==DUP) {
                    m.instructions.insertBefore(node,ref(0));
                    m.instructions.set(node,call(BASE+"ActorLink","advance","(II"+OBJ+")I"));
                    counter=true;
                } else if(node.getOpcode()==GETSTATIC && ((FieldInsnNode)node).name.equals("EVENT_BUS")
                        && next instanceof TypeInsnNode
                        && ((TypeInsnNode)next).desc.endsWith("EntityEvent$EntityConstructing")) {
                    LabelNode run=new LabelNode();
                    m.instructions.insertBefore(node,list(ref(0),new TypeInsnNode(INSTANCEOF,BASE+"ActorReference"),
                            new JumpInsnNode(IFEQ,run),new InsnNode(RETURN),run,
                            new FrameNode(F_FULL,2,new Object[]{type.name,"net/minecraft/world/World"},0,new Object[0])));
                    events=true;
                }
            }
        }
        if (counter && events) type.interfaces.add(BASE+"ActorLink$Guarded");
        return counter || events;
    }

    private static boolean actorLists(MethodNode m) {
        String box=COLOR ? "Lnet/minecraft/util/math/AxisAlignedBB;" : "Lnet/minecraft/util/AxisAlignedBB;";
        if ((COLOR ? is(m.name,"getCollisionBoxes","func_184144_a") : is(m.name,"getCollidingBoundingBoxes","func_72945_a"))
                && m.desc.equals("(Lnet/minecraft/entity/Entity;"+box+")Ljava/util/List;")) {
            int sites=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/world/World") && n.desc.equals(m.desc)
                        && is(n.name,"getEntitiesWithinAABBExcludingEntity","func_72839_b")) {
                    m.instructions.set(n,call(BASE+"NativeActors","collisionCandidates","("+OBJ+OBJ+OBJ+")Ljava/util/List;"));
                    sites++;
                }
            }
            if (sites!=1) throw new IllegalStateException("Expected one native collision entity query, found "+sites);
            return true;
        }
        String selector=COLOR ? "Lcom/google/common/base/Predicate;" : "Lnet/minecraft/command/IEntitySelector;";
        String tail=box+selector+")Ljava/util/List;";
        boolean merge=m.desc.equals("(Lnet/minecraft/entity/Entity;"+tail) || m.desc.equals("(Ljava/lang/Class;"+tail);
        boolean players=m.desc.startsWith("(DDD") && m.desc.endsWith(")Lnet/minecraft/entity/player/EntityPlayer;");
        if ((!merge && !players) || (m.access&ACC_STATIC)!=0) return false;
        if (merge) {
            m.instructions.insert(list(ref(0),ref(3),call(BASE+"NativeActors","eligible","("+OBJ+selector+")"+selector),
                new VarInsnNode(ASTORE,3)));
        }
        boolean changed=false;
        for (AbstractInsnNode node:m.instructions.toArray()) {
            if (merge && node.getOpcode()==ARETURN) {
                m.instructions.insertBefore(node,list(ref(0),ref(1),ref(2),ref(3),call(BASE+"NativeActors",
                    "merge","(Ljava/util/List;"+OBJ+OBJ+OBJ+OBJ+")Ljava/util/List;")));
                changed=true;
            }
            if (players && node.getOpcode()==GETFIELD && ((FieldInsnNode)node).desc.equals("Ljava/util/List;")
                    && is(((FieldInsnNode)node).name,"playerEntities","field_73010_i")) {
                m.instructions.insert(node,list(ref(0),call(BASE+"NativeActors","players","(Ljava/util/List;"+OBJ+")Ljava/util/List;")));
                changed=true;
            }
        }
        return changed;
    }

    private static AbstractInsnNode previousCode(AbstractInsnNode op) {
        if (op == null) return null;
        do { op=op.getPrevious(); } while (op!=null && op.getOpcode()<0);
        return op;
    }

    private static AbstractInsnNode nextCode(AbstractInsnNode op) {
        if (op == null) return null;
        do { op=op.getNext(); } while (op!=null && op.getOpcode()<0);
        return op;
    }

    // Earlier transformers can renumber locals. Identify each saved delta by its native
    // copy from a method argument and its later comparison with the resolved movement.
    private static int savedDelta(AbstractInsnNode sweep, int argument) {
        int slot=-1;
        for (AbstractInsnNode op=sweep.getNext(); op!=null; op=op.getNext()) {
            if (op.getOpcode()!=DCMPL && op.getOpcode()!=DCMPG) continue;
            AbstractInsnNode actual=previousCode(op);
            if (actual==null || actual.getOpcode()!=DLOAD || ((VarInsnNode)actual).var!=argument) continue;
            AbstractInsnNode saved=previousCode(actual);
            if (saved==null || saved.getOpcode()!=DLOAD || ((VarInsnNode)saved).var<8) continue;
            int candidate=((VarInsnNode)saved).var;
            if (slot!=-1 && slot!=candidate) throw new IllegalStateException("Ambiguous saved motion for argument "+argument);
            slot=candidate;
        }
        for (AbstractInsnNode op=sweep.getPrevious(); op!=null; op=op.getPrevious()) {
            if (op.getOpcode()!=DSTORE || ((VarInsnNode)op).var!=slot) continue;
            AbstractInsnNode source=previousCode(op);
            if (source!=null && source.getOpcode()==DLOAD && ((VarInsnNode)source).var==argument) return slot;
            break;
        }
        throw new IllegalStateException("Missing saved motion for argument "+argument);
    }

    // After piston, web and sneak-edge adjustments, before the sweep and step-up retry.
    // Keep the saved deltas in sync so step-up cannot retry the original through-wall move.
    private static void movingSpace(MethodNode m) {
        int sweeps=0, contacts=0, base=COLOR ? 2 : 1;
        String boxDesc=COLOR ? "(DDD)Lnet/minecraft/util/math/AxisAlignedBB;" : "(DDD)Lnet/minecraft/util/AxisAlignedBB;";
        for (AbstractInsnNode op : m.instructions.toArray()) {
            if (op instanceof MethodInsnNode) {
                MethodInsnNode call=(MethodInsnNode)op;
                // A step retry can reload the saved deltas into the same argument slots.
                // Only the initial sweep owns the displacement adjustment.
                if (sweeps>0) continue;
                if (!is(call.name,"expand","addCoord","func_72321_a") || !call.desc.equals(boxDesc)) continue;
                AbstractInsnNode first=op;
                int axis=base+4;
                while (axis>=base) {
                    AbstractInsnNode load=previousCode(first);
                    if (load==null || load.getOpcode()!=DLOAD || ((VarInsnNode)load).var!=axis) break;
                    first=load;
                    axis-=2;
                }
                if (axis!=base-2) continue;
                InsnList code=list(ref(0),new VarInsnNode(DLOAD,base),new VarInsnNode(DLOAD,base+2),new VarInsnNode(DLOAD,base+4),
                    call(TERRAIN,"spaceMotion","("+OBJ+"DDD)"+OBJ));
                for (int i=0;i<3;i++) {
                    int argument=base+i*2;
                    int saved=savedDelta(first,argument);
                    code.add(new InsnNode(DUP));
                    code.add(new VarInsnNode(DLOAD,argument));
                    code.add(new InsnNode(ICONST_0+i));
                    code.add(call(TERRAIN,"spaceComponent","("+OBJ+"DI)D"));
                    code.add(new InsnNode(DUP2));
                    code.add(new VarInsnNode(DSTORE,argument));
                    code.add(new VarInsnNode(DSTORE,saved));
                }
                code.add(new InsnNode(POP));
                m.instructions.insertBefore(first,code);
                sweeps++;
            } else if (op.getOpcode()==PUTFIELD && is(((FieldInsnNode)op).name,"collided","isCollided","field_70132_H")) {
                m.instructions.insert(op,list(ref(0),call(TERRAIN,"spaceContact","("+OBJ+")V")));
                contacts++;
            }
        }
        if (sweeps!=1 || contacts!=1) throw new IllegalStateException("Unexpected moving space hooks "+sweeps+"/"+contacts);
        m.maxStack+=7;
    }

    @SuppressWarnings("unchecked")
    private static void nativeOpacityScope(MethodNode m) {
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==IRETURN)
            m.instructions.insertBefore(op,call(TERRAIN,"endNativeOpacity","()V"));
        m.instructions.insert(list(call(TERRAIN,"beginNativeOpacity","()V"),start));
        m.instructions.add(list(end,handler,new FrameNode(F_FULL,1,new Object[]{"net/minecraft/world/chunk/Chunk"},
            1,new Object[]{"java/lang/Throwable"}),call(TERRAIN,"endNativeOpacity","()V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
    }

    @SuppressWarnings("unchecked")
    private static void lightCheckScope(MethodNode m) {
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==IRETURN)
            m.instructions.insertBefore(op,list(ref(0),call(TERRAIN,"endLightCheck","("+OBJ+")V")));
        m.instructions.insert(list(ref(0),call(TERRAIN,"beginLightCheck","("+OBJ+")V"),start));
        m.instructions.add(list(end,handler,new FrameNode(F_FULL,1,new Object[]{"net/minecraft/world/World"},
            1,new Object[]{"java/lang/Throwable"}),ref(0),call(TERRAIN,"endLightCheck","("+OBJ+")V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
    }

    // World runs the native scan as a single private call. Its early returns and
    // exceptions must both release the read scope before a later native mutation.
    @SuppressWarnings("unchecked")
    private static void collisionScan(MethodNode m) {
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==IRETURN || op.getOpcode()==ARETURN)
            m.instructions.insertBefore(op,list(ref(0),call(TERRAIN,"endScan","("+OBJ+")V")));
        m.instructions.insert(list(ref(0),call(TERRAIN,"beginScan","("+OBJ+")V"),start));
        m.instructions.add(list(end,handler,new FrameNode(F_FULL,1,new Object[]{"net/minecraft/world/World"},
            1,new Object[]{"java/lang/Throwable"}),ref(0),call(TERRAIN,"endScan","("+OBJ+")V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
    }

    // The vanilla DDA reassigns slot 1. Keep the original origin or delegated
    // ownership scope just after the arguments, ahead of the scan's locals.
    private static void worldRay(MethodNode m) {
        String origin="java/lang/Object";
        String hit=COLOR ? "net/minecraft/util/math/RayTraceResult" : "net/minecraft/util/MovingObjectPosition";
        int returns=0,candidates=0,reads=0;
        for (AbstractInsnNode op:m.instructions.toArray()) {
            if (op instanceof VarInsnNode && ((VarInsnNode)op).var>=6) ((VarInsnNode)op).var++;
            if (op instanceof IincInsnNode && ((IincInsnNode)op).var>=6) ((IincInsnNode)op).var++;
            if (op instanceof FrameNode) {
                FrameNode frame=(FrameNode)op;
                if (frame.type==F_FULL || frame.type==F_NEW) {
                    frame.local=new java.util.ArrayList<>(frame.local);
                    // SRG contains unreachable throw-only blocks with no live method parameters.
                    if (frame.local.size()>=6) frame.local.add(6,origin);
                }
            }
            if (COLOR && op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/world/World") && is(n.name,"getBlockState","func_180495_p")
                        && n.desc.equals("(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;")) {
                    m.instructions.insertBefore(n,list(new InsnNode(DUP),ref(6),call(TERRAIN,"rayCell","("+OBJ+OBJ+")V")));
                    reads++;
                }
            }
            if (!COLOR && op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/world/World") && is(n.name,"getBlock","func_147439_a")
                        && n.desc.equals("(III)Lnet/minecraft/block/Block;")) {
                    m.instructions.insertBefore(n,ref(6));
                    m.instructions.set(n,call(TERRAIN,"rayCell","(Lnet/minecraft/world/World;III"+OBJ+")Lnet/minecraft/block/Block;"));
                    reads++;
                    continue;
                }
                if (!n.owner.equals("net/minecraft/block/Block") || !is(n.name,"collisionRayTrace","func_149731_a")
                        || !n.desc.equals("(Lnet/minecraft/world/World;IIILnet/minecraft/util/Vec3;Lnet/minecraft/util/Vec3;)L"+hit+";")) continue;
                m.instructions.insertBefore(n,list(ref(6),call(TERRAIN,"rayBlock","("+OBJ+CLASSIC_POS+OBJ+OBJ+OBJ+")"+OBJ)));
                m.instructions.set(n,new TypeInsnNode(CHECKCAST,hit));
                candidates++;
            }
            if (COLOR && op.getOpcode()==INVOKEINTERFACE) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (!n.owner.equals("net/minecraft/block/state/IBlockState") || !is(n.name,"collisionRayTrace","func_185910_a")
                        || !n.desc.equals("(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;"
                        +"Lnet/minecraft/util/math/Vec3d;Lnet/minecraft/util/math/Vec3d;)Lnet/minecraft/util/math/RayTraceResult;")) continue;
                m.instructions.insertBefore(n,list(ref(6),call(TERRAIN,"rayBlock","("+OBJ+OBJ+OBJ+OBJ+OBJ+OBJ+")"+OBJ)));
                m.instructions.set(n,new TypeInsnNode(CHECKCAST,"net/minecraft/util/math/RayTraceResult"));
                candidates++;
            }
            if (op.getOpcode()!=ARETURN) continue;
            m.instructions.insertBefore(op,list(ref(0),ref(6),ref(2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,5),
                call(TERRAIN,"worldRay","("+OBJ+OBJ+OBJ+OBJ+"ZZ)"+OBJ),
                new TypeInsnNode(CHECKCAST,hit)));
            returns++;
        }
        if (candidates!=2) throw new IllegalStateException("Unexpected native ray candidates: "+candidates);
        if (reads!=2) throw new IllegalStateException("Unexpected native ray state reads: "+reads);
        if (returns==0) throw new IllegalStateException("Missing native world ray return");
        if (m.localVariables!=null) for (Object value:m.localVariables) {
            LocalVariableNode var=(LocalVariableNode)value;
            if (var.index>=6) var.index++;
        }
        m.maxLocals++;
        m.instructions.insert(list(ref(0),ref(1),new VarInsnNode(ILOAD,4),call(TERRAIN,"rayOrigin","("+OBJ+OBJ+"Z)"+OBJ),
            new VarInsnNode(ASTORE,6),new LabelNode(),new FrameNode(F_APPEND,1,new Object[]{origin},0,null)));
    }

    // onResize installs new storage and repacks old entries through the protected
    // virtual setter. Bracket only the same-index copy, including subclass exits.
    @SuppressWarnings("unchecked")
    private static boolean paletteResize(MethodNode m) {
        String owner="net/minecraft/world/chunk/BlockStateContainer";
        Origins origins=new Origins(owner,m);
        MethodInsnNode copy=null;
        for (AbstractInsnNode op:m.instructions.toArray()) {
            if (op.getOpcode()!=INVOKEVIRTUAL) continue;
            MethodInsnNode setter=(MethodInsnNode)op;
            if (!setter.owner.equals(owner) || !is(setter.name,"set","func_186014_b")
                    || !setter.desc.equals("(ILnet/minecraft/block/state/IBlockState;)V")
                    || !origins.paletteCopy(setter)) continue;
            if (copy!=null) throw new IllegalStateException("Ambiguous native palette repack");
            copy=setter;
        }
        if (copy==null) throw new IllegalStateException("Missing native palette repack");
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        m.instructions.insertBefore(copy,list(new InsnNode(DUP2),ref(0),
            call(TERRAIN,"beginPaletteCopy","(I"+OBJ+OBJ+")V"),start));
        m.instructions.insert(copy,list(end,call(TERRAIN,"endPaletteCopy","()V")));
        m.instructions.add(list(handler,new FrameNode(F_FULL,0,new Object[0],1,new Object[]{"java/lang/Throwable"}),
            call(TERRAIN,"endPaletteCopy","()V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
        return true;
    }

    private static boolean terrainCalls(String owner, MethodNode m) {
        boolean changed = false;
        if (owner.equals("World") && is(m.name,"rayTraceBlocks","func_147447_a")
                && m.desc.equals(COLOR ? "(Lnet/minecraft/util/math/Vec3d;Lnet/minecraft/util/math/Vec3d;ZZZ)Lnet/minecraft/util/math/RayTraceResult;"
                        : "(Lnet/minecraft/util/Vec3;Lnet/minecraft/util/Vec3;ZZZ)Lnet/minecraft/util/MovingObjectPosition;")) {
            worldRay(m);
            return true;
        }
        if (owner.equals("World") && (COLOR
                ? is(m.name,"getCollisionBoxes","func_191504_a") && m.desc.endsWith("ZLjava/util/List;)Z")
                : is(m.name,"getCollidingBoundingBoxes","func_72945_a") && m.desc.endsWith(")Ljava/util/List;"))) {
            collisionScan(m);
            changed=true;
        }
        if (COLOR ? owner.equals("Entity") && is(m.name,"rayTrace","func_174822_a")
                : owner.equals("EntityLivingBase") && is(m.name,"rayTrace","func_70614_a")) {
            String hitType=COLOR ? "net/minecraft/util/math/RayTraceResult" : "net/minecraft/util/MovingObjectPosition";
            for (AbstractInsnNode op:m.instructions.toArray()) if (op instanceof MethodInsnNode) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/world/World") && is(n.name,"rayTraceBlocks","func_147447_a")
                        && n.desc.endsWith(";ZZZ)L"+hitType+";")) {
                    m.instructions.insertBefore(n,list(ref(0),call(TERRAIN,"clip","("+OBJ+OBJ+OBJ+"ZZZ"+OBJ+")"+OBJ)));
                    m.instructions.set(n,new TypeInsnNode(CHECKCAST,hitType));
                    return true;
                }
            }
            throw new IllegalStateException("Missing native entity ray");
        }
        if (Features.SPACE && owner.equals("Entity") && is(m.name,"getDistanceSq","getDistanceSqToCenter",
                "func_70092_e","func_174818_b","func_174831_c")) {
            boolean center=is(m.name,"getDistanceSqToCenter","func_174831_c");
            boolean matched=false;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==DRETURN) {
                if (m.desc.equals("(DDD)D")) {
                    m.instructions.insertBefore(op,list(ref(0),
                        new VarInsnNode(DLOAD,1),new VarInsnNode(DLOAD,3),new VarInsnNode(DLOAD,5),
                        call(TERRAIN,"distance","(D"+OBJ+"DDD)D")));
                    matched=true;
                } else if (COLOR && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;)D")) {
                    m.instructions.insertBefore(op,list(ref(0),ref(1),new InsnNode(center ? ICONST_1 : ICONST_0),
                        call(TERRAIN,"distanceAt","(D"+POS+"Z)D")));
                    matched=true;
                }
            }
            if (matched) return true;
        }
        if (Features.SPACE && owner.equals("Entity") && (COLOR
                ? is(m.name,"move","func_70091_d") && m.desc.equals("(Lnet/minecraft/entity/MoverType;DDD)V")
                : is(m.name,"moveEntity","func_70091_d") && m.desc.equals("(DDD)V"))) {
            movingSpace(m);
            changed=true;
        }
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (!(insn instanceof MethodInsnNode)) continue;
            MethodInsnNode n = (MethodInsnNode)insn;
            if (COLOR && owner.equals("Entity") && is(n.name,"updateFallState","func_184231_a")
                    && n.desc.equals("(DZLnet/minecraft/block/state/IBlockState;Lnet/minecraft/util/math/BlockPos;)V")) {
                AbstractInsnNode pos = previousCode(n), surface = previousCode(pos);
                if (pos==null || surface==null || pos.getOpcode()!=ALOAD || surface.getOpcode()!=ALOAD) throw new IllegalStateException("Missing landing state");
                m.instructions.insert(surface,list(ref(0),ref(((VarInsnNode)pos).var),call(TERRAIN,"ground","("+OBJ+OBJ+OBJ+")"+OBJ),
                    new TypeInsnNode(CHECKCAST,"net/minecraft/block/state/IBlockState"),new InsnNode(DUP),
                    new VarInsnNode(ASTORE,((VarInsnNode)surface).var)));
            } else if (owner.equals("Entity") && n.owner.equals("net/minecraft/block/Block")) {
                if (is(n.name,"onEntityWalking","onEntityWalk","func_149724_b","func_176199_a"))
                    m.instructions.set(n,call(TERRAIN,"walk","("+OBJ+POS+OBJ+")V"));
                else if (is(n.name,"onEntityCollidedWithBlock","onEntityCollision","func_149670_a","func_180634_a"))
                    m.instructions.set(n,call(TERRAIN,"contact","("+OBJ+POS+(COLOR ? OBJ : "")+OBJ+")V"));
                else continue;
            } else if (is(m.name,"updateEntityWithOptionalForce","func_72866_a") && n.owner.equals("net/minecraft/entity/Entity")
                    && n.desc.equals("()V") && is(n.name,"onUpdate","func_70071_h_","updateRidden","func_70098_U")) {
                boolean passenger=is(n.name,"updateRidden","func_70098_U");
                if (!passenger)
                    m.instructions.insert(n,list(ref(1),call(TERRAIN,"spaceSupport","("+OBJ+")V")));
                m.instructions.set(n,call(MOB,passenger ? "tickPassenger":"tickMob","("+OBJ+")V"));
            } else if (owner.equals("World") && (COLOR ? n.owner.equals("net/minecraft/block/state/IBlockState")
                    && is(n.name,"addCollisionBoxToList","func_185908_a") : n.owner.equals("net/minecraft/block/Block")
                    && is(n.name,"addCollisionBoxesToList","func_149743_a"))) {
                m.instructions.set(n,call(TERRAIN,"collide","("+OBJ+POS+OBJ+OBJ+OBJ+(COLOR ? "Z" : "")+")V"));
            } else continue;
            changed = true;
        }
        return changed;
    }

    private static void classicStorageRead(MethodNode m,boolean packet) {
        int calls=0;
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
            MethodInsnNode site=(MethodInsnNode)op;
            if (!is(site.owner,"net/minecraft/world/World","net/minecraft/world/chunk/Chunk")) continue;
            if (is(site.name,"getBlock","func_147439_a","func_150810_a") && site.desc.equals("(III)Lnet/minecraft/block/Block;")) {
                m.instructions.insertBefore(site,call(TERRAIN,packet ? "packetBlock" : "beforeBlock","("+CLASSIC_POS+")"+OBJ));
                m.instructions.set(site,new TypeInsnNode(CHECKCAST,"net/minecraft/block/Block"));
                calls|=1;
            } else if (is(site.name,"getBlockMetadata","func_72805_g","func_76628_c") && site.desc.equals("(III)I")) {
                m.instructions.set(site,call(TERRAIN,packet ? "packetMeta" : "beforeMeta","("+CLASSIC_POS+")I"));
                calls|=2;
            }
        }
        if (packet && calls!=3) throw new IllegalStateException("Missing classic packet block or metadata read in "+m.desc);
    }

    private static void storageRead(MethodNode m,boolean chunk,String hook) {
        String owner=chunk ? "net/minecraft/world/chunk/Chunk" : "net/minecraft/world/World";
        MethodInsnNode site=null;
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
            MethodInsnNode read=(MethodInsnNode)op;
            if (!read.owner.equals(owner) || !is(read.name,"getBlockState",chunk ? "func_177435_g" : "func_180495_p")
                    || !read.desc.equals("(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;")) continue;
            if (site!=null) throw new IllegalStateException("Ambiguous block storage read in "+m.name+m.desc);
            site=read;
        }
        if (site==null) throw new IllegalStateException("Missing block storage read in "+m.name+m.desc);
        m.instructions.insertBefore(site,call(TERRAIN,hook,"("+COLOR_POS+")"+OBJ));
        m.instructions.set(site,new TypeInsnNode(CHECKCAST,"net/minecraft/block/state/IBlockState"));
    }

    private static final String CHUNK = "Lnet/minecraft/world/chunk/Chunk;";
    private static final String GENERATOR = "net/minecraft/world/gen/IChunkGenerator";
    private static final String CHUNK_PROVIDER = "Lnet/minecraft/world/gen/ChunkProviderServer;";
    private static final String CHUNK_TAG = "Lnet/minecraft/nbt/NBTTagCompound;";

    private static MethodInsnNode carrierSite(MethodNode method,String owner,String descriptor,String... names) {
        MethodInsnNode site=null;
        for (AbstractInsnNode op:method.instructions.toArray()) {
            if (!(op instanceof MethodInsnNode)) continue;
            MethodInsnNode call=(MethodInsnNode)op;
            if (!call.owner.equals(owner) || !call.desc.equals(descriptor) || !is(call.name,names)) continue;
            if (site!=null) throw new IllegalStateException("Ambiguous Anvil carrier hook "+method.name+" "+names[0]);
            site=call;
        }
        if (site==null) throw new IllegalStateException("Missing Anvil carrier hook "+method.name+" "+names[0]);
        return site;
    }

    /** Only provideChunk's actual miss can generate. Both loading paths separately
     * restore structure indexes, including when Forge services a queued read. */
    private static boolean generationCall(MethodNode method, boolean generate) {
        String descriptor = generate ? "(II)" + CHUNK : "(" + CHUNK + "II)V";
        MethodInsnNode site = null;
        for (AbstractInsnNode op = method.instructions.getFirst(); op != null; op = op.getNext()) {
            if (op.getOpcode() != INVOKEINTERFACE) continue;
            MethodInsnNode invoke = (MethodInsnNode)op;
            if (!invoke.owner.equals(GENERATOR) || !invoke.desc.equals(descriptor)
                    || !(generate ? is(invoke.name,"generateChunk","func_185932_a")
                        : is(invoke.name,"recreateStructures","func_180514_a"))) continue;
            if (site != null) throw new IllegalStateException("Ambiguous 1.12 generation call in " + method.name);
            site = invoke;
        }
        if (site == null) throw new IllegalStateException("Missing 1.12 generation call in " + method.name);
        if (generate) method.instructions.insertBefore(site,ref(0));
        method.instructions.set(site,call(NATIVE,generate ? "generate" : "recreate",
            "(L" + GENERATOR + ";" + (generate ? "IILnet/minecraft/world/gen/ChunkProviderServer;)" + CHUNK : CHUNK + "II)V")));
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean population(MethodNode m) {
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==RETURN)
            m.instructions.insertBefore(op,list(ref(0),call(NATIVE,"endPopulation","("+CHUNK+")V")));
        m.instructions.insert(start);
        m.instructions.add(list(end,handler,new FrameNode(F_FULL,1,new Object[]{"net/minecraft/world/chunk/Chunk"},
            1,new Object[]{"java/lang/Throwable"}),ref(0),call(NATIVE,"endPopulation","("+CHUNK+")V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
        return guard(m,list(ref(0),call(NATIVE,"skipPopulation","(" + CHUNK + ")Z")),false);
    }

    private static final String CLASSIC_GENERATOR="net/minecraft/world/chunk/IChunkProvider";
    private static final String ANVIL="net/minecraft/world/chunk/storage/AnvilChunkLoader";
    private static final String PAIR="Lnet/minecraft/world/ChunkCoordIntPair;";

    private static boolean classicGeneration(String owner,MethodNode m) {
        if (owner.equals("ChunkProviderServer")) {
            if (m.name.equals("originalLoadChunk") && m.desc.equals("(II)"+CHUNK)) {
                MethodInsnNode fetch=carrierSite(m,"net/minecraftforge/common/ForgeChunkManager",
                    "(JLnet/minecraft/world/World;)"+CHUNK,"fetchDormantChunk");
                m.instructions.set(fetch,call(NATIVE,"dormantCarrier",fetch.desc));
                MethodInsnNode site=carrierSite(m,CLASSIC_GENERATOR,"(II)"+CHUNK,"provideChunk","func_73154_d");
                m.instructions.insertBefore(site,ref(0));
                m.instructions.set(site,call(NATIVE,"generate","(L"+CLASSIC_GENERATOR+";II"+CHUNK_PROVIDER+")"+CHUNK));
                return true;
            }
            if (m.name.equals("loadChunk") && m.desc.equals("(IILjava/lang/Runnable;)"+CHUNK)) {
                MethodInsnNode sync=carrierSite(m,"net/minecraftforge/common/chunkio/ChunkIOExecutor",
                    "(Lnet/minecraft/world/World;L"+ANVIL+";"+CHUNK_PROVIDER+"II)"+CHUNK,"syncChunkLoad");
                m.instructions.insert(sync,list(ref(0),call(NATIVE,"syncCarrier","("+CHUNK+CHUNK_PROVIDER+")"+CHUNK)));
                return true;
            }
            if (is(m.name,"safeLoadChunk","func_73239_e") && m.desc.equals("(II)"+CHUNK))
                return classicRecreate(m,3);
            if (is(m.name,"unloadQueuedChunks","func_73156_b") && m.desc.equals("()Z")) {
                MethodInsnNode remove=carrierSite(m,"net/minecraft/util/LongHashMap","(J)"+OBJ,"remove","func_76159_d");
                m.instructions.insert(remove,list(new InsnNode(DUP),call(NATIVE,"removeCarrier","("+OBJ+")V")));
                return true;
            }
            if (is(m.name,"populate","func_73153_a") && m.desc.equals("(L"+CLASSIC_GENERATOR+";II)V"))
                return classicPopulation(m);
        }
        if (owner.equals("ChunkIOProvider") && m.name.equals("callStage2")
                && m.desc.equals("(Lnet/minecraftforge/common/chunkio/QueuedChunk;"+CHUNK+")V")) {
            String queued="net/minecraftforge/common/chunkio/QueuedChunk";
            m.instructions.insert(list(ref(1),new FieldInsnNode(GETFIELD,queued,"provider",CHUNK_PROVIDER),
                ref(2),ref(1),new FieldInsnNode(GETFIELD,queued,"compound",CHUNK_TAG),
                call(NATIVE,"loadCarrier","("+CHUNK_PROVIDER+CHUNK+CHUNK_TAG+")"+CHUNK),new VarInsnNode(ASTORE,2)));
            return classicRecreate(m,2);
        }
        if (!owner.equals("AnvilChunkLoader")) return false;
        if (is(m.name,"addChunkToPending","func_75824_a") && m.desc.equals("("+PAIR+CHUNK_TAG+")V")) {
            m.instructions.insert(list(ref(0),ref(1),call(NATIVE,"terrainQueued","(L"+ANVIL+";"+PAIR+")V")));
            return true;
        }
        if (is(m.name,"saveChunk","func_75816_a") && m.desc.equals("(Lnet/minecraft/world/World;"+CHUNK+")V")) {
            MethodInsnNode serialize=carrierSite(m,ANVIL,"("+CHUNK+"Lnet/minecraft/world/World;"+CHUNK_TAG+")V",
                "writeChunkToNBT","func_75820_a");
            m.instructions.insert(serialize,list(ref(2),ref(4),call(NATIVE,"beforeCarrierSave","("+CHUNK+CHUNK_TAG+")V")));
            MethodInsnNode enqueue=carrierSite(m,ANVIL,"("+PAIR+CHUNK_TAG+")V","addChunkToPending","func_75824_a");
            m.instructions.insertBefore(enqueue,list(new InsnNode(DUP),ref(2),call(NATIVE,"saveCarrier","("+CHUNK_TAG+CHUNK+")V")));
            return true;
        }
        if (is(m.name,"writeNextIO","func_75814_c") && m.desc.equals("()Z")) {
            MethodInsnNode remove=carrierSite(m,"java/util/Set","("+OBJ+")Z","remove");
            String pending=ANVIL+"$PendingChunk";
            MethodInsnNode store=carrierSite(m,ANVIL,"(L"+pending+";)V","writeChunkNBTTags","func_75821_a");
            FieldInsnNode coord=(FieldInsnNode)remove.getPrevious();
            if (!coord.owner.equals(pending) || !coord.desc.equals(PAIR)) throw new IllegalStateException("Missing pending coordinate");
            m.instructions.insertBefore(remove,list(new InsnNode(DUP),ref(0),call(NATIVE,"startAnvilWrite","("+PAIR+"L"+ANVIL+";)V")));
            m.instructions.insert(store,list(ref(1),new FieldInsnNode(GETFIELD,pending,coord.name,PAIR),ref(0),
                call(NATIVE,"endAnvilWrite","("+PAIR+"L"+ANVIL+";)V")));
            return true;
        }
        return false;
    }

    private static boolean classicRecreate(MethodNode m,int slot) {
        MethodInsnNode site=carrierSite(m,CLASSIC_GENERATOR,"(II)V","recreateStructures","func_82695_e");
        m.instructions.insertBefore(site,ref(slot));
        m.instructions.set(site,call(NATIVE,"recreate","(L"+CLASSIC_GENERATOR+";II"+CHUNK+")V"));
        return true;
    }

    // Scope both the native provider and Forge's GameRegistry call for this exact
    // column, leaving the caller's independent neighbour scan intact.
    @SuppressWarnings("unchecked")
    private static boolean classicPopulation(MethodNode m) {
        MethodInsnNode provide=carrierSite(m,"net/minecraft/world/gen/ChunkProviderServer","(II)"+CHUNK,"provideChunk","func_73154_d");
        AbstractInsnNode store=provide.getNext();
        if (store.getOpcode()!=ASTORE || ((VarInsnNode)store).var!=4) throw new IllegalStateException("Missing population chunk");
        Object[] locals={"net/minecraft/world/gen/ChunkProviderServer",CLASSIC_GENERATOR,INTEGER,INTEGER,"net/minecraft/world/chunk/Chunk"};
        LabelNode start=new LabelNode(),end=new LabelNode(),handler=new LabelNode();
        for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==RETURN)
            m.instructions.insertBefore(op,list(ref(4),call(NATIVE,"endPopulation","("+CHUNK+")V")));
        m.instructions.insert(store,list(ref(4),call(NATIVE,"skipPopulation","("+CHUNK+")Z"),new JumpInsnNode(IFEQ,start),
            new InsnNode(RETURN),start,new FrameNode(F_FULL,5,locals,0,null)));
        m.instructions.add(list(end,handler,new FrameNode(F_FULL,5,locals,1,new Object[]{"java/lang/Throwable"}),
            ref(4),call(NATIVE,"endPopulation","("+CHUNK+")V"),new InsnNode(ATHROW)));
        m.tryCatchBlocks.add(new TryCatchBlockNode(start,end,handler,null));
        return true;
    }

    private static boolean regionStorage(ClassNode node,MethodNode m) {
        boolean stream=is(m.name,"getChunkDataOutputStream","func_76710_b")
            && m.desc.equals("(II)Ljava/io/DataOutputStream;");
        if (!stream && !(is(m.name,"write","func_76706_a") && m.desc.equals("(II[BI)V"))) return false;
        for (Object item:node.fields) {
            FieldNode field=(FieldNode)item;
            if (!field.desc.equals("Ljava/io/File;") || !is(field.name,"fileName","field_76718_b")) continue;
            m.instructions.insert(list(ref(0),new FieldInsnNode(GETFIELD,node.name,field.name,field.desc),
                new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),
                call(NATIVE,stream ? "regionOutput" : "regionWrite","(Ljava/io/File;II)V")));
            return true;
        }
        return false;
    }

    private static boolean server(String owner, MethodNode m) {
        if (!COLOR && owner.equals("PlayerManager$PlayerInstance") && is(m.name,"removePlayer","func_73252_b")
                && m.desc.equals("(Lnet/minecraft/entity/player/EntityPlayerMP;)V")) {
            // UnWatch carries no level in Forge 1614. Use the chunk from the
            // originating manager even if the player has already changed worlds.
            int chunk=-1;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op instanceof MethodInsnNode) {
                MethodInsnNode site=(MethodInsnNode)op;
                if (site.owner.equals("net/minecraft/world/WorldServer") && site.desc.equals("(II)"+CHUNK)
                        && nextCode(op).getOpcode()==ASTORE) chunk=((VarInsnNode)nextCode(op)).var;
                if (chunk>=0 && site.owner.equals("net/minecraftforge/event/world/ChunkWatchEvent$UnWatch")
                        && site.name.equals("<init>")) {
                    m.instructions.insert(site,list(ref(chunk),ref(1),call(NATIVE,"unwatch","("+OBJ+OBJ+")V")));
                    return true;
                }
            }
            System.err.println("[Epoch Nexus] [Error] Missing native chunk unwatch dispatch in "+owner);
            return false;
        }
        if (!COLOR && owner.equals("WorldManager") && is(m.name,"markBlockForUpdate","func_147586_a")
                && m.desc.equals("(III)V")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==GETFIELD
                    && ((FieldInsnNode)op).desc.equals("Lnet/minecraft/world/WorldServer;")) {
                m.instructions.insert(op,list(new InsnNode(DUP),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),
                    new VarInsnNode(ILOAD,3),call(NATIVE,"spaceUpdated","("+CLASSIC_POS+")V")));
                return true;
            }
        }
        if (!COLOR && owner.equals("WorldServer") && m.name.equals("func_147487_a")
                && m.desc.equals("(Ljava/lang/String;DDDIDDDD)V")) {
            // Track the actual packet and player's integer eye via their native stores.
            int packet=-1,eye=-1;
            for (AbstractInsnNode op:m.instructions.toArray()) {
                if (op instanceof MethodInsnNode && nextCode(op)!=null && nextCode(op).getOpcode()==ASTORE) {
                    MethodInsnNode site=(MethodInsnNode)op;
                    if (site.owner.equals("net/minecraft/network/play/server/S2APacketParticles") && site.name.equals("<init>"))
                        packet=((VarInsnNode)nextCode(op)).var;
                    if (site.desc.equals("()Lnet/minecraft/util/ChunkCoordinates;")) eye=((VarInsnNode)nextCode(op)).var;
                }
                if (packet>=0 && eye>=0 && op.getOpcode()==DADD && nextCode(op).getOpcode()==DSTORE) {
                    m.instructions.insert(op,list(ref(eye),new VarInsnNode(DLOAD,2),new VarInsnNode(DLOAD,4),
                        new VarInsnNode(DLOAD,6),ref(0),ref(packet),call(NATIVE,"spacePacketDistance","(D"+OBJ+"DDD"+OBJ+OBJ+")D")));
                    return true;
                }
            }
        }
        if (COLOR && owner.equals("WorldServer") && is(m.name,"sendPacketWithinDistance","func_184159_a")
                && m.desc.equals("(Lnet/minecraft/entity/player/EntityPlayerMP;ZDDDLnet/minecraft/network/Packet;)V")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode site=(MethodInsnNode)op;
                if (site.owner.equals("net/minecraft/util/math/BlockPos") && is(site.name,"distanceSq","func_177954_c")
                        && site.desc.equals("(DDD)D")) {
                    m.instructions.insertBefore(site,list(ref(0),ref(1),ref(9)));
                    m.instructions.set(site,call(NATIVE,"spacePacketDistance","("+OBJ+"DDD"+OBJ+OBJ+OBJ+")D"));
                    return true;
                }
            }
        }
        if (COLOR && owner.equals("ServerWorldEventHandler") && is(m.name,"notifyBlockUpdate","func_184376_a")
                && m.desc.startsWith("(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;")) {
            m.instructions.insert(list(ref(1),ref(2),call(NATIVE,"spaceUpdated","("+OBJ+OBJ+")V")));
            return true;
        }
        if (!COLOR && classicGeneration(owner,m)) return true;
        if (owner.equals("WorldServer") && is(m.name,"createChunkProvider","func_72970_h")
                && m.desc.equals("()Lnet/minecraft/world/chunk/IChunkProvider;")) {
            String loader="Lnet/minecraft/world/chunk/storage/IChunkLoader;";
            for (AbstractInsnNode op:m.instructions.toArray()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode site=(MethodInsnNode)op;
                if (site.owner.equals("net/minecraft/world/storage/ISaveHandler")
                        && is(site.name,"getChunkLoader","func_75763_a")
                        && site.desc.equals("(Lnet/minecraft/world/WorldProvider;)"+loader)) {
                    m.instructions.insert(site,list(new InsnNode(DUP),ref(0),
                        call(NATIVE,"terrainStorage","("+loader+"Lnet/minecraft/world/WorldServer;)V")));
                    return true;
                }
            }
            return false;
        }
        if (owner.equals("AnvilChunkLoader") && m.name.equals("<init>")
                && m.desc.equals(COLOR ? "(Ljava/io/File;Lnet/minecraft/util/datafix/DataFixer;)V" : "(Ljava/io/File;)V")) {
            m.instructions.insert(list(ref(1),call(NATIVE,"terrainDirectory","(Ljava/io/File;)V")));
            return true;
        }
        if (COLOR && owner.equals("AnvilChunkLoader") && is(m.name,"addChunkToPending","func_75824_a")
                && m.desc.equals("(Lnet/minecraft/util/math/ChunkPos;"+CHUNK_TAG+")V")) {
            m.instructions.insert(list(ref(0),ref(1),call(NATIVE,"terrainQueued",
                "(Lnet/minecraft/world/chunk/storage/AnvilChunkLoader;Lnet/minecraft/util/math/ChunkPos;)V")));
            return true;
        }
        if (owner.equals("SaveHandler") && is(m.name,"loadWorldInfo","func_75757_d")
                && m.desc.equals("()Lnet/minecraft/world/storage/WorldInfo;")) {
            int returns = 0;
            for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode() == ARETURN) {
                m.instructions.insertBefore(op,list(new InsnNode(DUP),ref(0),call(NATIVE,"settings",
                    "(Lnet/minecraft/world/storage/WorldInfo;Lnet/minecraft/world/storage/SaveHandler;)V")));
                returns++;
            }
            if (returns == 0) throw new IllegalStateException("Missing world metadata return");
            return true;
        }
        if (COLOR && owner.equals("ChunkProviderServer") && m.desc.equals("(II)" + CHUNK)) {
            if (is(m.name,"provideChunk","func_186025_d")) return generationCall(m,true);
            if (is(m.name,"loadChunkFromFile","func_73239_e")) return generationCall(m,false);
        }
        if (COLOR && owner.equals("ChunkIOProvider") && m.name.equals("syncCallback") && m.desc.equals("()V")) {
            String io="net/minecraftforge/common/chunkio/ChunkIOProvider";
            m.instructions.insert(list(ref(0),ref(0),new FieldInsnNode(GETFIELD,io,"provider",CHUNK_PROVIDER),
                ref(0),new FieldInsnNode(GETFIELD,io,"chunk",CHUNK),ref(0),new FieldInsnNode(GETFIELD,io,"nbt",CHUNK_TAG),
                call(NATIVE,"loadCarrier","("+CHUNK_PROVIDER+CHUNK+CHUNK_TAG+")"+CHUNK),
                new FieldInsnNode(PUTFIELD,io,"chunk",CHUNK)));
            return generationCall(m,false);
        }
        if (COLOR && owner.equals("ChunkProviderServer") && m.name.equals("loadChunk")
                && m.desc.equals("(IILjava/lang/Runnable;)"+CHUNK)) {
            MethodInsnNode fetch=carrierSite(m,"net/minecraftforge/common/ForgeChunkManager",
                "(JLnet/minecraft/world/World;)"+CHUNK,"fetchDormantChunk");
            m.instructions.set(fetch,call(NATIVE,"dormantCarrier",fetch.desc));
            return true;
        }
        if (COLOR && owner.equals("ChunkProviderServer") && is(m.name,"tick","func_73156_b") && m.desc.equals("()Z")) {
            MethodInsnNode remove=carrierSite(m,"it/unimi/dsi/fastutil/longs/Long2ObjectMap","("+OBJ+")"+OBJ,"remove");
            m.instructions.insert(remove,list(new InsnNode(DUP),call(NATIVE,"removeCarrier","("+OBJ+")V")));
            return true;
        }
        if (COLOR && owner.equals("AnvilChunkLoader") && is(m.name,"saveChunk","func_75816_a")
                && m.desc.equals("(Lnet/minecraft/world/World;"+CHUNK+")V")) {
            MethodInsnNode store=carrierSite(m,"net/minecraftforge/common/ForgeChunkManager",
                "("+CHUNK+CHUNK_TAG+")V","storeChunkNBT");
            MethodInsnNode enqueue=carrierSite(m,"net/minecraft/world/chunk/storage/AnvilChunkLoader",
                "(Lnet/minecraft/util/math/ChunkPos;"+CHUNK_TAG+")V","addChunkToPending","func_75824_a");
            m.instructions.insertBefore(store,list(new InsnNode(DUP2),call(NATIVE,"beforeCarrierSave","("+CHUNK+CHUNK_TAG+")V")));
            // Observe the final root only after Forge has delivered every ChunkDataEvent.Save listener.
            m.instructions.insertBefore(enqueue,list(new InsnNode(DUP),ref(2),call(NATIVE,"saveCarrier","("+CHUNK_TAG+CHUNK+")V")));
            return true;
        }
        if (owner.equals("Chunk") && (COLOR ? is(m.name,"getBiome","func_177411_a")
                && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/world/biome/BiomeProvider;)Lnet/minecraft/world/biome/Biome;") : is(m.name,"getBiomeGenForWorldCoords","func_76591_a") && m.desc.startsWith("(IILnet/minecraft/world/biome/WorldChunkManager;"))) {
            // A native cache fill writes [array,slot,id] only on an actual biome miss.
            AbstractInsnNode store=null;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==BASTORE) {
                if (store!=null) throw new IllegalStateException("Ambiguous Anvil biome cache write");
                store=op;
            }
            if (store==null) throw new IllegalStateException("Missing Anvil biome cache write");
            m.instructions.insertBefore(store,list(new InsnNode(DUP2),ref(0),call(NATIVE,"cacheBiome","(II"+CHUNK+")V")));
            return true;
        }
        // Keep the two-argument neighbour scan: each eligible neighbour checks its own ownership.
        if (COLOR && owner.equals("Chunk") && is(m.name,"populate","func_186034_a")
                && m.desc.equals("(L" + GENERATOR + ";)V"))
            return population(m);
        if (COLOR && Features.BLOCK_USE && owner.equals("NetworkManager") && is(m.name,"dispatchPacket","func_150732_b")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op instanceof MethodInsnNode) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("io/netty/channel/EventLoop") && n.name.equals("execute") && n.desc.equals("(Ljava/lang/Runnable;)V")) {
                    m.instructions.insertBefore(op,list(ref(0),call(NATIVE,"useSend","(Ljava/lang/Runnable;"+OBJ+")Ljava/lang/Runnable;")));
                    return true;
                }
            }
            throw new IllegalStateException("Missing native local packet submission");
        }
        if (COLOR && Features.BLOCK_USE && owner.equals("MinecraftServer") && is(m.name,"callFromMainThread","func_175586_a")) {
            int sites=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op instanceof MethodInsnNode) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("java/util/Queue") && n.name.equals("add") && n.desc.equals("("+OBJ+")Z")) {
                    m.instructions.insertBefore(op,ref(0));
                    m.instructions.set(op,call(NATIVE,"queueUse","(Ljava/util/Queue;"+OBJ+OBJ+")Z"));
                    sites++;
                } else if (n.owner.equals("java/util/concurrent/Callable") && n.name.equals("call") && n.desc.equals("()"+OBJ)) {
                    m.instructions.insertBefore(op,ref(0));
                    m.instructions.set(op,call(NATIVE,"inlineUse","(Ljava/util/concurrent/Callable;"+OBJ+")"+OBJ));
                    sites++;
                }
            }
            if (sites!=2) throw new IllegalStateException("Missing native server task submission");
            return true;
        }
        if (owner.equals("ForgeHooks") && m.name.equals("onPickBlock")
                && m.desc.equals("(L"+(COLOR ? "net/minecraft/util/math/RayTraceResult" : "net/minecraft/util/MovingObjectPosition")
                    +";Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/world/World;)Z")) {
            m.instructions.insert(list(ref(0),ref(2),call(TERRAIN,"pickTarget","("+OBJ+OBJ+")"+OBJ),
                new TypeInsnNode(CHECKCAST,Type.getArgumentTypes(m.desc)[0].getInternalName()),new VarInsnNode(ASTORE,0)));
            return true;
        }
        if (!COLOR && owner.equals("Block") && m.name.equals("getPickBlock")) {
            String head="(Lnet/minecraft/util/MovingObjectPosition;Lnet/minecraft/world/World;III";
            String result=")Lnet/minecraft/item/ItemStack;";
            boolean detailed=m.desc.equals(head+"Lnet/minecraft/entity/player/EntityPlayer;"+result);
            if (!detailed && !m.desc.equals(head+result)) return false;
            // Null is a native empty result in 1.7, so test routing separately.
            LabelNode resume=new LabelNode();
            InsnList route=list(ref(0),ref(1),ref(2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4),
                new VarInsnNode(ILOAD,5),call(TERRAIN,"forwardingPick","("+OBJ+OBJ+CLASSIC_POS+")Z"),
                new JumpInsnNode(IFEQ,resume),ref(1),ref(2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4),
                new VarInsnNode(ILOAD,5),detailed ? ref(6) : new InsnNode(ACONST_NULL),new InsnNode(detailed ? ICONST_1 : ICONST_0),
                call(TERRAIN,"pickItem","("+OBJ+CLASSIC_POS+OBJ+"Z)"+OBJ),
                new TypeInsnNode(CHECKCAST,"net/minecraft/item/ItemStack"),new InsnNode(ARETURN),resume);
            if (!hasLeadingFrame(m)) route.add(new FrameNode(F_SAME,0,null,0,null));
            m.instructions.insert(route);
            return true;
        }
        if (COLOR && owner.equals("Block") && m.name.equals("getPickBlock")
                && m.desc.equals("(Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/util/math/RayTraceResult;"
                    +"Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/entity/player/EntityPlayer;)Lnet/minecraft/item/ItemStack;"))
            return query(m,list(ref(0),ref(1),ref(2),ref(3),ref(4),ref(5)),"pickItem",OBJ+OBJ+OBJ+OBJ+OBJ+OBJ,false);
        if (!COLOR && m.name.equals("<init>") && (owner.equals("S23PacketBlockChange")
                && m.desc.equals("(IIILnet/minecraft/world/World;)V")
                || owner.equals("S22PacketMultiBlockChange") && m.desc.equals("(I[SLnet/minecraft/world/chunk/Chunk;)V"))) {
            classicStorageRead(m,true);
            return true;
        }
        if (COLOR && m.name.equals("<init>") && (owner.equals("SPacketBlockChange")
                && m.desc.equals("(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;)V")
                || owner.equals("SPacketMultiBlockChange$BlockUpdateData")
                && m.desc.equals("(Lnet/minecraft/network/play/server/SPacketMultiBlockChange;SLnet/minecraft/world/chunk/Chunk;)V"))) {
            storageRead(m,!owner.equals("SPacketBlockChange"),"packetBlock");
            return true;
        }
        if (COLOR && owner.equals("BlockStateContainer$StateImplementation")) {
            if (is(m.name,"getLightValue") && m.desc.equals(LIGHTMAP_DESC))
                return query(m,list(ref(1),ref(2)),"opticStateLightQuery",POS,true);
            if (is(m.name,"getLightOpacity") && m.desc.equals(LIGHTMAP_DESC))
                return query(m,list(ref(1),ref(2)),"opticStateOpacityQuery",POS,true);
            if (is(m.name,"getComparatorInputOverride","func_185888_a"))
                return query(m,list(ref(1),ref(2)),"analog",POS,true);
            if (is(m.name,"getBlockHardness","func_185887_b")) {
                // Negative hardness is valid. Compare the raw result only to the missing sentinel.
                LabelNode resume=new LabelNode();
                int slot=m.maxLocals++;
                InsnList check = list(ref(1),ref(2),call(TERRAIN,"hardness","("+POS+")I"),
                    new VarInsnNode(ISTORE,slot),new VarInsnNode(ILOAD,slot),new InsnNode(ICONST_M1),
                    new JumpInsnNode(IF_ICMPEQ,resume),new VarInsnNode(ILOAD,slot),
                    call("java/lang/Float","intBitsToFloat","(I)F"),new InsnNode(FRETURN),resume);
                if (!hasLeadingFrame(m)) check.add(new FrameNode(F_SAME,0,null,0,null));
                m.instructions.insert(check);
                return true;
            }
        }
        if (!COLOR && owner.equals("Block")) {
            if (is(m.name,"getComparatorInputOverride","func_149736_g") && m.desc.equals("(Lnet/minecraft/world/World;IIII)I"))
                return query(m,list(ref(1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4)),"analog",CLASSIC_POS,true);
            if (is(m.name,"getBlockHardness","func_149712_f") && m.desc.equals("(Lnet/minecraft/world/World;III)F")) {
                LabelNode resume=new LabelNode();
                int slot=m.maxLocals++;
                m.instructions.insert(list(ref(1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4),
                    call(TERRAIN,"hardness","("+CLASSIC_POS+")I"),
                    new VarInsnNode(ISTORE,slot),new VarInsnNode(ILOAD,slot),new InsnNode(ICONST_M1),
                    new JumpInsnNode(IF_ICMPEQ,resume),new VarInsnNode(ILOAD,slot),
                    call("java/lang/Float","intBitsToFloat","(I)F"),new InsnNode(FRETURN),resume,
                    new FrameNode(F_SAME,0,null,0,null)));
                return true;
            }
        }
        if (!COLOR && owner.equals("ItemInWorldManager") && is(m.name,"activateBlockOrUseItem","func_73078_a")) {
            int count=0;
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                MethodInsnNode use=(MethodInsnNode)op;
                if (!use.owner.equals("net/minecraft/item/ItemStack") || !is(use.name,"tryPlaceItemIntoWorld","func_77943_a")) continue;
                m.instructions.insertBefore(op,list(ref(1),ref(3),call(NATIVE,"beforeItem","("+OBJ+OBJ+")V")));
                count++;
            }
            if (count<1) throw new IllegalStateException("Missing native item-use dispatch");
            m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
            return true;
        }
        if (Features.BLOCK_USE && COLOR && owner.equals("PlayerInteractionManager") && is(m.name,"processRightClickBlock","func_187251_a")) {
            int count=0;
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                MethodInsnNode use=(MethodInsnNode)op;
                if (!use.owner.equals("net/minecraft/item/ItemStack") || !is(use.name,"onItemUse","func_179546_a")) continue;
                m.instructions.insertBefore(op,list(ref(1),ref(3),ref(4),ref(5),call(BASE+"ZoneItemUse","beforeItem","("+OBJ+OBJ+OBJ+OBJ+")V")));
                count++;
            }
            if (count!=2) throw new IllegalStateException("Missing native item-use dispatch");
            m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
            return true;
        }
        if ((m.access & ACC_STATIC) != 0) return false;
        if (is(owner,"MinecraftServer","WorldServer")) {
            for (AbstractInsnNode op:m.instructions.toArray()) if (op instanceof MethodInsnNode) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (COLOR && n.owner.equals("net/minecraft/util/Util") && is(n.name,"runTask","func_181617_a")) {
                    m.instructions.set(n,call(NATIVE,"runTask",n.desc));
                    return true;
                }
                if (COLOR && n.owner.equals("net/minecraft/block/state/IBlockState")
                        && is(n.name,"onBlockEventReceived","func_189547_a")) {
                    m.instructions.set(n,call(NATIVE,"blockEvent","("+OBJ+POS+"II)Z"));
                    return true;
                }
                if (!COLOR && n.owner.equals("net/minecraft/block/Block")
                        && is(n.name,"onBlockEventReceived","func_149696_a")
                        && n.desc.equals("(Lnet/minecraft/world/World;IIIII)Z")) {
                    m.instructions.set(n,call(NATIVE,"blockEvent","("+OBJ+CLASSIC_POS+"II)Z"));
                    return true;
                }
            }
        }
        if (owner.equals("MinecraftServer") && m.name.equals("run") && m.desc.equals("()V")) {
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (op.getOpcode()!=INVOKESTATIC || !(op instanceof MethodInsnNode)) continue;
                MethodInsnNode sleep = (MethodInsnNode) op;
                if (sleep.owner.equals("java/lang/Thread") && sleep.name.equals("sleep") && sleep.desc.equals("(J)V")) {
                    m.instructions.set(op,call(HOOK,"waitBetweenTicks","(J)V"));
                    return true;
                }
            }
        }
        if (is(owner,"ExtendedBlockStorage","BlockStateContainer")) {
            boolean palette = owner.equals("BlockStateContainer");
            if (!palette && is(m.name,"isEmpty","func_76663_a") && m.desc.equals("()Z"))
                return query(m,list(ref(0)),"sectionEmpty",OBJ,true);
            if (palette && is(m.name,"onResize","func_186008_a")
                    && m.desc.equals("(ILnet/minecraft/block/state/IBlockState;)I")) return paletteResize(m);
            // Only the public coordinate method may initiate a remote write.
            if (palette && is(m.name,"set","func_186014_b") && m.desc.startsWith("(IL"))
                return guard(m,list(ref(0),new VarInsnNode(ILOAD,1),ref(2),
                    call(TERRAIN,"paletteWritable","("+OBJ+"I"+OBJ+")Z")),true);
            if (palette && is(m.name,"set","func_186013_a") && m.desc.startsWith("(IIIL"))
                return guard(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),
                    ref(4),call(TERRAIN,"paletteWritable","("+CLASSIC_POS+OBJ+")Z")),true);
            if (!m.desc.startsWith("(III")) return false;
            InsnList coords = list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3));
            if (is(m.name,"getBlockByExtId","func_150819_a","get","func_177485_a","func_186016_a"))
                return query(m,coords,"sectionBlock",CLASSIC_POS,false);
            if (!COLOR && is(m.name,"getExtBlockMetadata","func_76665_b"))
                return query(m,coords,"sectionMeta",CLASSIC_POS,true);
            if (!palette && is(m.name,"func_150818_a","set","func_177484_a")) {
                coords.add(ref(4));
                coords.add(call(TERRAIN,"sectionWritable","("+CLASSIC_POS+OBJ+")Z"));
                return guard(m,coords,true);
            }
            if (!COLOR && !palette && is(m.name,"setExtBlockMetadata","func_76654_b")) {
                coords.add(new VarInsnNode(ILOAD,4));
                coords.add(call(TERRAIN,"sectionMetaWritable","("+CLASSIC_POS+"I)Z"));
                return guard(m,coords,true);
            }
        }
        if (owner.equals("World") && actorLists(m)) return true;
        if (is(owner,"World","Chunk","ChunkCache") && reads(owner,m)) return true;
        if (owner.equals("Entity")) return terrainCalls(owner,m);
        if (Features.ENTITY_QUERY && owner.equals("EntityLivingBase")) {
            if (!COLOR && is(m.name,"attackEntityFrom","func_70097_a")
                    && m.desc.equals("(Lnet/minecraft/util/DamageSource;F)Z")) {
                int accepted=0;
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==IRETURN
                        && previousCode(op).getOpcode()==ICONST_1) {
                    m.instructions.insertBefore(op,list(ref(0),ref(1),new VarInsnNode(FLOAD,2),
                        call(TERRAIN,"afterEffectHurt","("+OBJ+OBJ+"F)V")));
                    accepted++;
                }
                if (accepted!=1) throw new IllegalStateException("Missing or ambiguous 1.7 living damage acceptance");
                return true;
            }
            if (COLOR && is(m.name,"attackEntityFrom","func_70097_a")
                    && m.desc.equals("(Lnet/minecraft/util/DamageSource;F)Z")) {
                // The accepted-hit branch commits the source and stamp before the advancement checks.
                // Slot 2 is the current native amount, not the initial value saved in slot 3.
                FieldInsnNode stamp=null;
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==PUTFIELD) {
                    FieldInsnNode field=(FieldInsnNode)op;
                    if (!field.owner.equals("net/minecraft/entity/EntityLivingBase") || !field.desc.equals("J")
                            || !is(field.name,"lastDamageStamp","field_189751_bG")) continue;
                    if (stamp!=null) throw new IllegalStateException("Ambiguous 1.12 living damage stamp");
                    stamp=field;
                }
                if (stamp==null) throw new IllegalStateException("Missing 1.12 living damage stamp");
                m.instructions.insert(stamp,list(ref(0),ref(1),new VarInsnNode(FLOAD,2),
                    call(TERRAIN,"afterEffectHurt","("+OBJ+OBJ+"F)V")));
                return true;
            }
            if (is(m.name,"updatePotionEffects","func_70679_bo") && m.desc.equals("()V")) {
                for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode()==RETURN)
                    m.instructions.insertBefore(op,list(ref(0),call(MOB,"afterTickEffects","("+OBJ+")V")));
                return true;
            }
            if (is(m.name,"clearActivePotions","func_70674_bp") && m.desc.equals("()V")) {
                for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode()==RETURN)
                    m.instructions.insertBefore(op,list(ref(0),call(MOB,"afterClearEffects","("+OBJ+")V")));
                return true;
            }
            if (m.name.equals("curePotionEffects") && m.desc.equals("(Lnet/minecraft/item/ItemStack;)V")) {
                for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode()==RETURN)
                    m.instructions.insertBefore(op,list(ref(0),ref(1),call(TERRAIN,"afterCureItem","("+OBJ+OBJ+")V")));
                return true;
            }
        }
        if (!COLOR && owner.equals("EntityLivingBase")) return terrainCalls(owner,m);
        if (owner.equals("World") || owner.equals("WorldServer")) {
            boolean terrain = terrainCalls(owner,m);
            if (COLOR && is(m.name,"neighborChanged","func_190524_a","observedNeighborChanged","func_190529_b")
                    && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/Block;Lnet/minecraft/util/math/BlockPos;)V")) {
                boolean observer=is(m.name,"observedNeighborChanged","func_190529_b");
                return guard(m,list(ref(0),ref(1),ref(2),ref(3),new InsnNode(observer ? ICONST_1 : ICONST_0),
                    call(TERRAIN,"neighborChanged","("+OBJ+OBJ+OBJ+OBJ+"Z)Z")),true);
            }
            if (COLOR && is(m.name,"updateComparatorOutputLevel","func_175666_e")) {
                for (AbstractInsnNode op:m.instructions.toArray()) {
                    if (op.getOpcode()!=INVOKEVIRTUAL) continue;
                    MethodInsnNode site=(MethodInsnNode)op;
                    if (site.owner.equals("net/minecraft/block/Block") && site.name.equals("onNeighborChange")
                            && site.desc.equals("(Lnet/minecraft/world/IBlockAccess;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/math/BlockPos;)V")) {
                        m.instructions.set(site,call(TERRAIN,"neighborOutput","("+OBJ+OBJ+OBJ+OBJ+")V"));
                        terrain=true;
                    }
                }
            }
            if (!COLOR && is(m.name,"func_147446_b") && m.desc.equals("(IIILnet/minecraft/block/Block;II)V")) {
                InsnList check=position();
                check.add(call(NATIVE,"queueTick","("+CLASSIC_POS+")Z"));
                return guard(m,check,true);
            }
            if (is(m.name,"updateEntityWithOptionalForce","func_72866_a","spawnEntity","spawnEntityInWorld","func_72838_d"))
                return guard(m,list(ref(0),ref(1),call(HOOK,"entity","("+OBJ+OBJ+")Z")),true);
            if (is(m.name,"setBlockState","func_180501_a","func_175656_a","setBlock","func_147465_d","func_147449_b",
                    "setBlockMetadataWithNotify","func_72921_c","setTileEntity","func_147455_a","func_175690_a",
                    "removeTileEntity","func_147475_p","func_175713_t","scheduleBlockUpdate","func_180497_b","func_147464_a",
                    "scheduleBlockUpdateWithPriority","func_147454_a","updateBlockTick","func_175654_a")
                    && m.desc.startsWith(COLOR ? "(Lnet/minecraft/util/math/BlockPos;" : "(III")) {
                InsnList check = position();
                boolean block = is(m.name,"setBlockState","func_180501_a","func_175656_a","setBlock","func_147465_d","func_147449_b");
                if (COLOR && block) {
                    // The two-argument overload delegates to the flagged world method.
                    if (!m.desc.endsWith(";I)Z")) return terrain;
                    if (owner.equals("World")) storageRead(m,false,"beforeWrite");
                    for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKESTATIC) {
                        MethodInsnNode snapshot=(MethodInsnNode)op;
                        if (snapshot.owner.equals("net/minecraftforge/common/util/BlockSnapshot")
                                && snapshot.name.equals("getBlockSnapshot") && snapshot.desc.contains("BlockPos;I)")) {
                            m.instructions.insertBefore(op,call(TERRAIN,"snapshot","("+POS+"I)"+OBJ));
                            m.instructions.set(op,new TypeInsnNode(CHECKCAST,snapshot.owner));
                        }
                    }
                    return query(m,list(ref(0),ref(1),ref(2),new VarInsnNode(ILOAD,3)),"placeBlock",POS+OBJ+"I",true);
                }
                if (!COLOR && block) {
                    if (!m.desc.endsWith(";II)Z")) return terrain;
                    if (owner.equals("World")) classicStorageRead(m,false);
                    for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKESTATIC) {
                        MethodInsnNode snapshot=(MethodInsnNode)op;
                        if (snapshot.owner.equals("net/minecraftforge/common/util/BlockSnapshot")
                                && snapshot.name.equals("getBlockSnapshot") && snapshot.desc.contains("World;IIII)")) {
                            m.instructions.insertBefore(op,call(TERRAIN,"snapshot","("+CLASSIC_POS+"I)"+OBJ));
                            m.instructions.set(op,new TypeInsnNode(CHECKCAST,snapshot.owner));
                        }
                    }
                    return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),
                        ref(4),new VarInsnNode(ILOAD,5),new VarInsnNode(ILOAD,6)),"placeBlock",CLASSIC_POS+OBJ+"II",true);
                }
                if (!COLOR && is(m.name,"setBlockMetadataWithNotify","func_72921_c")) {
                    return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),
                        new VarInsnNode(ILOAD,4),new VarInsnNode(ILOAD,5)),"placeMeta",CLASSIC_POS+"II",true);
                }
                boolean queue=COLOR && is(m.name,"scheduleBlockUpdate","func_180497_b");
                check.add(call(COLOR ? NATIVE : HOOK,block ? "placeBlock" : queue ? "queueTick" : COLOR ? "write" : "mayWrite","("+POS+")Z"));
                guard(m,check,true);
                if (!COLOR) ticks(m);
                return true;
            }
            return !COLOR && ticks(m) || terrain;
        }
        if (owner.equals("Chunk") && (COLOR ? is(m.name,"setBlockState","func_177436_a")
                : is(m.name,"func_150807_a","setBlockMetadata","func_76589_b"))) {
            if (COLOR) {
                storageRead(m,true,"beforeWrite");
                int placements=0;
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                    MethodInsnNode site=(MethodInsnNode)op;
                    if (site.owner.equals("net/minecraft/block/Block") && is(site.name,"onBlockAdded","func_176213_c")
                            && site.desc.equals("(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/state/IBlockState;)V")) {
                        m.instructions.set(site,call(TERRAIN,"onBlockAdded","("+OBJ+OBJ+OBJ+OBJ+")V"));
                        placements++;
                    }
                }
                if (placements!=1) throw new IllegalStateException("Missing or ambiguous native chunk placement dispatch");
            } else {
                classicStorageRead(m,false);
                if (m.name.equals("func_150807_a")) {
                    int placements=0;
                    for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                        MethodInsnNode site=(MethodInsnNode)op;
                        if (site.owner.equals("net/minecraft/block/Block") && is(site.name,"onBlockAdded","func_149726_b")
                                && site.desc.equals("(Lnet/minecraft/world/World;III)V")) {
                            m.instructions.set(site,call(TERRAIN,"onBlockAdded","("+OBJ+CLASSIC_POS+")V"));
                            placements++;
                        }
                    }
                    if (placements!=1) throw new IllegalStateException("Missing or ambiguous classic chunk placement dispatch");
                }
            }
            for (AbstractInsnNode p : m.instructions.toArray()) if (p.getOpcode()==(COLOR ? ARETURN : IRETURN)) {
                InsnList result = list(new InsnNode(DUP));
                result.add(position());
                result.add(call(NATIVE,"changed","("+(COLOR ? OBJ : "Z")+POS+")V"));
                m.instructions.insertBefore(p,result);
            }
            if (COLOR) return query(m,list(ref(0),ref(1),ref(2)),"chunk",POS+OBJ,false);
            if (is(m.name,"func_150807_a"))
                return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),
                    ref(4),new VarInsnNode(ILOAD,5)),"chunk",CLASSIC_POS+OBJ+"I",true);
            return query(m,list(ref(0),new VarInsnNode(ILOAD,1),new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),
                new VarInsnNode(ILOAD,4)),"chunkMeta",CLASSIC_POS+"I",true);
        }
        if ((Features.FEEDBACK_SOUND || Features.FEEDBACK_EVENT) && is(owner,"PlayerList","ServerConfigurationManager") && is(m.name,"sendToAllNearExcept","func_148543_a")
                && m.desc.equals("(Lnet/minecraft/entity/player/EntityPlayer;DDDDILnet/minecraft/network/Packet;)V")) {
            m.instructions.insert(list(ref(1),ref(11),call(NATIVE,"feedbackExclusion","("+OBJ+OBJ+")"+OBJ),
                new TypeInsnNode(CHECKCAST,"net/minecraft/entity/player/EntityPlayer"),new VarInsnNode(ASTORE,1)));
            return true;
        }
        if (COLOR ? owner.equals("ServerWorldEventHandler") && is(m.name,"sendBlockBreakProgress","func_180441_b")
                && m.desc.equals("(ILnet/minecraft/util/math/BlockPos;I)V")
            : owner.equals("WorldManager") && is(m.name,"destroyBlockPartially","func_147587_b") && m.desc.equals("(IIIII)V"))
            return Features.FEEDBACK_CRACK && cracks(m);
        if (owner.equals("EntityPlayerMP")) {
            if (is(m.name,"onUpdateEntity","func_71127_g","attackEntityFrom","func_70097_a","onDeath","func_70645_a")) {
                guard(m,list(ref(0),call(HOOK,"playerActive","("+OBJ+")Z")),true);
                if (Features.ENTITY_DAMAGE && is(m.name,"attackEntityFrom","func_70097_a"))
                    query(m,list(ref(0),ref(1),new VarInsnNode(FLOAD,2)),"companionHurt",OBJ+OBJ+"F",true);
                return true;
            }
        }
        if (!COLOR && owner.equals("NetHandlerPlayServer") && is(m.name,"onNetworkTick","func_147233_a")
                && m.desc.equals("()V")) {
            m.instructions.insert(list(ref(0),call(NATIVE,"afterNetworkTick","("+OBJ+")V")));
            return true;
        }
        if (COLOR && owner.equals("NetHandlerPlayServer") && is(m.name,"update","func_73660_a") && m.desc.equals("()V")) {
            int count=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/entity/player/EntityPlayerMP")
                        && is(n.name,"onUpdateEntity","func_71127_g") && n.desc.equals("()V")) {
                    m.instructions.set(op,call(MOB,"tickPlayer","("+OBJ+")V"));
                    count++;
                }
            }
            if (count!=1) throw new IllegalStateException("Missing native player update dispatch");
            return true;
        }
        if (owner.equals("NetHandlerPlayServer") && is(m.name,"processPlayerDigging","func_147345_a")) {
            // dX*dX + dY*dY + dZ*dZ is the squared distance immediately before
            // Forge reads REACH_DISTANCE. Leave its threshold and comparison intact.
            int found=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==DSTORE) {
                AbstractInsnNode end=previousCode(op), mul=previousCode(end);
                if (end!=null && end.getOpcode()==DADD && mul!=null && mul.getOpcode()==DMUL) {
                    m.instructions.insertBefore(op,list(ref(0),ref(1),call(TERRAIN,"diggingDistance","(D"+OBJ+OBJ+")D")));
                    found++;
                }
            }
            if (found!=1) throw new IllegalStateException("Missing native digging distance");
        }
        if (owner.equals("NetHandlerPlayServer") && is(m.name,"processPlayer","func_147347_a")) {
            if (COLOR) {
                int moved=0;
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                    MethodInsnNode n=(MethodInsnNode)op;
                    if (n.owner.equals("net/minecraft/entity/player/EntityPlayerMP")
                            && is(n.name,"move","func_70091_d") && n.desc.equals("(Lnet/minecraft/entity/MoverType;DDD)V")) {
                        m.instructions.set(op,call(TERRAIN,"movePlayer","("+OBJ+OBJ+"DDD)V"));
                        moved++;
                    }
                }
                if (moved!=1) throw new IllegalStateException("Missing native player move dispatch");
            } else {
                int moved=0, ticks=0;
                for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                    MethodInsnNode n=(MethodInsnNode)op;
                    if (!n.owner.equals("net/minecraft/entity/player/EntityPlayerMP")) continue;
                    if (is(n.name,"moveEntity","func_70091_d") && n.desc.equals("(DDD)V")) {
                        m.instructions.set(op,call(TERRAIN,"movePlayer","("+OBJ+"DDD)V"));
                        moved++;
                    } else if (is(n.name,"onUpdateEntity","func_71127_g") && n.desc.equals("()V")) {
                        m.instructions.set(op,call(MOB,"tickPlayer","("+OBJ+")V"));
                        ticks++;
                    }
                }
                if (moved!=1 || ticks==0) throw new IllegalStateException("Missing native classic player movement or tick");
            }
            InsnList movement = list(ref(0),call(HOOK,"movementPacket","("+OBJ+")Z"));
            return COLOR ? guard(m,movement,true) : afterTeleportAck(m,movement);
        }
        if (owner.equals("NetHandlerPlayServer") && is(m.name,"processPlayerAbilities","func_147348_a"))
            return guard(m,list(ref(0),call(HOOK,"movementPacket","("+OBJ+")Z")),true);
        if (owner.equals("NetHandlerPlayServer") && is(m.name,"processEntityAction","func_147357_a"))
            return guard(m,list(ref(0),ref(1),call(HOOK,"playerCommand","("+OBJ+OBJ+")Z")),true);
        if (Features.BLOCK_USE && COLOR && owner.equals("NetHandlerPlayServer") && is(m.name,"processTryUseItem","func_147346_a")) {
            int count=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (!n.owner.equals("net/minecraft/server/management/PlayerInteractionManager")
                        || !is(n.name,"processRightClick","func_187250_a")) continue;
                m.instructions.insertBefore(op,call(NATIVE,"useAir","("+OBJ+OBJ+OBJ+OBJ+OBJ+")"+OBJ));
                m.instructions.set(op,new TypeInsnNode(CHECKCAST,"net/minecraft/util/EnumActionResult"));
                count++;
            }
            if (count!=1) throw new IllegalStateException("Missing native air use listener");
        }
        if (Features.BLOCK_USE && COLOR && owner.equals("NetHandlerPlayServer") && is(m.name,"processTryUseItemOnBlock","func_184337_a")) {
            int count=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (!n.owner.equals("net/minecraft/server/management/PlayerInteractionManager")
                        || !is(n.name,"processRightClickBlock","func_187251_a")) continue;
                m.instructions.insertBefore(op,call(NATIVE,"useOn","("+OBJ+OBJ+OBJ+OBJ+OBJ+OBJ+OBJ+"FFF)"+OBJ));
                m.instructions.set(op,new TypeInsnNode(CHECKCAST,"net/minecraft/util/EnumActionResult"));
                count++;
            }
            if (count!=1) throw new IllegalStateException("Missing native server use listener");
            m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
        }
        if (!COLOR && owner.equals("NetHandlerPlayServer") && is(m.name,"processPlayerBlockPlacement","func_147346_a")) {
            int count=0;
            for (AbstractInsnNode op:m.instructions.toArray()) if (op.getOpcode()==INVOKEVIRTUAL) {
                MethodInsnNode n=(MethodInsnNode)op;
                if (!n.owner.equals("net/minecraft/server/management/ItemInWorldManager")) continue;
                if (is(n.name,"activateBlockOrUseItem","func_73078_a")) {
                    m.instructions.set(op,call(NATIVE,"useOn","("+OBJ+OBJ+OBJ+OBJ+"IIIIFFF)Z"));
                    count|=1;
                } else if (is(n.name,"tryUseItem","func_73085_a")) {
                    m.instructions.set(op,call(NATIVE,"useAir","("+OBJ+OBJ+OBJ+OBJ+")Z"));
                    count|=2;
                }
            }
            if (count!=3) throw new IllegalStateException("Missing native server use listener");
            m.visitAnnotation("L"+BASE+"ZoneItemUse$Bound;",true).visitEnd();
        }
        if (owner.equals("NetHandlerPlayServer") && (MENU.contains(m.name)
                || is(m.name,"processCustomPayload","processVanilla250Packet","func_147349_a",
                    "processTryUseItemOnBlock","func_184337_a",
                    "processTryUseItem","processPlayerBlockPlacement","func_147346_a",
                    "processPlayerDigging","func_147345_a",
                    "processHeldItemChange","func_147355_a")))
            return guard(m,list(ref(0),ref(1),call(NATIVE,"packet","("+OBJ+OBJ+")Z")),true);
        if (owner.equals("NetHandlerPlayServer") && (PLAY.contains(m.name) || MENU.contains(m.name)))
            return guard(m,list(ref(0),new InsnNode(MENU.contains(m.name) ? ICONST_1 : ICONST_0),call(HOOK,"packet","("+OBJ+"Z)Z")),true);
        if (owner.equals("IntegratedServer") && is(m.name,"tick","func_71217_p") && m.desc.equals("()V")) {
            if (COLOR && Features.BLOCK_USE) for (AbstractInsnNode op:m.instructions.toArray()) {
                if (!(op instanceof MethodInsnNode)) continue;
                MethodInsnNode n=(MethodInsnNode)op;
                if (n.owner.equals("net/minecraft/util/Util") && is(n.name,"runTask","func_181617_a"))
                    m.instructions.set(op,call(NATIVE,"pausedTask",n.desc));
            }
            // Unlike Minecraft.runGameLoop, this writes the pause decision on every server tick.
            for (AbstractInsnNode op : m.instructions.toArray()) {
                if (op.getOpcode() == PUTFIELD && is(((FieldInsnNode)op).name,"isGamePaused","field_71348_o")) {
                    m.instructions.insertBefore(op,call(HOOK,"paused","(Z)Z"));
                    return true;
                }
            }
            throw new IllegalStateException("Missing integrated server pause decision");
        }
        if (owner.equals("IntegratedServer") && is(m.name,"startServer","init","func_71197_b") && m.desc.equals("()Z")) {
            String startup = BASE+"LegacyStartup";
            int returns = 0;
            for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode()==IRETURN) {
                m.instructions.insertBefore(op,list(ref(0),call(startup,"finish","(Z"+OBJ+")Z")));
                returns++;
            }
            if (returns==0) throw new IllegalStateException("Missing integrated server startup result");
            m.instructions.insert(list(ref(0),call(startup,"begin","("+OBJ+")V")));
            return true;
        }
        if (owner.equals("IntegratedServer") && is(m.name,"shareToLAN","func_71206_a"))
            return guard(m,list(call(HOOK,"allowLan","()Z")),true);
        if (owner.equals(COLOR ? "PlayerList" : "ServerConfigurationManager") && is(m.name,"readPlayerDataFromFile","func_72380_a")
                && m.desc.equals("(Lnet/minecraft/entity/player/EntityPlayerMP;)Lnet/minecraft/nbt/NBTTagCompound;")) {
            int returns=0;
            for (AbstractInsnNode op : m.instructions.toArray()) if (op.getOpcode()==ARETURN) {
                m.instructions.insertBefore(op,list(ref(1),call(HOOK,"loginData","("+OBJ+OBJ+")"+OBJ),
                    new TypeInsnNode(CHECKCAST,Type.getReturnType(m.desc).getInternalName())));
                returns++;
            }
            if (returns==0) throw new IllegalStateException("Missing native player load result");
            return true;
        }
        if (is(m.name,"writePlayerData","func_72391_b","func_75753_a"))
            return guard(m,list(ref(1),call(HOOK,"playerActive","("+OBJ+")Z")),true);
        return false;
    }

    // In 1.7 a coremod can leave onUpdate as a dispatcher and rename the entire native body.
    // Locate the native delivery loop even if the original tick has been wrapped.
    private static void keepObserverDelivery(ClassNode player) {
        MethodNode body = null;
        LabelNode delivery = null;
        for (Object entry : player.methods) {
            MethodNode method = (MethodNode)entry;
            if ((method.access & ACC_STATIC)!=0 || !method.desc.equals("()V") || method.name.equals("<init>")) continue;
            LabelNode header = deliveryLoop(player.name,method);
            if (header == null) continue;
            if (body != null) throw new IllegalStateException("Ambiguous native observer delivery in "+body.name+" and "+method.name);
            body = method;
            delivery = header;
        }
        if (body == null) throw new IllegalStateException("Missing native observer delivery loop in "+player.name);
        if (COLOR) {
            // 1.12 resumes player simulation immediately after the removal queue.
            // Keep vanilla's batching and cancellation, then stop before camera and advancement updates.
            AbstractInsnNode empty=nextCode(nextCode(nextCode(delivery)));
            AbstractInsnNode branch=nextCode(empty);
            if (!(empty instanceof MethodInsnNode) || !"isEmpty".equals(((MethodInsnNode)empty).name)
                    || !(branch instanceof JumpInsnNode) || branch.getOpcode()!=IFNE)
                throw new IllegalStateException("Missing native entity removal loop exit in "+body.name);
            LabelNode exit=((JumpInsnNode)branch).label;
            AbstractInsnNode back=previousCode(exit), send=previousCode(back);
            if (!(back instanceof JumpInsnNode) || back.getOpcode()!=GOTO || ((JumpInsnNode)back).label!=delivery
                    || !(send instanceof MethodInsnNode) || !is(((MethodInsnNode)send).name,"sendPacket","func_147359_a"))
                throw new IllegalStateException("Missing native removal batch send in "+body.name);
            body.instructions.insert(send,list(ref(0),call(HOOK,"sentRemovals","("+OBJ+")V")));
            LabelNode resume=new LabelNode();
            body.instructions.insertBefore(nextCode(exit),list(ref(0),call(HOOK,"playerActive","("+OBJ+")Z"),
                new JumpInsnNode(IFNE,resume),new InsnNode(RETURN),resume,new FrameNode(F_SAME,0,null,0,null)));
        }
        // Reuse the loop header and its stack map. Normal ticks fall through unchanged.
        body.instructions.insert(list(ref(0),call(HOOK,"playerTick","("+OBJ+")Z"),new JumpInsnNode(IFEQ,delivery)));
    }

    private static LabelNode deliveryLoop(String owner, MethodNode method) {
        LabelNode removals = null;
        for (AbstractInsnNode op=method.instructions.getFirst(); op!=null; op=op.getNext()) {
            if (removals != null && op.getOpcode()==GETFIELD) {
                FieldInsnNode field = (FieldInsnNode)op;
                if (field.owner.equals(owner) && is(field.name,"loadedChunks","field_71129_f")) return removals;
            }
            if (op.getOpcode()!=GOTO) continue;
            LabelNode header = ((JumpInsnNode)op).label;
            if (method.instructions.indexOf(header) >= method.instructions.indexOf(op)) continue;
            AbstractInsnNode self = nextCode(header);
            AbstractInsnNode nextField = nextCode(self);
            if (!(self instanceof VarInsnNode) || self.getOpcode()!=ALOAD || ((VarInsnNode)self).var!=0
                    || !(nextField instanceof FieldInsnNode)) continue;
            FieldInsnNode field = (FieldInsnNode)nextField;
            if (field.getOpcode()==GETFIELD && field.owner.equals(owner)
                    && is(field.name,COLOR ? "entityRemoveQueue" : "destroyedItemsNetCache","field_71130_g")
                    && field.desc.equals("Ljava/util/List;")) {
                if (COLOR) return header;
                removals = header;
            }
        }
        return null;
    }

    // 1.7 acknowledges S08 inside processPlayer. Let vanilla match the exact landing first,
    // then fence both movement and the periodic teleport retry while the resident is frozen.
    private static boolean afterTeleportAck(MethodNode method, InsnList movement) {
        boolean acknowledged = false;
        for (AbstractInsnNode op : method.instructions.toArray()) {
            if (!(op instanceof FieldInsnNode)) continue;
            FieldInsnNode field = (FieldInsnNode)op;
            if (!is(field.name,"hasMoved","field_147380_r") || !field.desc.equals("Z")) continue;
            AbstractInsnNode prev = previousCode(op);
            if (op.getOpcode() == PUTFIELD) acknowledged = true;
            else if (acknowledged && op.getOpcode() == GETFIELD && prev != null && prev.getOpcode() == ALOAD
                    && ((VarInsnNode)prev).var == 0) {
                LabelNode run = new LabelNode();
                movement.add(new JumpInsnNode(IFNE,run));
                movement.add(new InsnNode(RETURN));
                movement.add(run);
                movement.add(new FrameNode(F_SAME,0,null,0,null));
                method.instructions.insertBefore(prev,movement);
                return true;
            }
        }
        throw new IllegalStateException("Missing native position acknowledgement in " + method.name);
    }

    private static boolean cracks(MethodNode m) {
        JumpInsnNode found = null;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n.getOpcode() != IF_ICMPEQ && n.getOpcode() != IF_ICMPNE) continue;
            AbstractInsnNode prev = previousCode(n);
            if (!(prev instanceof VarInsnNode)) continue;
            VarInsnNode actor = (VarInsnNode)prev;
            AbstractInsnNode prevGetter = previousCode(actor);
            if (actor.getOpcode() != ILOAD || actor.var != 1 || !(prevGetter instanceof MethodInsnNode)) continue;
            MethodInsnNode getter = (MethodInsnNode)prevGetter;
            if (!is(getter.name,"getEntityId","func_145782_y") || !getter.desc.equals("()I")) continue;
            if (found != null) throw new IllegalStateException("Ambiguous legacy crack recipient check");
            found = (JumpInsnNode)n;
        }
        if (found == null) throw new IllegalStateException("Missing legacy crack recipient check");
        InsnList filter = COLOR
            ? list(ref(2),call(NATIVE,"excludesCrackRecipient","(II"+OBJ+")Z"))
            : list(new VarInsnNode(ILOAD,2),new VarInsnNode(ILOAD,3),new VarInsnNode(ILOAD,4),
                call(HOOK,"excludesCrackRecipient","(IIIII)Z"));
        m.instructions.insertBefore(found,filter);
        m.instructions.set(found,new JumpInsnNode(found.getOpcode() == IF_ICMPEQ ? IFNE : IFEQ,found.label));
        return true;
    }

    // SourceInterpreter follows the operands of a call without resolving Minecraft classes.
    // Inspect the original method once, before changing any of its instructions.
    private static final class Origins {
        private final InsnList code;
        private final Frame<SourceValue>[] frames;

        Origins(String owner,MethodNode method) {
            code=method.instructions;
            try {
                frames=new Analyzer<>(new SourceInterpreter()).analyze(owner,method);
            } catch (AnalyzerException error) {
                throw new IllegalStateException("Cannot trace native operands in "+owner+"."+method.name,error);
            }
        }

        private Frame<SourceValue> at(AbstractInsnNode op) { return frames[code.indexOf(op)]; }

        private static AbstractInsnNode unique(SourceValue value) {
            return value.insns.size()==1 ? value.insns.iterator().next() : null;
        }

        AbstractInsnNode input(AbstractInsnNode use,int depth) {
            Frame<SourceValue> frame=at(use);
            if (frame==null || frame.getStackSize()<=depth) return null;
            return unique(frame.getStack(frame.getStackSize()-1-depth));
        }

        boolean paletteCopy(MethodInsnNode setter) {
            AbstractInsnNode receiver=input(setter,2), index=input(setter,1), state=input(setter,0);
            if (receiver==null || receiver.getOpcode()!=ALOAD || ((VarInsnNode)receiver).var!=0
                    || index==null || index.getOpcode()!=ILOAD || state==null || state.getOpcode()!=ALOAD) return false;
            AbstractInsnNode store=unique(at(state).getLocal(((VarInsnNode)state).var));
            if (store==null || store.getOpcode()!=ASTORE) return false;
            AbstractInsnNode decoded=input(store,0);
            if (!(decoded instanceof MethodInsnNode)
                    || !((MethodInsnNode)decoded).owner.equals("net/minecraft/world/chunk/IBlockStatePalette")
                    || !is(((MethodInsnNode)decoded).name,"getBlockState","func_186039_a")) return false;
            AbstractInsnNode bits=input(decoded,0);
            if (!(bits instanceof MethodInsnNode) || !((MethodInsnNode)bits).owner.equals("net/minecraft/util/BitArray")
                    || !is(((MethodInsnNode)bits).name,"getAt","func_188142_a")) return false;
            AbstractInsnNode source=input(bits,0);
            int slot=((VarInsnNode)index).var;
            return source!=null && source.getOpcode()==ILOAD && ((VarInsnNode)source).var==slot
                && at(source).getLocal(slot).equals(at(index).getLocal(slot));
        }

        boolean rightClickGate(AbstractInsnNode jump) {
            if (jump.getOpcode()!=IFNE) return false;
            AbstractInsnNode source=input(jump,0);
            // A transformer may store the native boolean before branching on it.
            if (source!=null && source.getOpcode()==ILOAD) {
                AbstractInsnNode store=unique(at(source).getLocal(((VarInsnNode)source).var));
                if (store==null || store.getOpcode()!=ISTORE) return false;
                source=input(store,0);
            }
            if (source==null || source.getOpcode()!=INVOKEVIRTUAL) return false;
            MethodInsnNode call=(MethodInsnNode)source;
            return call.owner.equals("net/minecraft/client/entity/EntityPlayerSP") && call.desc.equals("()Z")
                && is(call.name,"isRowingBoat","func_184838_M");
        }

        int tickEntry(MethodInsnNode dispatch) {
            // Only reinsert into this world's own indices for Block.updateTick(this, entry.position, state, random).
            AbstractInsnNode world=input(dispatch,3);
            if (world==null || world.getOpcode()!=ALOAD || ((VarInsnNode)world).var!=0) return -1;
            AbstractInsnNode position=input(dispatch,2);
            if (position==null || position.getOpcode()!=GETFIELD) return -1;
            FieldInsnNode field=(FieldInsnNode)position;
            if (!field.owner.equals("net/minecraft/world/NextTickListEntry")
                    || !field.desc.equals("Lnet/minecraft/util/math/BlockPos;")
                    || !is(field.name,"position","field_180282_a")) return -1;
            AbstractInsnNode entry=input(field,0);
            if (entry==null || entry.getOpcode()!=ALOAD) return -1;
            int slot=((VarInsnNode)entry).var;
            return at(entry).getLocal(slot).equals(at(dispatch).getLocal(slot)) ? slot : -1;
        }
    }

    /** The native queue has already removed a due entry before invoking updateTick.
     * Retain that exact object in both native indices if the handoff is still pending.
     * Match only the dispatch loop, never random or immediate updates. */
    private static boolean queuedTick(MethodNode m,MethodInsnNode dispatch,InsnList check) {
        if (!m.desc.equals("(Z)Z") || !is(m.name,"tickUpdates","func_72955_a")) return true;
        FieldInsnNode sorted = null, indexed = null;
        int entry = COLOR ? new Origins("net/minecraft/world/WorldServer",m).tickEntry(dispatch) : -1;
        for (AbstractInsnNode i = m.instructions.getFirst(); i != dispatch; i = i.getNext()) {
            if (i instanceof FieldInsnNode && i.getOpcode() == GETFIELD) {
                FieldInsnNode field = (FieldInsnNode)i;
                if (!field.owner.equals("net/minecraft/world/WorldServer")) continue;
                if (field.desc.equals("Ljava/util/TreeSet;")
                        && (!COLOR || is(field.name,"pendingTickListEntriesTreeSet","field_73065_O"))) sorted = field;
                else if (field.desc.equals("Ljava/util/Set;")
                        && (!COLOR || is(field.name,"pendingTickListEntriesHashSet","field_73064_N"))) indexed = field;
            }
            if (!COLOR && i.getOpcode() == CHECKCAST && ((TypeInsnNode)i).desc.equals("net/minecraft/world/NextTickListEntry")) {
                AbstractInsnNode next = i.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                if (next != null && next.getOpcode() == ASTORE) entry = ((VarInsnNode)next).var;
            }
        }
        if (entry == -1 || indexed == null || sorted == null) {
            if (!COLOR) throw new IllegalStateException("Missing native pending tick indices");
            System.err.println("[Epoch Nexus] [Error] Cannot verify native scheduled tick entry or pending indices in "+m.name);
            return false;
        }
        InsnList retain=list(ref(0),ref(entry),ref(0),
            new FieldInsnNode(GETFIELD,indexed.owner,indexed.name,indexed.desc),ref(0),
            new FieldInsnNode(GETFIELD,sorted.owner,sorted.name,sorted.desc),
            call(NATIVE,"keepScheduled","("+OBJ+OBJ+OBJ+OBJ+")"+(COLOR ? "Z" : "V")));
        if (COLOR) check.add(retain);
        else m.instructions.insertBefore(dispatch,retain);
        return true;
    }

    private static String tickKind(AbstractInsnNode op) {
        if (!(op instanceof MethodInsnNode)) return null;
        MethodInsnNode n=(MethodInsnNode)op;
        if (n.getOpcode()==INVOKEINTERFACE && n.owner.equals("net/minecraft/util/ITickable")
                && is(n.name,"update","func_73660_a") && n.desc.equals("()V")) return "tile";
        if (n.getOpcode()!=INVOKEVIRTUAL || !n.owner.equals("net/minecraft/block/Block")
                || !n.desc.equals("(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;"
                    +"Lnet/minecraft/block/state/IBlockState;Ljava/util/Random;)V")) return null;
        if (is(n.name,"randomTick","func_180645_a")) return "random";
        return is(n.name,"updateTick","func_180650_b") ? "scheduled" : null;
    }

    private static String tickPath(MethodNode m) {
        if (is(m.name,"updateEntities","func_72939_s") && m.desc.equals("()V")) return "updateEntities";
        if (is(m.name,"updateBlocks","func_147456_g") && m.desc.equals("()V")) return "updateBlocks";
        if (is(m.name,"tickUpdates","func_72955_a") && m.desc.equals("(Z)Z")) return "tickUpdates";
        if (is(m.name,"immediateBlockTick","func_189507_a")
                && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/state/IBlockState;Ljava/util/Random;)V"))
            return "immediateBlockTick";
        if (is(m.name,"updateBlockTick","func_175654_a")
                && m.desc.equals("(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/Block;II)V")) return "updateBlockTick";
        return null;
    }

    // Compute only the locals at the native call. COMPUTE_FRAMES would load
    // Minecraft classes recursively while LaunchWrapper is still defining World.
    private static boolean nativeTicks(String owner,MethodNode m) {
        String path=tickPath(m);
        if (path==null || (m.access & ACC_STATIC)!=0) return false;
        String kind=path.equals("updateEntities") ? "tile" : path.equals("updateBlocks") ? "random" : "scheduled";
        MethodInsnNode site=null;
        for (AbstractInsnNode op=m.instructions.getFirst();op!=null;op=op.getNext()) {
            if (!kind.equals(tickKind(op))) continue;
            if (site!=null) {
                System.err.println("[Epoch Nexus] [Error] Ambiguous native tick calls in "+owner+"."+path);
                return false;
            }
            site=(MethodInsnNode)op;
        }
        if (site==null) return false;
        AnalyzerAdapter frame=new AnalyzerAdapter(owner,m.access,m.name,m.desc,null);
        for (AbstractInsnNode op=m.instructions.getFirst();op!=site;op=op.getNext()) op.accept(frame);
        if (frame.stack==null || frame.stack.size()!=(kind.equals("tile")?1:5)) {
            System.err.println("[Epoch Nexus] [Error] Unexpected native tick operands in "+owner+"."+path);
            return false;
        }
        InsnList queued=new InsnList();
        if (path.equals("tickUpdates") && !queuedTick(m,site,queued)) return false;
        protectTick(m,site,kind,frame,m.maxLocals,queued);
        org.objectweb.asm.AnnotationVisitor marker=m.visitAnnotation("L"+BASE+"hooks/LegacyTransformer$NativeTickPath;",true);
        marker.visit("value",path);
        marker.visitEnd();
        return true;
    }

    private static boolean followingFrame(AbstractInsnNode site) {
        for (AbstractInsnNode op=site.getNext();op!=null && op.getOpcode()<0;op=op.getNext())
            if (op instanceof FrameNode) return true;
        return false;
    }

    private static ArrayList<Object> frameLocals(AnalyzerAdapter frame) {
        return frameTypes(frame.locals);
    }

    private static ArrayList<Object> frameTypes(java.util.List<?> slots) {
        // AnalyzerAdapter represents long/double as two slots, StackMapTable as one.
        ArrayList<Object> locals=new ArrayList<>();
        for (int i=0;i<slots.size();i++) {
            Object type=slots.get(i);
            locals.add(type);
            if (type==LONG || type==DOUBLE) i++;
        }
        return locals;
    }

    private static void protectTick(MethodNode m,MethodInsnNode site,String kind,AnalyzerAdapter frame,int scope,InsnList queued) {
        boolean tile=kind.equals("tile");
        String finish=kind.equals("random") ? "endRandom" : "endMachine";
        LabelNode start=new LabelNode(), end=new LabelNode(), failed=new LabelNode(), denied=new LabelNode(), done=new LabelNode();
        InsnList before=new InsnList();
        if (tile) {
            before.add(new InsnNode(DUP));
            before.add(ref(0));
        } else {
            // Keep block, world and position live. Do not re-evaluate the
            // BlockState, Random or the position of a random tick.
            before.add(new VarInsnNode(ASTORE,scope+2));
            before.add(new VarInsnNode(ASTORE,scope+1));
            if (queued.size()!=0) {
                before.add(queued);
                before.add(new JumpInsnNode(IFNE,denied));
            }
            before.add(new InsnNode(DUP2));
        }
        before.add(call(NATIVE,kind,"("+OBJ+OBJ+")"+OBJ));
        before.add(new VarInsnNode(ASTORE,scope));
        before.add(ref(scope));
        before.add(new JumpInsnNode(IFNULL,denied));
        if (!tile) before.add(list(ref(scope+1),ref(scope+2)));
        before.add(start);

        ArrayList<Object> locals=frameLocals(frame);
        Object[] original=locals.toArray();
        for (int i=frame.locals.size();i<scope;i++) locals.add(TOP);
        locals.add("java/lang/Object");
        int remaining=tile?1:3;
        InsnList after=list(end,ref(scope),call(NATIVE,finish,"("+OBJ+")V"),new JumpInsnNode(GOTO,done),
            failed,new FrameNode(F_FULL,locals.size(),locals.toArray(),1,new Object[]{"java/lang/Throwable"}),
            ref(scope),call(NATIVE,finish,"("+OBJ+")V"),new InsnNode(ATHROW),
            denied,new FrameNode(F_FULL,original.length,original,remaining,frame.stack.subList(0,remaining).toArray()));
        if (!tile) after.add(new InsnNode(POP2));
        after.add(new InsnNode(POP));
        after.add(done);
        if (!followingFrame(site)) after.add(new FrameNode(F_FULL,original.length,original,0,new Object[0]));
        m.instructions.insertBefore(site,before);
        m.instructions.insert(site,after);
        m.tryCatchBlocks.add(0,new TryCatchBlockNode(start,end,failed,null));
        m.maxLocals=Math.max(m.maxLocals,scope+(tile?1:3));
    }

    private static boolean ticks(MethodNode m) {
        boolean changed = false;
        for (AbstractInsnNode p : m.instructions.toArray()) {
            if (!(p instanceof MethodInsnNode)) continue;
            MethodInsnNode n = (MethodInsnNode)p;
            if ((n.owner.endsWith("/ITickable") || n.owner.endsWith("/TileEntity"))
                    && is(n.name,"update","func_73660_a","updateEntity","func_145845_h") && n.desc.equals("()V")) {
                m.instructions.set(n,call(NATIVE,"tile","("+OBJ+")V"));
                changed = true;
            } else if (n.owner.equals("net/minecraft/block/Block") && n.getOpcode()==INVOKEVIRTUAL &&
                    is(n.name,"randomTick","func_180645_a","updateTick","func_180650_b","func_149674_a")) {
                String desc = COLOR ? "("+OBJ+OBJ+OBJ+OBJ+OBJ+")V" : "("+OBJ+OBJ+"III"+OBJ+")V";
                queuedTick(m,n,null);
                m.instructions.set(n,call(NATIVE,is(n.name,"randomTick","func_180645_a") ? "random" : "scheduled",desc));
                changed = true;
            }
        }
        return changed;
    }
}
