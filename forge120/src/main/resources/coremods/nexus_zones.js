function initializeCoreMod() {
    var Opcodes = Java.type('org.objectweb.asm.Opcodes');
    var InsnList = Java.type('org.objectweb.asm.tree.InsnList');
    var InsnNode = Java.type('org.objectweb.asm.tree.InsnNode');
    var VarInsnNode = Java.type('org.objectweb.asm.tree.VarInsnNode');
    var FieldInsnNode = Java.type('org.objectweb.asm.tree.FieldInsnNode');
    var MethodInsnNode = Java.type('org.objectweb.asm.tree.MethodInsnNode');
    var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');
    var hook = 'com/nobodiiiii/nexus/StreamingWorld';
    function call(name, descriptor) { return new MethodInsnNode(Opcodes.INVOKESTATIC, hook, name, descriptor, false); }
    function target(cls, method, descriptor) {
        return {type: 'METHOD', 'class': cls, methodName: ASMAPI.mapMethod(method), methodDesc: descriptor};
    }
    function afterReturns(method, callback) {
        var count = 0;
        for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.getOpcode() === Opcodes.ARETURN) { method.instructions.insertBefore(i, callback()); count++; }
        }
        if (count === 0) throw new Error('Epoch Nexus: missing return in native chunk method');
        return method;
    }
    function fenceZoneAction(method, check, rejectedValue, returnOpcode, annotation) {
        var LabelNode = Java.type('org.objectweb.asm.tree.LabelNode');
        var JumpInsnNode = Java.type('org.objectweb.asm.tree.JumpInsnNode');
        var FrameNode = Java.type('org.objectweb.asm.tree.FrameNode');
        var resume = new LabelNode();
        check.add(new JumpInsnNode(Opcodes.IFNE, resume));
        if (rejectedValue !== null) check.add(rejectedValue);
        check.add(new InsnNode(returnOpcode));
        check.add(resume);
        check.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        method.instructions.insert(check);
        method.maxStack = Math.max(method.maxStack, 4);
        if (annotation !== null) method.visitAnnotation(annotation, true).visitEnd();
        return method;
    }
    var signalArgs = 'Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;';
    var analogArgs = 'Lnet/minecraft/core/BlockPos;';
    function readMirrorSignal(method, analog) {
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD, analog ? 1 : 0));
        code.add(new VarInsnNode(Opcodes.ALOAD, analog ? 2 : 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canReadSignal',
            '(Ljava/lang/Object;' + analogArgs + ')Z', false));
        return fenceZoneAction(method, code, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, null);
    }
    function isolateMechanic(type, solidBoundary) {
        var getter = 'Lnet/minecraft/world/level/BlockGetter;';
        var block = 'Lnet/minecraft/world/level/block/state/BlockState;';
        var fluid = 'Lnet/minecraft/world/level/material/FluidState;';
        var blockRead = ASMAPI.mapMethod('m_8055_'), fluidRead = ASMAPI.mapMethod('m_6425_');
        for (var m = 0; m < type.methods.size(); m++) {
            var method = type.methods.get(m);
            for (var i = method.instructions.getFirst(); i !== null;) {
                var next = i.getNext();
                if (i.getOpcode() === Opcodes.INVOKEVIRTUAL || i.getOpcode() === Opcodes.INVOKEINTERFACE) {
                    var read = null;
                    if (i.desc === '(' + analogArgs + ')' + block && (i.name === blockRead || i.name === 'getBlockState'))
                        read = solidBoundary ? 'sealedBlock' : 'isolatedBlock';
                    if (i.desc === '(' + analogArgs + ')' + fluid && (i.name === fluidRead || i.name === 'getFluidState'))
                        read = 'sealedFluid';
                    if (read !== null) method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        'com/nobodiiiii/nexus/ZoneTicketManager', read, '(' + getter + i.desc.substring(1), false));
                }
                i = next;
            }
        }
        return type;
    }
    var particleHook = 'com/nobodiiiii/nexus/ZoneParticleDraw';
    function particleBatch(method) {
        for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.getOpcode() === Opcodes.INVOKESTATIC && i.owner === 'com/mojang/blaze3d/systems/RenderSystem'
                && i.name === 'drawElements' && i.desc === '(III)V') {
                method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'elements', i.desc, false));
                return method;
            }
        }
        ASMAPI.log('WARN', 'Epoch Nexus: native particle batch draw unavailable');
        return method;
    }
    function fencePacketDispatch(method, hookName) {
        var handle = ASMAPI.mapMethod('m_5797_'), matches = 0;
        for (var i = method.instructions.getFirst(); i !== null;) {
            var next = i.getNext();
            if (i.getOpcode() === Opcodes.INVOKEINTERFACE && i.owner === 'net/minecraft/network/protocol/Packet'
                && i.desc === '(Lnet/minecraft/network/PacketListener;)V' && (i.name === handle || i.name === 'handle')) {
                method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', hookName,
                    '(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;)V', false));
                matches++;
            }
            i = next;
        }
        if (matches !== 1) throw new Error('Epoch Nexus: unexpected native packet dispatch count ' + matches);
        method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$PacketFence;', true).visitEnd();
        return method;
    }
    var inputRouter = 'com/nobodiiiii/nexus/ZoneInputRouter';
    function inputDevice(cls, srg, desc, name, load) {
        return {
            target: target(cls, srg, desc),
            transformer: function(method) {
                var code = new InsnList();
                var slot = 1;
                for (var i = 0; i < load.length; i++) {
                    code.add(new VarInsnNode(load[i], slot));
                    slot += load[i] === Opcodes.ILOAD ? 1 : 2;
                }
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, name, desc.slice(0, -1) + 'Z', false));
                method.maxStack = Math.max(method.maxStack, slot - 1);
                return fenceZoneAction(method, code, null, Opcodes.RETURN, null);
            }
        };
    }
    var keyHandler = 'net.minecraft.client.KeyboardHandler';
    var mouseHandler = 'net.minecraft.client.MouseHandler';
    var j = Opcodes.LLOAD, i = Opcodes.ILOAD, d = Opcodes.DLOAD;
    var interaction = 'com/nobodiiiii/nexus/ZoneCrossInteraction';
    var screenRelay = 'com/nobodiiiii/nexus/ZoneRemoteUi';
    function clickGate(srg, attack) {
        return {
            target: target('net.minecraft.client.Minecraft', srg, attack ? '()Z' : '()V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 0));
                check.add(new InsnNode(attack ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'click', '(Lnet/minecraft/client/Minecraft;Z)Z', false));
                return fenceZoneAction(method, check, attack ? new InsnNode(Opcodes.ICONST_0) : null,
                    attack ? Opcodes.IRETURN : Opcodes.RETURN, null);
            }
        };
    }
    function screenPointer(srg, axis) {
        return {
            target: target(mouseHandler, srg, '()D'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.DRETURN) continue;
                    var code = new InsnList();
                    code.add(new InsnNode(axis));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, screenRelay, 'pointer', '(DI)D', false));
                    method.instructions.insertBefore(n, code);
                    count++;
                }
                if (count !== 1) throw new Error('Epoch Nexus: unexpected mouse position returns');
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        };
    }
    return {
        'cross_zone_attack': clickGate('m_202354_', true),
        'cross_zone_use': clickGate('m_91277_', false),
        'cross_zone_mining': {
            target: target('net.minecraft.client.Minecraft', 'm_91386_', '(Z)V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ILOAD, 1));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'continueAttack', '(Z)Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'zone_screen_mouse_x': screenPointer('m_91589_', Opcodes.ICONST_0),
        'zone_screen_mouse_y': screenPointer('m_91594_', Opcodes.ICONST_1),
        'zone_screen_modifiers': {
            target: target('com.mojang.blaze3d.platform.InputConstants', 'm_84830_', '(JI)Z'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null;) {
                    var next = n.getNext();
                    if (n.getOpcode() === Opcodes.INVOKESTATIC && n.owner === 'org/lwjgl/glfw/GLFW'
                        && n.name === 'glfwGetKey' && n.desc === '(JI)I') {
                        method.instructions.set(n, new MethodInsnNode(Opcodes.INVOKESTATIC, screenRelay, 'keyState', '(JI)I', false));
                        count++;
                    }
                    n = next;
                }
                if (count !== 1) throw new Error('Epoch Nexus: unexpected native modifier query');
                return method;
            }
        },
        'route_window_key': inputDevice(keyHandler, 'm_90893_', '(JIIII)V', 'key', [j, i, i, i, i]),
        'route_window_character': inputDevice(keyHandler, 'm_90889_', '(JII)V', 'character', [j, i, i]),
        'route_window_button': inputDevice(mouseHandler, 'm_91530_', '(JIII)V', 'button', [j, i, i, i]),
        'route_window_cursor': inputDevice(mouseHandler, 'm_91561_', '(JDD)V', 'cursor', [j, d, d]),
        'route_window_scroll': inputDevice(mouseHandler, 'm_91526_', '(JDD)V', 'scroll', [j, d, d]),
        'route_window_cursor_generation': {
            target: target(mouseHandler, 'm_91590_', '(JDD)V'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null;) {
                    var next = n.getNext();
                    if (n.getOpcode() === Opcodes.INVOKEVIRTUAL && n.owner === 'net/minecraft/client/Minecraft'
                        && n.desc === '(Ljava/lang/Runnable;)V') {
                        method.instructions.set(n, new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'queueCursor',
                            '(Lnet/minecraft/client/Minecraft;Ljava/lang/Runnable;)V', false));
                        count++;
                    }
                    n = next;
                }
                if (count !== 1) throw new Error('Epoch Nexus: unexpected queued GLFW cursor callback');
                return method;
            }
        },
        'route_window_grab': {
            target: target(mouseHandler, 'm_91601_', '()V'),
            transformer: function(method) {
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.RETURN) continue;
                    var reset = new InsnList();
                    reset.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    reset.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'afterGrab',
                        '(Lnet/minecraft/client/MouseHandler;)V', false));
                    method.instructions.insertBefore(n, reset);
                }
                var check = new InsnList();
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'beforeGrab', '()Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'route_window_gameplay_tick': {
            target: target('net.minecraft.client.Minecraft', 'm_91279_', '()V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turnAllowed', '()Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'route_window_turn': {
            target: target(mouseHandler, 'm_91523_', '()V'),
            transformer: function(method) {
                var name = ASMAPI.mapMethod('m_19884_'), found = null;
                var player = 'net/minecraft/client/player/LocalPlayer';
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() === Opcodes.INVOKEVIRTUAL && n.owner === player && n.desc === '(DD)V'
                        && (n.name === name || n.name === 'turn')) {
                        if (found !== null) throw new Error('Epoch Nexus: ambiguous native mouse turn');
                        found = n;
                    }
                }
                if (found === null) throw new Error('Epoch Nexus: missing native mouse turn');
                method.instructions.set(found, new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turn', '(L' + player + ';DD)V', false));
                var check = new InsnList();
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turnAllowed', '()Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'route_window_focus': {
            target: target('net.minecraft.client.Minecraft', 'm_7440_', '(Z)V'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.RETURN) continue;
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new VarInsnNode(Opcodes.ILOAD, 1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'focus', '(Lnet/minecraft/client/Minecraft;Z)V', false));
                    method.instructions.insertBefore(n, code);
                    count++;
                }
                if (count !== 1) throw new Error('Epoch Nexus: missing native focus callback return');
                return method;
            }
        },
        'fence_chat_command_task': {
            target: target('net.minecraft.server.network.ServerGamePacketListenerImpl', 'm_214047_',
                '(Lnet/minecraft/network/protocol/game/ServerboundChatCommandPacket;)V'),
            transformer: function(method) {
                var submit = ASMAPI.mapMethod('m_18707_'), count = 0;
                for (var i = method.instructions.getFirst(); i !== null;) {
                    var next = i.getNext();
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/server/MinecraftServer'
                        && (i.name === submit || i.name === 'submit')
                        && i.desc === '(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;') {
                        var context = new InsnList();
                        context.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        context.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        method.instructions.insertBefore(i, context);
                        method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            'com/nobodiiiii/nexus/ZoneServerWake', 'submitChatCommand',
                            '(Lnet/minecraft/server/MinecraftServer;Ljava/lang/Runnable;Lnet/minecraft/network/protocol/Packet;'
                            + 'Lnet/minecraft/server/network/ServerGamePacketListenerImpl;)Ljava/util/concurrent/CompletableFuture;', false));
                        count++;
                    }
                    i = next;
                }
                if (count !== 1) throw new Error('Epoch Nexus: unexpected native command task count ' + count);
                method.maxStack = Math.max(method.maxStack, 5);
                return method;
            }
        },
        'sync_zone_pause': {
            target: target('net.minecraft.client.server.IntegratedServer', 'm_5705_', '(Ljava/util/function/BooleanSupplier;)V'),
            transformer: function(method) {
                var server = 'net/minecraft/client/server/IntegratedServer';
                var paused = ASMAPI.mapMethod('m_91104_'), keepalive = ASMAPI.mapMethod('m_174968_');
                var reads = 0, ticks = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!(i instanceof MethodInsnNode)) continue;
                    var after = new InsnList();
                    after.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    if (i.owner === 'net/minecraft/client/Minecraft' && i.desc === '()Z' && (i.name === paused || i.name === 'isPaused')) {
                        after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZonePause', 'serverPaused', '(ZL' + server + ';)Z', false));
                        reads++;
                    } else if (i.owner === server && i.desc === '()V' && (i.name === keepalive || i.name === 'tickPaused')) {
                        after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZonePause', 'tickPaused', '(L' + server + ';)V', false));
                        ticks++;
                    } else continue;
                    method.instructions.insert(i, after);
                }
                if (reads !== 1 || ticks !== 1) throw new Error('Epoch Nexus: unexpected integrated pause anchors ' + reads + '/' + ticks);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'wake_zone_control': {
            target: target('net.minecraft.server.MinecraftServer', 'm_130012_', '()V'),
            transformer: function(method) {
                var managed = ASMAPI.mapMethod('m_18701_'), matches = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'net/minecraft/server/MinecraftServer'
                        || i.desc !== '(Ljava/util/function/BooleanSupplier;)V'
                        || (i.name !== managed && i.name !== 'managedBlock')) continue;
                    var wrap = new InsnList();
                    wrap.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    wrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', 'waitCondition',
                        '(Ljava/util/function/BooleanSupplier;Lnet/minecraft/server/MinecraftServer;)Ljava/util/function/BooleanSupplier;', false));
                    method.instructions.insertBefore(i, wrap);
                    matches++;
                }
                if (matches !== 1) throw new Error('Epoch Nexus: unexpected native server wait anchor count ' + matches);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'fence_queued_zone_packets': {
            target: target('net.minecraft.network.protocol.PacketUtils', 'm_263899_',
                '(Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/protocol/Packet;)V'),
            transformer: function(method) { return fencePacketDispatch(method, 'dispatchPacket'); }
        },
        'fence_direct_zone_packets': {
            target: target('net.minecraft.network.Connection', 'm_129517_',
                '(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;)V'),
            transformer: function(method) { return fencePacketDispatch(method, 'receivePacket'); }
        },
        // Only these native mechanical reads see the sealed seam. Collision, light and rendering keep the actual mirror.
        'isolate_zone_fluid': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.material.FlowingFluid'},
            transformer: function(type) { return isolateMechanic(type, true); }
        },
        'isolate_zone_blast': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.Explosion'},
            transformer: function(type) { return isolateMechanic(type, true); }
        },
        'isolate_zone_wire': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.block.RedStoneWireBlock'},
            transformer: function(type) { return isolateMechanic(type, false); }
        },
        'isolate_zone_piston': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.block.piston.PistonStructureResolver'},
            transformer: function(type) { return isolateMechanic(type, true); }
        },
        'isolate_zone_chest': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.block.ChestBlock'},
            transformer: function(type) { return isolateMechanic(type, false); }
        },
        'read_zone_mirror_weak_signal': {
            target: target('net.minecraft.world.level.SignalGetter', 'm_277185_', '(' + signalArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, false); }
        },
        'read_zone_mirror_direct_signal': {
            target: target('net.minecraft.world.level.SignalGetter', 'm_277075_', '(' + signalArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, false); }
        },
        'read_zone_mirror_analog_signal': {
            target: target('net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase', 'm_60674_',
                '(Lnet/minecraft/world/level/Level;' + analogArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, true); }
        },
        'record_zone_particle_origin': {
            target: target('net.minecraft.client.particle.ParticleEngine', 'm_107344_', '(Lnet/minecraft/client/particle/Particle;)V'),
            transformer: function(method) {
                var origin = new InsnList();
                origin.add(new VarInsnNode(Opcodes.ALOAD, 1));
                origin.add(new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'born', '(Lnet/minecraft/client/particle/Particle;)V', false));
                method.instructions.insert(origin);
                return method;
            }
        },
        'partition_zone_particle_render': {
            // This overload is added by Forge and retains its Java name in production.
            target: target('net.minecraft.client.particle.ParticleEngine', 'render',
                '(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V'),
            transformer: function(method) {
                var render = ASMAPI.mapMethod('m_5744_'), end = ASMAPI.mapMethod('m_6294_');
                var nativeRender = null, nativeEnd = null;
                var particle = 'net/minecraft/client/particle/Particle', type = 'net/minecraft/client/particle/ParticleRenderType';
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === particle && (i.name === render || i.name === 'render')
                        && i.desc === '(Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/client/Camera;F)V') nativeRender = i;
                    if (i.getOpcode() === Opcodes.INVOKEINTERFACE && i.owner === type && (i.name === end || i.name === 'end')
                        && i.desc === '(Lcom/mojang/blaze3d/vertex/Tesselator;)V') nativeEnd = i;
                }
                if (nativeRender === null || nativeEnd === null) {
                    ASMAPI.log('WARN', 'Epoch Nexus: native particle render scope unavailable');
                    return method;
                }
                method.instructions.set(nativeRender, new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook,
                    'render', '(L' + particle + ';' + nativeRender.desc.substring(1), false));
                method.instructions.set(nativeEnd, new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook,
                    'finish', '(L' + type + ';' + nativeEnd.desc.substring(1), false));
                return method;
            }
        },

        'capture_zone_particle_batch': {
            target: target('com.mojang.blaze3d.vertex.VertexBuffer', 'm_166882_', '()V'),
            transformer: function(method) { return particleBatch(method); }
        },
        'filter_zone_terrain_draw': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_172993_',
                '(Lnet/minecraft/client/renderer/RenderType;Lcom/mojang/blaze3d/vertex/PoseStack;DDDLorg/joml/Matrix4f;)V'),
            transformer: function(method) {
                var originName = ASMAPI.mapMethod('m_112839_');
                var drawName = ASMAPI.mapMethod('m_166882_');
                var compiledName = ASMAPI.mapMethod('m_112835_');
                var emptyName = ASMAPI.mapMethod('m_112758_');
                var renderer = 'net/minecraft/client/renderer/LevelRenderer';
                var renderChunk = 'net/minecraft/client/renderer/chunk/ChunkRenderDispatcher$RenderChunk';
                var compiledChunk = 'net/minecraft/client/renderer/chunk/ChunkRenderDispatcher$CompiledChunk';
                var layers = 'Lnet/minecraft/client/renderer/RenderType;';
                var empty = null;
                function previous(node) {
                    var step = node === null ? null : node.getPrevious();
                    while (step !== null && step.getOpcode() < 0) step = step.getPrevious();
                    return step;
                }
                var origin = null;
                var draw = null;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL) continue;
                    if (i.owner === compiledChunk && (i.name === emptyName || i.name === 'isEmpty') && i.desc === '(' + layers + ')Z') {
                        if (empty !== null) throw new Error('Epoch Nexus: ambiguous native section guard');
                        empty = i;
                    }
                    if (i.owner === renderChunk && (i.name === originName || i.name === 'getOrigin') && i.desc === '()Lnet/minecraft/core/BlockPos;') {
                        var store = i.getNext();
                        while (store !== null && store.getOpcode() < 0) store = store.getNext();
                        if (origin !== null || store === null || store.getOpcode() !== Opcodes.ASTORE)
                            throw new Error('Epoch Nexus: ambiguous rendered section origin');
                        origin = store;
                    }
                    if (i.owner === 'com/mojang/blaze3d/vertex/VertexBuffer' && (i.name === drawName || i.name === 'draw')
                        && i.desc === '()V') {
                        if (draw !== null || origin === null) throw new Error('Epoch Nexus: ambiguous native section draw');
                        draw = i;
                    }
                }
                if (origin === null || draw === null || empty === null)
                    throw new Error('Epoch Nexus: missing native terrain guard or draw');
                var compiled = previous(previous(empty));
                if (compiled === null || compiled.getOpcode() !== Opcodes.INVOKEVIRTUAL || compiled.owner !== renderChunk
                    || (compiled.name !== compiledName && compiled.name !== 'getCompiledChunk')
                    || compiled.desc !== '()L' + compiledChunk + ';')
                    throw new Error('Epoch Nexus: missing native section guard input');
                method.instructions.remove(compiled);
                method.instructions.set(empty, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTerrainDraw',
                    'skipChunk', '(L' + renderChunk + ';' + layers + ')Z', false));
                var entry = new InsnList();
                entry.add(new VarInsnNode(Opcodes.ALOAD, 1));
                entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                    'beforeLayer', '(' + layers + ')V', false));
                method.instructions.insert(entry);
                method.instructions.insertBefore(draw, new VarInsnNode(Opcodes.ALOAD, origin.var));
                method.instructions.insertBefore(draw, new VarInsnNode(Opcodes.ALOAD, 1));
                method.instructions.set(draw, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTerrainDraw',
                    'draw', '(Lcom/mojang/blaze3d/vertex/VertexBuffer;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/RenderType;)V', false));
                method.maxStack = Math.max(method.maxStack, 10);
                return method;
            }
        },
        'center_zone_view_area': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_194338_',
                '(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;ZZ)V'),
            transformer: function(method) {
                var names = [ASMAPI.mapMethod('m_20185_'), ASMAPI.mapMethod('m_20186_'), ASMAPI.mapMethod('m_20189_')];
                var nativeNames = ['getX', 'getY', 'getZ'];
                var axes = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'net/minecraft/client/player/LocalPlayer'
                        || i.desc !== '()D') continue;
                    var axis = names.indexOf(String(i.name));
                    if (axis < 0) axis = nativeNames.indexOf(String(i.name));
                    if (axis < 0) continue;
                    if (axes & (1 << axis)) throw new Error('Epoch Nexus: ambiguous native view area coordinate');
                    axes |= 1 << axis;
                    var code = new InsnList();
                    code.add(new InsnNode(Opcodes.ICONST_0 + axis));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                        'viewAreaCoordinate', '(DI)D', false));
                    method.instructions.insert(i, code);
                }
                if (axes !== 7) throw new Error('Epoch Nexus: missing native view area coordinates');
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'nexus_window_startup': {
            target: target('com.mojang.blaze3d.platform.Window', '<init>',
                '(Lcom/mojang/blaze3d/platform/WindowEventHandler;Lcom/mojang/blaze3d/platform/ScreenManager;Lcom/mojang/blaze3d/platform/DisplayData;Ljava/lang/String;Ljava/lang/String;)V'),
            transformer: function(method) {
                var supplier = 'Ljava/util/function/LongSupplier;', count = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!(i instanceof MethodInsnNode) || i.owner !== 'net/minecraftforge/fml/loading/ImmediateWindowHandler'
                        || i.name !== 'setupMinecraftWindow' || !i.desc.endsWith(supplier + ')J')) continue;
                    method.instructions.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/BorderlessWindow',
                        'startupMonitor', '(' + supplier + ')' + supplier, false));
                    count++;
                }
                if (count !== 1) throw new Error('Epoch Nexus: missing Forge window handoff');
                return method;
            }
        },
        'nexus_window_mode': {
            target: target('com.mojang.blaze3d.platform.Window', 'm_85453_', '()V'),
            transformer: function(method) {
                var api = 'com/nobodiiiii/nexus/BorderlessWindow', glfw = 'org/lwjgl/glfw/GLFW';
                var monitor = 'com/mojang/blaze3d/platform/Monitor', reads = 0, modes = 0, writes = 0;
                var placement = api + '$Placement', slot = method.maxLocals;
                var args = ['handle', 'monitor', 'x', 'y', 'width', 'height', 'refresh'];
                method.maxLocals = slot + 1;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!(i instanceof MethodInsnNode)) continue;
                    if (i.owner === glfw && i.name === 'glfwGetWindowMonitor' && i.desc === '(J)J') {
                        var read = new InsnList();
                        read.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        read.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'previousMonitor',
                            '(JLcom/mojang/blaze3d/platform/Window;)J', false));
                        method.instructions.insert(i, read);
                        reads++;
                    } else if (i.owner === monitor && i.desc === '(Ljava/util/Optional;)Lcom/mojang/blaze3d/platform/VideoMode;') {
                        i.setOpcode(Opcodes.INVOKESTATIC);
                        i.owner = api; i.name = 'desktopMode'; i.desc = '(L' + monitor + ';' + i.desc.substring(1);
                        modes++;
                    } else if (i.owner === glfw && i.name === 'glfwSetWindowMonitor' && i.desc === '(JJIIIII)V') {
                        // IMBlocker's WindowsFullScreenPatch injects AFTER the original GLFW invocation.
                        var before = new InsnList(), after = new InsnList();
                        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'prepareMonitor',
                            '(JJIIIII)L' + placement + ';', false));
                        before.add(new VarInsnNode(Opcodes.ASTORE, slot));
                        for (var a = 0; a < args.length; a++) {
                            before.add(new VarInsnNode(Opcodes.ALOAD, slot));
                            before.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, placement, args[a], a < 2 ? '()J' : '()I', false));
                        }
                        after.add(new VarInsnNode(Opcodes.ALOAD, slot));
                        after.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, placement, 'finish', '()V', false));
                        method.instructions.insertBefore(i, before);
                        method.instructions.insert(i, after);
                        writes++;
                    }
                }
                if (reads !== 1 || modes !== 1 || writes !== 2) throw new Error('Epoch Nexus: unexpected fullscreen calls');
                return method;
            }
        },
        'schedule_zone_frame': {
            target: target('net.minecraft.client.Minecraft', 'm_91383_', '(Z)V'),
            transformer: function(method) {
                var api = 'com/nobodiiiii/nexus/ZoneFramePresenter';
                var rules = [
                    ['com/mojang/blaze3d/pipeline/RenderTarget', 'bindWrite', 'm_83947_', '(Z)V',
                        'bindFrameTarget', '(Lcom/mojang/blaze3d/pipeline/RenderTarget;Z)V', Opcodes.INVOKEVIRTUAL],
                    ['net/minecraft/client/renderer/GameRenderer', 'render', 'm_109093_', '(FJZ)V',
                        'renderWorld', '(Lnet/minecraft/client/renderer/GameRenderer;FJZ)V', Opcodes.INVOKEVIRTUAL],
                    ['com/mojang/blaze3d/systems/RenderSystem', 'limitDisplayFPS', 'limitDisplayFPS', '(I)V',
                        'limit', '(I)V', Opcodes.INVOKESTATIC],
                    ['com/mojang/blaze3d/pipeline/RenderTarget', 'blitToScreen', 'm_83938_', '(II)V',
                        'present', '(Lcom/mojang/blaze3d/pipeline/RenderTarget;II)V', Opcodes.INVOKEVIRTUAL],
                    ['com/mojang/blaze3d/platform/Window', 'updateDisplay', 'm_85435_', '()V',
                        'swap', '(Lcom/mojang/blaze3d/platform/Window;)V', Opcodes.INVOKEVIRTUAL]
                ];
                for (var r = 0; r < rules.length; r++) {
                    var rule = rules[r], mapped = ASMAPI.mapMethod(rule[2]), found = null;
                    for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                        if (i.getOpcode() !== rule[6] || i.owner !== rule[0] || i.desc !== rule[3] ||
                            (i.name !== rule[1] && i.name !== rule[2] && i.name !== mapped)) continue;
                        if (found !== null) throw new Error('Epoch Nexus: ambiguous frame hook ' + rule[1]);
                        found = i;
                    }
                    if (found === null) throw new Error('Epoch Nexus: missing frame hook ' + rule[1]);
                    method.instructions.set(found, new MethodInsnNode(Opcodes.INVOKESTATIC, api, rule[4], rule[5], false));
                }
                return method;
            }
        },
        'shutdown_zone_frames': {
            target: target('net.minecraft.client.Minecraft', 'close', '()V'),
            transformer: function(method) {
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneFramePresenter',
                    'shutdown', '(Lnet/minecraft/client/Minecraft;)V', false));
                method.instructions.insert(code);
                method.maxStack = Math.max(method.maxStack, 1);
                return method;
            }
        },
        'invalidate_zone_prewarm_light': {
            target: target('net.minecraft.client.multiplayer.ClientChunkCache', 'm_6506_',
                '(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/SectionPos;)V'),
            transformer: function(method) {
                method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/ZoneFramePresenter', 'lightChanged', '()V', false));
                return method;
            }
        },
        'scope_zone_entities': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_109517_',
                '(Lnet/minecraft/world/entity/Entity;DDDFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V'),
            transformer: function(method) {
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture', 'drawActor',
                    '(Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, code, null, Opcodes.RETURN, null);
            }
        },
        'capture_zone_world': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_109599_',
                '(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V'),
            transformer: function(method) {
                var cloudsName = ASMAPI.mapMethod('m_253054_'), weatherName = ASMAPI.mapMethod('m_109703_');
                var effects = 0, visibility = 0, actorSections = 0, blockActors = 0;
                var compiled = ASMAPI.mapMethod('m_202430_'), renderTile = ASMAPI.mapMethod('m_112267_');
                var renderer = 'net/minecraft/client/renderer/LevelRenderer';
                var tiles = 'net/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher';
                var tileDraw = '(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V';
                var setup = ASMAPI.mapMethod('m_194338_');
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === renderer
                        && (i.name === compiled || i.name === 'isChunkCompiled') && i.desc === '(Lnet/minecraft/core/BlockPos;)Z') {
                        var section = new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'actorSectionVisible', '(L' + renderer + ';' + i.desc.substring(1), false);
                        method.instructions.set(i, section);
                        i = section;
                        actorSections++;
                    }
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === tiles && i.desc === tileDraw
                        && (i.name === renderTile || i.name === 'render')) {
                        var blockActor = new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'drawBlockActor', '(L' + tiles + ';' + i.desc.substring(1), false);
                        method.instructions.set(i, blockActor);
                        i = blockActor;
                        blockActors++;
                    }
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/client/renderer/LevelRenderer'
                        && (i.name === setup || i.name === 'setupRender')
                        && i.desc === '(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;ZZ)V') {
                        var residency = new InsnList();
                        residency.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        residency.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'retainSpecialSections', '(Lnet/minecraft/client/renderer/LevelRenderer;)V', false));
                        method.instructions.insert(i, residency);
                        visibility++;
                    }
                    if (i.getOpcode() === Opcodes.RETURN) {
                        var finish = new InsnList();
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        finish.add(new VarInsnNode(Opcodes.FLOAD, 2));
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 6));
                        finish.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'endNativeWorld', '(Lcom/mojang/blaze3d/vertex/PoseStack;FLnet/minecraft/client/Camera;)V', false));
                        method.instructions.insertBefore(i, finish);
                        method.maxStack = Math.max(method.maxStack, 3);
                    }
                    if ((i.getOpcode() === Opcodes.INVOKEVIRTUAL || i.getOpcode() === Opcodes.INVOKESPECIAL)
                        && i.owner === 'net/minecraft/client/renderer/LevelRenderer'
                        && ((i.name === cloudsName || i.name === 'renderClouds')
                                && i.desc === '(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;FDDD)V'
                            || (i.name === weatherName || i.name === 'renderSnowAndRain')
                                && i.desc === '(Lnet/minecraft/client/renderer/LightTexture;FDDD)V')) {
                        method.instructions.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'beforeBackgroundEffects', '()V', false));
                        effects++;
                    }
                }
                if (effects !== 4 || visibility !== 1 || actorSections !== 1 || blockActors !== 2)
                    throw new Error('Epoch Nexus: unexpected native level draw stages');
                var scope = new InsnList();
                scope.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                    'beginNativeWorld', '()Z', false));
                return fenceZoneAction(method, scope, null, Opcodes.RETURN, null);
            }
        },
        'zone_overlay_gl_state': {
            target: {type:'CLASS', 'name':'com.mojang.blaze3d.platform.GlStateManager'},
            transformer: function(type) {
                for (var m = 0; m < type.methods.size(); m++) {
                    var method = type.methods.get(m);
                    for (var i = method.instructions.getFirst(); i !== null;) {
                        var next = i.getNext(), bridge = null;
                        if (i.getOpcode() === Opcodes.INVOKESTATIC) {
                            if (i.owner === 'org/lwjgl/opengl/GL11' && i.name === 'glBlendFunc' && i.desc === '(II)V') bridge = 'blendFunc';
                            if (i.owner === 'org/lwjgl/opengl/GL14' && i.name === 'glBlendFuncSeparate' && i.desc === '(IIII)V') bridge = 'blendFuncSeparate';
                            if (i.owner === 'org/lwjgl/opengl/GL30' && i.name === 'glBindFramebuffer' && i.desc === '(II)V') bridge = 'bindFramebuffer';
                        }
                        if (bridge !== null) method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            'com/nobodiiiii/nexus/ZoneOverlayPass', bridge, i.desc, false));
                        i = next;
                    }
                }
                return type;
            }
        },
        'collect_remote_screen': {
            target: target('net.minecraft.client.renderer.GameRenderer', 'm_109093_', '(FJZ)V'),
            transformer: function(method) {
                var glClear = ASMAPI.mapMethod('m_69421_');
                var firstClear = false;
                var returns = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!firstClear && i.getOpcode() === Opcodes.INVOKESTATIC && i.owner === 'com/mojang/blaze3d/systems/RenderSystem'
                        && (i.name === 'clear' || i.name === glClear || i.name === 'm_69421_') && i.desc === '(IZ)V') {
                        var mask = i.getPrevious();
                        while (mask !== null && mask.getOpcode() < 0) mask = mask.getPrevious();
                        if (mask !== null) mask = mask.getPrevious(); // skip the platform-error boolean
                        while (mask !== null && mask.getOpcode() < 0) mask = mask.getPrevious();
                        if (mask === null || mask.getOpcode() !== Opcodes.SIPUSH || mask.operand !== 256) continue;
                        method.instructions.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            'com/nobodiiiii/nexus/ZoneFramePresenter', 'beginScreen', '()V', false));
                        firstClear = true;
                    }
                    if (i.getOpcode() === Opcodes.RETURN) {
                        method.instructions.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            'com/nobodiiiii/nexus/ZoneFramePresenter', 'endScreen', '()V', false));
                        returns++;
                    }
                }
                if (!firstClear || returns === 0) throw new Error('Epoch Nexus: missing native GUI render phase');
                return method;
            }
        },
        'share_zone_world_projection': {
            target: target('net.minecraft.client.renderer.GameRenderer', 'm_109089_', '(FJLcom/mojang/blaze3d/vertex/PoseStack;)V'),
            transformer: function(method) {
                var matrix = 'Lorg/joml/Matrix4f;';
                var nativeName = ASMAPI.mapMethod('m_252879_');
                var projection = 0, culling = 0;
                var drawProjection = -1;
                var frustum = ASMAPI.mapMethod('m_253210_');
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/client/renderer/GameRenderer'
                        && (i.name === nativeName || i.name === 'resetProjectionMatrix') && i.desc === '(' + matrix + ')V') {
                        if (i.getPrevious().getOpcode() !== Opcodes.ALOAD) throw new Error('Epoch Nexus: missing world projection local');
                        drawProjection = i.getPrevious().var;
                        method.instructions.insertBefore(i, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeCamera',
                            'projection', '(' + matrix + ')' + matrix, false));
                        projection++;
                    }
                    if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/client/renderer/LevelRenderer'
                        && (i.name === frustum || i.name === 'prepareCullFrustum')
                        && i.desc === '(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/world/phys/Vec3;' + matrix + ')V') {
                        if (drawProjection < 0) throw new Error('Epoch Nexus: frustum precedes world projection');
                        var shared = new InsnList();
                        shared.add(new VarInsnNode(Opcodes.ALOAD, 4));
                        shared.add(new VarInsnNode(Opcodes.ALOAD, drawProjection));
                        shared.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeCamera',
                            'align', '(Lcom/mojang/blaze3d/vertex/PoseStack;' + matrix + ')V', false));
                        shared.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeCamera',
                            'projection', '(' + matrix + ')' + matrix, false));
                        method.instructions.insertBefore(i, shared);
                        culling++;
                    }
                }
                if (projection !== 1 || culling !== 1) throw new Error('Epoch Nexus: missing native world projection or culling phase');
                method.maxStack = Math.max(method.maxStack, 6);
                return method;
            }
        },
        'freeze_zone_observer_player_tick': {
            target: target('net.minecraft.server.level.ServerPlayer', 'm_9240_', '()V'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession', 'permitsSimulation',
                    '(Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, gate, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneObserverSession$NativeObserverTickFence;');
            }
        },
        'skip_zone_observer_player_storage': {
            target: target('net.minecraft.client.server.IntegratedPlayerList', 'm_6765_', '(Lnet/minecraft/server/level/ServerPlayer;)V'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession', 'permitsSimulation',
                    '(Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, gate, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneObserverSession$NativeObserverSaveFence;');
            }
        },
        'filter_zone_entity_root_ticks': {
            target: target('net.minecraft.server.level.ServerLevel', 'm_8647_', '(Lnet/minecraft/world/entity/Entity;)V'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canTickEntity',
                    '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, gate, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeEntityFence;');
            }
        },
        'filter_zone_column_ticks': {
            target: target('net.minecraft.server.level.ServerLevel', 'm_183438_', '(J)Z'),
            transformer: function(method) {
                var count = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.IRETURN) continue;
                    var gate = new InsnList();
                    gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    gate.add(new VarInsnNode(Opcodes.LLOAD, 1));
                    gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canTick',
                        '(Lnet/minecraft/server/level/ServerLevel;J)Z', false));
                    gate.add(new InsnNode(Opcodes.IAND));
                    method.instructions.insertBefore(i, gate);
                    count++;
                }
                if (count === 0) throw new Error('Epoch Nexus: missing native column tick predicate');
                method.maxStack = Math.max(method.maxStack, 4);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeTickFence;', true).visitEnd();
                return method;
            }
        },
        'limit_zone_spawn_preload': {
            target: target('net.minecraft.server.MinecraftServer', 'm_129940_', '(Lnet/minecraft/server/level/progress/ChunkProgressListener;)V'),
            transformer: function(method) {
                var ticket = null, comparison = null;
                for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                    if (i.getOpcode()===Opcodes.INVOKEVIRTUAL && i.owner==='net/minecraft/server/level/ServerChunkCache' &&
                        i.desc==='(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V') ticket=i;
                    if (i.getOpcode()===Opcodes.SIPUSH && i.operand===441 && i.getNext()!==null &&
                        (i.getNext().getOpcode()===Opcodes.IF_ICMPEQ || i.getNext().getOpcode()===Opcodes.IF_ICMPNE)) comparison=i.getNext();
                }
                // Keep both vanilla operations together when another mod changes the preload loop.
                if (ticket===null || comparison===null) return method;
                method.instructions.set(ticket,call('prepareSpawnTicket','(Lnet/minecraft/server/level/ServerChunkCache;Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;ILjava/lang/Object;)V'));
                method.instructions.insertBefore(comparison,new VarInsnNode(Opcodes.ALOAD,0));
                method.instructions.insertBefore(comparison,new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/StreamingWorld','spawnReady','(IILnet/minecraft/server/MinecraftServer;)Z',false));
                comparison.setOpcode(comparison.getOpcode()===Opcodes.IF_ICMPEQ ? Opcodes.IFNE : Opcodes.IFEQ);
                return method;
            }
        },
        'guard_zone_lan_publication': {
            target: target('net.minecraft.client.server.IntegratedServer', 'm_7386_',
                '(Lnet/minecraft/world/level/GameType;ZI)Z'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 0));
                check.add(call('canOpenLan', '(Lnet/minecraft/server/MinecraftServer;)Z'));
                return fenceZoneAction(method, check, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, null);
            }
        },
        'drain_projection_before_stop': {
            target: target('net.minecraft.server.MinecraftServer', 'm_7041_', '()V'),
            transformer: function(method) {
                var entry = new InsnList();
                entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/bridge/WorldAccess', 'nativeStopping', '()V', false));
                method.instructions.insert(entry);
                return method;
            }
        },
        'avoid_saving_unvalidated_projection_cache': {
            target: target('net.minecraft.server.level.ChunkMap', 'm_140258_', '(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 1));
                check.add(call('canSaveProjectionChunk', '(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z'));
                return fenceZoneAction(method, check, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, null);
            }
        },

        'track_projection_storage': {
            target: target('net.minecraft.client.gui.screens.worldselection.WorldOpenFlows', 'm_233155_',
                '(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;'),
            transformer: function(method) {
                method.maxStack = Math.max(method.maxStack, 2);
                return afterReturns(method, function() {
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeStorage', 'track',
                        '(Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;', false));
                    return code;
                });
            }
        },
        'reject_canceled_projection_start': {
            target: target('net.minecraft.client.Minecraft', 'm_261031_',
                '(Ljava/lang/String;Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lnet/minecraft/server/packs/repository/PackRepository;Lnet/minecraft/server/WorldStem;Z)V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 2));
                check.add(new VarInsnNode(Opcodes.ALOAD, 4));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeStorage', 'start',
                    '(Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lnet/minecraft/server/WorldStem;)Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'load_authority_before_generation': {
            target: target('net.minecraft.server.level.ChunkMap', 'm_140417_', '(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;'),
            transformer: function(method) {
                var count = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if ((i.getOpcode() === Opcodes.INVOKEVIRTUAL || i.getOpcode() === Opcodes.INVOKESPECIAL) && i.name === ASMAPI.mapMethod('m_214963_')) {
                        var list = new InsnList();
                        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        list.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/server/level/ChunkMap', ASMAPI.mapField('f_140133_'), 'Lnet/minecraft/server/level/ServerLevel;'));
                        list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        list.add(call('loading', '(Ljava/util/concurrent/CompletableFuture;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;'));
                        method.instructions.insert(i, list); count++;
                    }
                }
                if (count !== 1) throw new Error('Epoch Nexus: expected one native chunk read, found ' + count);
                return method;
            }
        },
        'project_entity_page_before_registration': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.entity.PersistentEntitySectionManager'},
            transformer: function(node) {
                var page='net/minecraft/world/level/entity/ChunkEntities', count=0;
                for(var m=0;m<node.methods.size();m++) {
                    var method=node.methods.get(m);
                    if(method.desc!=='()V')continue;
                    for(var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                        if(i.getOpcode()!==Opcodes.INVOKEVIRTUAL || i.owner!==page || i.desc!=='()Ljava/util/stream/Stream;')continue;
                        var extra=new InsnList();extra.add(new VarInsnNode(Opcodes.ALOAD,0));
                        extra.add(call('objectLoad','(L'+page+';Ljava/lang/Object;)L'+page+';'));
                        method.instructions.insertBefore(i,extra);count++;
                    }
                }
                if(count!==1)throw new Error('Epoch Nexus: native entity registration hook count '+count);
                return node;
            }
        },
        'record_explicit_biome_edits': {
            target: {type:'CLASS', 'name':'net.minecraft.server.commands.FillBiomeCommand'},
            transformer: function(node) {
                var count = 0, chunk = 'Lnet/minecraft/world/level/chunk/ChunkAccess;';
                for (var m=0; m<node.methods.size(); m++) {
                    var method = node.methods.get(m);
                    if ((method.access & Opcodes.ACC_STATIC) === 0 || method.desc.indexOf('('+chunk) !== 0
                            || method.desc.indexOf('IIILnet/minecraft/world/level/biome/Climate$Sampler;)') < 0) continue;
                    for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                        if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'org/apache/commons/lang3/mutable/MutableInt'
                                || i.name !== 'increment' || i.desc !== '()V') continue;
                        var edit = new InsnList();
                        edit.add(new VarInsnNode(Opcodes.ALOAD,0));
                        edit.add(new VarInsnNode(Opcodes.ILOAD,5));
                        edit.add(new VarInsnNode(Opcodes.ILOAD,6));
                        edit.add(new VarInsnNode(Opcodes.ILOAD,7));
                        edit.add(call('biomeEdited','('+chunk+'III)V'));
                        method.instructions.insert(i,edit);
                        count++;
                    }
                }
                if (count !== 1) throw new Error('Epoch Nexus: native biome edit hook count '+count);
                return node;
            }
        },
        'capture_entity_page_before_native_save': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.chunk.storage.EntityStorage'},
            transformer: function(node) {
                var level='Lnet/minecraft/server/level/ServerLevel;', page='Lnet/minecraft/world/level/entity/ChunkEntities;';
                var field=null,count=0;
                for(var n=0;n<node.fields.size();n++) if(node.fields.get(n).desc===level)field=node.fields.get(n).name;
                if(field===null)throw new Error('Epoch Nexus: native entity world unavailable');
                for(var m=0;m<node.methods.size();m++) {
                    var method=node.methods.get(m);
                    if(method.desc!=='('+page+')V')continue;
                    var extra=new InsnList();extra.add(new VarInsnNode(Opcodes.ALOAD,0));
                    extra.add(new FieldInsnNode(Opcodes.GETFIELD,node.name,field,level));extra.add(new VarInsnNode(Opcodes.ALOAD,1));
                    extra.add(call('objectSave','('+level+page+')V'));method.instructions.insert(extra);count++;
                }
                if(count!==1)throw new Error('Epoch Nexus: native entity storage hook count '+count);
                return node;
            }
        },
        'apply_authority_before_chunk_activation': {
            target: target('net.minecraft.world.level.chunk.storage.ChunkSerializer', 'm_188230_', '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/ai/village/poi/PoiManager;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;'),
            transformer: function(method) { var entry = new InsnList();
                entry.add(new VarInsnNode(Opcodes.ALOAD,0)); entry.add(new VarInsnNode(Opcodes.ALOAD,2)); entry.add(new VarInsnNode(Opcodes.ALOAD,3));
                entry.add(call('objectTags','(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)V'));
                method.instructions.insert(entry); return afterReturns(method, function() {
                var list = new InsnList();
                list.add(new VarInsnNode(Opcodes.ALOAD, 0)); list.add(new VarInsnNode(Opcodes.ALOAD, 2)); list.add(new VarInsnNode(Opcodes.ALOAD, 3));
                list.add(call('decoded', '(Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;'));
                return list;
            }); }
        },
        'persist_projection_with_native_chunk': {
            target: target('net.minecraft.world.level.chunk.storage.ChunkSerializer', 'm_63454_', '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;'),
            transformer: function(method) { return afterReturns(method, function() {
                var list = new InsnList(); list.add(new VarInsnNode(Opcodes.ALOAD, 0)); list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                list.add(call('encoded', '(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;'));
                return list;
            }); }
        },
        'reject_regeneration_after_authority_failure': {
            target: target('net.minecraft.server.level.ChunkMap', 'm_214901_', '(Ljava/lang/Throwable;Lnet/minecraft/world/level/ChunkPos;)Lcom/mojang/datafixers/util/Either;'),
            transformer: function(method) {
                var list = new InsnList(); list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                list.add(call('rejectFallback', '(Ljava/lang/Throwable;)V')); method.instructions.insert(list); return method;
            }
        },
        'filter_zone_block_entity_lookups': {
            target: target('net.minecraft.world.level.chunk.LevelChunk', 'm_5685_',
                '(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)Lnet/minecraft/world/level/block/entity/BlockEntity;'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 2));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canReadTile',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)Z', false));
                return fenceZoneAction(method, gate, new InsnNode(Opcodes.ACONST_NULL), Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeTileLookupFence;');
            }
        },
        'filter_zone_block_entity_ticks': {
            target: target('net.minecraft.world.level.chunk.LevelChunk', 'm_156410_', '(Lnet/minecraft/core/BlockPos;)Z'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canTickTile',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;)Z', false));
                return fenceZoneAction(method, gate, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeTileTickFence;');
            }
        },
        'filter_zone_container_lookup': {
            target: target('net.minecraft.world.level.block.entity.HopperBlockEntity', 'm_59347_',
                '(Lnet/minecraft/world/level/Level;DDD)Lnet/minecraft/world/Container;'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.DLOAD, 1));
                gate.add(new VarInsnNode(Opcodes.DLOAD, 3));
                gate.add(new VarInsnNode(Opcodes.DLOAD, 5));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canReadContainer',
                    '(Lnet/minecraft/world/level/Level;DDD)Z', false));
                method.maxStack = Math.max(method.maxStack, 7);
                return fenceZoneAction(method, gate, new InsnNode(Opcodes.ACONST_NULL), Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeContainerLookupFence;');
            }
        },
        'track_direct_block_mutations': {
            target: target('net.minecraft.world.level.chunk.LevelChunk', 'm_6978_', '(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;'),
            transformer: function(method) {
                afterReturns(method, function() {
                    var list = new InsnList();
                    list.add(new VarInsnNode(Opcodes.ALOAD,0)); list.add(new VarInsnNode(Opcodes.ALOAD,1)); list.add(new VarInsnNode(Opcodes.ALOAD,2));
                    list.add(call('blockChanged','(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/level/block/state/BlockState;')); return list;
                });
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canMutate',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;)Z', false));
                return fenceZoneAction(method, gate, new InsnNode(Opcodes.ACONST_NULL), Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeMutationFence;');
            }
        },
        'track_native_chunk_dirtiness': {
            target: target('net.minecraft.world.level.chunk.ChunkAccess', 'm_8092_', '(Z)V'),
            transformer: function(method) {
                var list = new InsnList(); list.add(new VarInsnNode(Opcodes.ALOAD, 0)); list.add(new VarInsnNode(Opcodes.ILOAD, 1));
                list.add(call('dirty', '(Lnet/minecraft/world/level/chunk/ChunkAccess;Z)V'));
                method.instructions.insert(list); return method;
            }
        }
    };
}
