// Combine the remote displacement with Entity's native static collision pass. Sable
// itself owns the corresponding dispatch on NeoForge.
function movingSpace(method) {
    var moves=0, contacts=0, owner='com/nobodiiiii/nexus/SpaceMoves';
    var vec='Lnet/minecraft/world/phys/Vec3;', entity='Lnet/minecraft/world/entity/Entity;';
    for (var op=method.instructions.getFirst(); op!==null; op=op.getNext()) {
        if (op.getOpcode()!==Opcodes.INVOKEVIRTUAL || op.owner!=='net/minecraft/world/entity/Entity') continue;
        var code=new InsnList();
        if ((op.name===ASMAPI.mapMethod('m_20272_') || op.name==='collide') && op.desc==='('+vec+')'+vec) {
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,owner,'motion','('+vec+entity+')'+vec,false));
            code.add(new InsnNode(Opcodes.DUP));
            code.add(new VarInsnNode(Opcodes.ASTORE,2));
            method.instructions.insertBefore(op,code);
            moves++;
        } else if ((op.name===ASMAPI.mapMethod('m_289603_') || op.name==='setOnGroundWithKnownMovement')
                && op.desc==='(Z'+vec+')V') {
            var movement=prevCode(op);
            if (movement===null || movement.getOpcode()!==Opcodes.ALOAD) throw new Error('Missing ground displacement');
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,owner,'contact','(Z'+entity+')Z',false));
            method.instructions.insertBefore(movement,code);
            contacts++;
        }
    }
    if (moves!==1 || contacts!==1) throw new Error('Unexpected space movement hooks '+moves+'/'+contacts);
    method.maxStack+=1;
}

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

// Forge's raw-attribute and effective-reach checks use the same native
// eye-to-center operation. Only the coordinate changes, never the range.
function spaceReach(name) {
    return {
        target:target('net.minecraftforge.common.extensions.IForgePlayer',name,'(Lnet/minecraft/core/BlockPos;D)Z'),
        transformer:function(method) {
            for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                if (i.getOpcode()!==Opcodes.INVOKESTATIC || i.owner!=='net/minecraft/world/phys/Vec3' ||
                        i.desc!=='(Lnet/minecraft/core/Vec3i;)Lnet/minecraft/world/phys/Vec3;') continue;
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceMoves','reachPoint',
                    '(Lnet/minecraft/world/phys/Vec3;Ljava/lang/Object;)Lnet/minecraft/world/phys/Vec3;',false));
                method.instructions.insert(i,code);
                method.maxStack++;
                return method;
            }
            throw new Error('Missing Forge reach point in '+name);
        }
    };
}

function spaceViewers(method,site) {
    var code=new InsnList();
    code.add(new VarInsnNode(Opcodes.ALOAD,1));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceTracking','viewers',
        '(Ljava/util/List;Lnet/minecraft/world/level/chunk/LevelChunk;)Ljava/util/List;',false));
    method.instructions.insert(site,code);
    method.maxStack++;
}

function platformHooks() {
    generationHooks('m_264027_', '(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/world/level/WorldDataConfiguration;'
        + 'Lnet/minecraft/core/Registry;Lcom/mojang/serialization/Lifecycle;Ljava/nio/file/Path;Lcom/mojang/datafixers/DataFixer;)Lcom/mojang/datafixers/util/Pair;', 4);
    return {
        'space_block_reach':spaceReach('canReach'),
        'space_block_reach_raw':spaceReach('canReachRaw'),
        'fence_chat_command_task': {
            target: target('net.minecraft.server.network.ServerGamePacketListenerImpl', 'm_214047_',
                '(Lnet/minecraft/network/protocol/game/ServerboundChatCommandPacket;)V'),
            transformer: function(method) {
                var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/server/MinecraftServer',
                    'm_18707_', 'submit', '(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;');
                var context = new InsnList();
                context.add(new VarInsnNode(Opcodes.ALOAD, 1));
                context.add(new VarInsnNode(Opcodes.ALOAD, 0));
                context.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', 'submitChatCommand',
                    '(Ljava/lang/Runnable;Lnet/minecraft/network/protocol/Packet;'
                    + 'Lnet/minecraft/server/network/ServerGamePacketListenerImpl;)Ljava/lang/Runnable;', false));
                method.instructions.insertBefore(site, context);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$PacketFence;', true).visitEnd();
                method.maxStack = Math.max(method.maxStack, 5);
                return method;
            }
        },
        'capture_zone_particle_batch': {
            target: target('com.mojang.blaze3d.vertex.VertexBuffer', 'm_166882_', '()V'),
            transformer: function(method) { return particleBatch(method); }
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
            transformer: function(method) { return loadChunk(method, 'm_214963_', 'f_140133_'); }
        },
        'record_explicit_biome_edits': {
            target: {type:'CLASS', 'name':'net.minecraft.server.commands.FillBiomeCommand'},
            transformer: recordBiomeEdits
        },
        'reject_regeneration_after_authority_failure': {
            target: target('net.minecraft.server.level.ChunkMap', 'm_214901_', '(Ljava/lang/Throwable;Lnet/minecraft/world/level/ChunkPos;)Lcom/mojang/datafixers/util/Either;'),
            transformer: function(method) { return generationFailure(method,'f_140133_'); }
        },
        'actor_companion_remove': {
            target: target('net.minecraft.world.entity.LivingEntity', 'm_142687_', '(Lnet/minecraft/world/entity/Entity$RemovalReason;)V'),
            transformer: function(method) {
                var site = uniqueCall(method, Opcodes.INVOKESPECIAL, 'net/minecraft/world/entity/Entity',
                    'm_142687_', 'remove', '(Lnet/minecraft/world/entity/Entity$RemovalReason;)V');
                var code = new InsnList();
                code.add(new InsnNode(Opcodes.DUP2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/NativeEffectCallbacks', 'remove',
                    '(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/Entity$RemovalReason;)V', false));
                method.instructions.insertBefore(site, code);
                method.maxStack += 2;
                return method;
            }
        }
    };
}
