// Interface method overwrites run after a coremod. Inject into the final bodies.
lightMixin = true;
function platformHooks() {
    generationHooks('readLevelDataTagFixed', '(Ljava/nio/file/Path;Lcom/mojang/datafixers/DataFixer;)Lcom/mojang/serialization/Dynamic;', 0);
    return {
        'fence_chat_command_task': commandTask('handleChatCommand', 'ServerboundChatCommandPacket'),
        'fence_signed_command_task': commandTask('handleSignedChatCommand', 'ServerboundChatCommandSignedPacket'),
        'capture_zone_particle_batch': {
            // Capture the final arguments after renderer extensions have adjusted the draw mode.
            // Leave both VertexBuffer.draw and the native indexed draw intact.
            target: target('com.mojang.blaze3d.systems.RenderSystem', 'drawElements', '(III)V'),
            transformer: function(method) {
                var site = null;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKESTATIC || i.owner !== 'com/mojang/blaze3d/platform/GlStateManager'
                        || i.name !== '_drawElements' || i.desc !== '(IIIJ)V') continue;
                    if (site !== null) throw new Error('Epoch Nexus: ambiguous particle batch draw');
                    site = i;
                }
                if (site === null) throw new Error('Epoch Nexus: missing particle batch draw');
                var capture = new InsnList();
                for (var slot = 0; slot < 3; slot++) capture.add(new VarInsnNode(Opcodes.ILOAD, slot));
                capture.add(new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'captureElements', '(III)V', false));
                method.instructions.insertBefore(site, capture);
                method.maxStack = Math.max(method.maxStack, 8);
                return method;
            }
        },
        'track_projection_storage': {
            target: target('net.minecraft.client.gui.screens.worldselection.WorldOpenFlows', 'createWorldAccess',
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
            target: target('net.minecraft.client.Minecraft', 'doWorldLoad',
                '(Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lnet/minecraft/server/packs/repository/PackRepository;Lnet/minecraft/server/WorldStem;Z)V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 1));
                check.add(new VarInsnNode(Opcodes.ALOAD, 3));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeStorage', 'start',
                    '(Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lnet/minecraft/server/WorldStem;)Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'load_authority_before_generation': {
            target: target('net.minecraft.server.level.ChunkMap', 'scheduleChunkLoad', '(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;'),
            transformer: function(method) { return loadChunk(method, 'readChunk', 'level'); }
        },
        'record_explicit_biome_edits': {
            target: {type:'CLASS', 'name':'net.minecraft.server.commands.FillBiomeCommand'},
            transformer: recordBiomeEdits
        },
        'reject_regeneration_after_authority_failure': {
            target: target('net.minecraft.server.level.ChunkMap', 'handleChunkLoadFailure', '(Ljava/lang/Throwable;Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/world/level/chunk/ChunkAccess;'),
            transformer: function(method) { return generationFailure(method,'level'); }
        }
    };
}

function commandTask(name, packet) {
    var owner = 'net/minecraft/server/network/ServerGamePacketListenerImpl';
    return {
        target: target('net.minecraft.server.network.ServerGamePacketListenerImpl', name,
            '(Lnet/minecraft/network/protocol/game/' + packet + ';)V'),
        transformer: function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, owner, null, 'tryHandleChat', '(Ljava/lang/String;Ljava/lang/Runnable;)V');
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', 'guardCommand',
                '(Ljava/lang/Runnable;Lnet/minecraft/network/protocol/Packet;L' + owner + ';)Ljava/lang/Runnable;', false));
            method.instructions.insertBefore(site, code);
            method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$PacketFence;', true).visitEnd();
            method.maxStack = Math.max(method.maxStack, 5);
            return method;
        }
    };
}

// Keep the actual invocation sites in Minecraft.runTick. Other render pipelines
// use them as injection points and expect a balanced frame even for a held swap.
function nativeFrameCall(method, site, api) {
    var LabelNode = Java.type('org.objectweb.asm.tree.LabelNode');
    var JumpInsnNode = Java.type('org.objectweb.asm.tree.JumpInsnNode');
    var TryCatchBlockNode = Java.type('org.objectweb.asm.tree.TryCatchBlockNode');
    function invoke(name, desc) { return new MethodInsnNode(Opcodes.INVOKESTATIC, api, name, desc, false); }
    var before = new InsnList(), after = new InsnList();
    var draw = new LabelNode(), done = new LabelNode();
    if (site.name === 'bindWrite') {
        before.add(invoke('prepareFrame', '()V'));
    } else if (site.name === 'render') {
        // Only the level argument changes. Keep the original renderer and DeltaTracker.
        before.add(invoke('beginRender', '(Z)I'));
        before.add(new InsnNode(Opcodes.DUP));
        before.add(new JumpInsnNode(Opcodes.IFGE, draw));
        before.add(new InsnNode(Opcodes.POP));
        before.add(new InsnNode(Opcodes.POP2));
        before.add(new JumpInsnNode(Opcodes.GOTO, done));
        before.add(draw);
        var end = new LabelNode(), failed = new LabelNode();
        after.add(end);
        after.add(new JumpInsnNode(Opcodes.GOTO, done));
        after.add(failed);
        after.add(invoke('endRender', '()V'));
        after.add(new InsnNode(Opcodes.ATHROW));
        after.add(done);
        after.add(invoke('endRender', '()V'));
        method.tryCatchBlocks.add(0, new TryCatchBlockNode(draw, end, failed, null));
    } else if (site.name === 'updateDisplay') {
        before.add(new InsnNode(Opcodes.DUP));
        before.add(invoke('scheduleSwap', '()V'));
        after.add(invoke('afterSwap', '(Lcom/mojang/blaze3d/platform/Window;)V'));
    } else {
        if (site.name === 'blitToScreen') {
            before.add(new InsnNode(Opcodes.DUP2));
            before.add(invoke('prepareBlit', '(II)Z'));
            before.add(new JumpInsnNode(Opcodes.IFNE, draw));
            before.add(new InsnNode(Opcodes.POP2));
        } else if (site.name === 'limitDisplayFPS') {
            before.add(invoke('shouldLimit', '()Z'));
            before.add(new JumpInsnNode(Opcodes.IFNE, draw));
        } else throw new Error('Epoch Nexus: unknown frame call ' + site.name);
        before.add(new InsnNode(Opcodes.POP));
        before.add(new JumpInsnNode(Opcodes.GOTO, done));
        before.add(draw);
        after.add(done);
    }
    method.instructions.insertBefore(site, before);
    method.instructions.insert(site, after);
    method.maxStack = Math.max(method.maxStack, 5);
}

function sectionHooks(hooks) {
    // BroadcastFeedbackMixin runs on the final broadcast body, including whole-method replacements.
    delete hooks.zone_feedback_recipients;
    hooks.hold_zone_display = {
        target: target('com.mojang.blaze3d.platform.Window', 'updateDisplay', '()V'),
        transformer: function(method) {
            var gate = new InsnList();
            gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneFramePresenter',
                'allowWindowUpdate', '()Z', false));
            return fenceZoneAction(method, gate, null, Opcodes.RETURN, null);
        }
    };
    // Spawn tickets are now issued by ServerLevel, and the game rule controls the wait threshold.
    hooks.limit_zone_spawn_preload.transformer = function(method) {
        var api = 'com/nobodiiiii/nexus/ModernPlatform', ticket = null, comparison = null;
        for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.owner === 'net/minecraft/server/level/ServerLevel' && i.name === 'setDefaultSpawnPos'
                    && i.desc === '(Lnet/minecraft/core/BlockPos;F)V') {
                if (ticket !== null) throw new Error('Epoch Nexus: ambiguous spawn ticket');
                ticket = i;
            }
            if (i.owner !== 'net/minecraft/server/level/ServerChunkCache' || i.name !== 'getTickingGenerated'
                    || i.desc !== '()I') continue;
            var count = i.getNext();
            while (count !== null && count.getOpcode() < 0) count = count.getNext();
            if (count === null || count.getOpcode() !== Opcodes.ILOAD || comparison !== null)
                throw new Error('Epoch Nexus: ambiguous spawn radius');
            comparison = count.getNext();
            while (comparison !== null && comparison.getOpcode() < 0) comparison = comparison.getNext();
        }
        if (!ticket || !comparison || comparison.getOpcode() !== Opcodes.IF_ICMPGE) {
            ASMAPI.log('WARN', 'Epoch Nexus: spawn wait loop modified by another mod; skipping spawn preload limit');
            return method;
        }
        method.instructions.set(ticket, new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'prepareSpawn',
            '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;F)V', false));
        method.instructions.insertBefore(comparison, new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.insertBefore(comparison, new MethodInsnNode(Opcodes.INVOKESTATIC, api,
            'spawnReady', '(IILnet/minecraft/server/MinecraftServer;)Z', false));
        comparison.setOpcode(Opcodes.IFNE);
        method.maxStack = Math.max(3, method.maxStack);
        return method;
    };
    // NeoForge resolves the provider by position before consulting a block entity.
    // Gate both the short and state-supplied overloads at their single common lookup.
    hooks.terrain_capability = {
        target: target('net.neoforged.neoforge.capabilities.BlockCapability', 'getCapability',
            '(' + worldType + viewPos + stateType + blockEntity + obj + ')' + obj),
        transformer: function(method) {
            var api = 'com/nobodiiiii/nexus/ModernPlatform';
            var gate = new InsnList();
            gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
            gate.add(new VarInsnNode(Opcodes.ALOAD, 2));
            gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'nativeCapability', '(' + worldType + viewPos + ')Z', false));
            var remote = new InsnList();
            remote.add(new VarInsnNode(Opcodes.ALOAD, 0));
            remote.add(new VarInsnNode(Opcodes.ALOAD, 1));
            remote.add(new VarInsnNode(Opcodes.ALOAD, 2));
            remote.add(new VarInsnNode(Opcodes.ALOAD, 5));
            remote.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'remoteCapability',
                '(' + obj + worldType + viewPos + obj + ')' + obj, false));
            return fenceZoneAction(method, gate, remote, Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ModernPlatform$CapabilityFence;');
        }
    };
    hooks.partition_zone_particle_render = {
        target: target('net.minecraft.client.particle.ParticleEngine', 'render',
            '(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V'),
        transformer: function(method) {
            var render = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/particle/Particle', null,
                'render', '(Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/client/Camera;F)V');
            var upload = uniqueCall(method, Opcodes.INVOKESTATIC, 'com/mojang/blaze3d/vertex/BufferUploader', null,
                'drawWithShader', '(Lcom/mojang/blaze3d/vertex/MeshData;)V');
            var args = method.maxLocals, depth = args + 3;
            method.maxLocals = depth + 1;
            function restore(after) {
                after.add(new VarInsnNode(Opcodes.ILOAD, depth));
                after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'end', '(I)V', false));
            }
            var before = new InsnList(), allowed = new LabelNode(), done = new LabelNode();
            before.add(new VarInsnNode(Opcodes.FSTORE, args+2));
            before.add(new VarInsnNode(Opcodes.ASTORE, args+1));
            before.add(new VarInsnNode(Opcodes.ASTORE, args));
            before.add(new InsnNode(Opcodes.DUP));
            before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'begin', '(Lnet/minecraft/client/particle/Particle;)I', false));
            before.add(new InsnNode(Opcodes.DUP));
            before.add(new VarInsnNode(Opcodes.ISTORE, depth));
            before.add(new JumpInsnNode(Opcodes.IFGE, allowed));
            before.add(new InsnNode(Opcodes.POP));
            before.add(new JumpInsnNode(Opcodes.GOTO, done));
            before.add(allowed);
            before.add(new VarInsnNode(Opcodes.ALOAD, args));
            before.add(new VarInsnNode(Opcodes.ALOAD, args+1));
            before.add(new VarInsnNode(Opcodes.FLOAD, args+2));
            protectCall(method, render, before, restore, done);
            var batch = new InsnList();
            batch.add(new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'beginBatch', '()I', false));
            batch.add(new VarInsnNode(Opcodes.ISTORE, depth));
            protectCall(method, upload, batch, restore);
            return method;
        }
    };
    hooks.share_zone_world_projection = {
        target: target('net.minecraft.client.renderer.GameRenderer', 'renderLevel', '(' + timerType + ')V'),
        transformer: function(method) {
            var matrix = 'Lorg/joml/Matrix4f;', view = 'com/nobodiiiii/nexus/ZoneNativeCamera';
            var camera = 'net/minecraft/client/Camera', renderer = 'net/minecraft/client/renderer/GameRenderer';
            var cameraType = 'L' + camera + ';';
            var setup = uniqueCall(method, Opcodes.INVOKEVIRTUAL, camera, null, 'setup',
                '(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/world/entity/Entity;ZZF)V');
            var fov = uniqueCall(method, Opcodes.INVOKEVIRTUAL, renderer, null, 'getFov', '(' + cameraType + 'FZ)D');
            var projection = uniqueCall(method, Opcodes.INVOKEVIRTUAL, renderer, null, 'resetProjectionMatrix', '(' + matrix + ')V');
            var cull = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/renderer/LevelRenderer', null,
                'prepareCullFrustum', '(Lnet/minecraft/world/phys/Vec3;' + matrix + matrix + ')V');
            var local = prevCode(projection), insns = method.instructions;
            if (local === null || local.getOpcode() !== Opcodes.ALOAD || insns.indexOf(setup) >= insns.indexOf(fov)
                    || insns.indexOf(fov) >= insns.indexOf(projection) || insns.indexOf(projection) >= insns.indexOf(cull))
                throw new Error('Epoch Nexus: invalid camera setup, FOV, projection or culling order');
            function mainCamera() {
                var list = new InsnList();
                list.add(new VarInsnNode(Opcodes.ALOAD, 0));
                list.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, renderer, 'getMainCamera', '()' + cameraType, false));
                return list;
            }
            var pose = mainCamera();
            pose.add(new MethodInsnNode(Opcodes.INVOKESTATIC, view, 'afterSetup', '(' + cameraType + ')V', false));
            var sample = mainCamera();
            sample.add(new VarInsnNode(Opcodes.ALOAD, 0));
            sample.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, renderer, 'getDepthFar', '()F', false));
            sample.add(new MethodInsnNode(Opcodes.INVOKESTATIC, view, 'afterFov', '(D' + cameraType + 'F)D', false));
            var align = new InsnList();
            align.add(new InsnNode(Opcodes.DUP2));
            align.add(new VarInsnNode(Opcodes.ALOAD, local.var));
            align.add(new MethodInsnNode(Opcodes.INVOKESTATIC, view, 'align', '(' + matrix + matrix + matrix + ')V', false));
            insns.insert(setup, pose);
            insns.insert(fov, sample);
            insns.insertBefore(projection, new MethodInsnNode(Opcodes.INVOKESTATIC, view, 'projection', '(' + matrix + ')' + matrix, false));
            insns.insertBefore(cull, align);
            method.maxStack = Math.max(7, method.maxStack + 3);
            return method;
        }
    };
    // BlockState.isPathfindable no longer receives a position. Keep it at the native call site.
    hooks.terrain_motion = {
        target: target('net.minecraft.world.level.pathfinder.WalkNodeEvaluator', 'getPathTypeFromState',
            '(' + reader + viewPos + ')Lnet/minecraft/world/level/pathfinder/PathType;'),
        transformer: function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/block/state/BlockState',
                null, 'isPathfindable', '('+motion+')Z');
            method.instructions.insertBefore(site, new VarInsnNode(Opcodes.ALOAD, 0));
            method.instructions.insertBefore(site, new VarInsnNode(Opcodes.ALOAD, 1));
            method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ModernPlatform', 'walkable',
                '(' + stateType + motion + reader + viewPos + ')Z', false));
            method.maxStack = Math.max(4, method.maxStack);
            return method;
        }
    };
    hooks.actor_absorption = {
        target: target('net.minecraft.world.entity.LivingEntity', 'setAbsorptionAmount', '(F)V'),
        transformer: function(method) {
            var resume = new LabelNode(), code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new VarInsnNode(Opcodes.FLOAD, 1));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ModernPlatform',
                'setReferenceAbsorption', '(Lnet/minecraft/world/entity/LivingEntity;F)Z', false));
            code.add(new JumpInsnNode(Opcodes.IFEQ, resume));
            code.add(new InsnNode(Opcodes.RETURN));
            code.add(resume);
            if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(code);
            method.maxStack = Math.max(2, method.maxStack);
            return method;
        }
    };
    hooks.actor_companion_cure_key = {
        target: target('net.minecraft.world.entity.LivingEntity', 'removeEffectsCuredBy',
            '(Lnet/neoforged/neoforge/common/EffectCure;)Z'),
        transformer: function(method) {
            var count = 0;
            for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                if (n.getOpcode() !== Opcodes.IRETURN) continue;
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ModernPlatform', 'afterCureKey',
                    '(ZLnet/minecraft/world/entity/LivingEntity;Lnet/neoforged/neoforge/common/EffectCure;)Z', false));
                method.instructions.insertBefore(n, code);
                count++;
            }
            if (count === 0) throw new Error('Epoch Nexus: missing LivingEntity.removeEffectsCuredBy return');
            method.maxStack = Math.max(method.maxStack, 4);
            return method;
        }
    };
}
