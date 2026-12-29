var nettyListener='Lio/netty/util/concurrent/GenericFutureListener;';
var collisionResult='Lnet/minecraft/world/phys/shapes/VoxelShape;';
var sectionUpdateFlag='Z';

function broadcastLight(method) {
    // ChunkHolder already sends to every watcher on a native bulk resend. Retain that
    // choice and widen the light packet only when foreign optics require it.
    var init=uniqueCall(method,Opcodes.INVOKESPECIAL,
        'net/minecraft/network/protocol/game/ClientboundLightUpdatePacket',null,'<init>',
        '(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;Z)V');
    var site=nextCode(init);
    while (site!==null && (site.getOpcode()<Opcodes.INVOKEVIRTUAL || site.getOpcode()>Opcodes.INVOKEDYNAMIC))
        site=nextCode(site);
    if (site===null || site.getOpcode()!==Opcodes.INVOKEVIRTUAL || site.owner!=='net/minecraft/server/level/ChunkHolder'
            || (site.name!=='broadcast' && site.name!==ASMAPI.mapMethod('m_140063_'))
            || site.desc!=='(Lnet/minecraft/network/protocol/Packet;Z)V')
        throw new Error('Missing native light packet broadcast');
    var code=new InsnList();
    code.add(new VarInsnNode(Opcodes.ALOAD,1));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/ZoneTicketManager','borderOnlyLight',
        '(Lnet/minecraft/world/level/chunk/LevelChunk;)Z',false));
    code.add(new InsnNode(Opcodes.IAND));
    method.instructions.insertBefore(site,code);
    method.maxStack=Math.max(method.maxStack,4);
}

function packetWrite(execute) {
    // This version also enqueues a no-packet task for protocol changes.
    var task=prevCode(execute);
    return task && task.getOpcode()===Opcodes.INVOKEDYNAMIC &&
        task.desc.indexOf('(Lnet/minecraft/network/Connection;Lnet/minecraft/network/protocol/Packet;')===0;
}

function directUseTarget() {
    return target('net.minecraft.client.multiplayer.MultiPlayerGameMode','m_105262_',
        '(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;');
}

function directAir(method) {
    return uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/multiplayer/MultiPlayerGameMode',
        'm_105235_', 'useItem', '(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;');
}

// Both use methods send the packet before running the client item stage.
function directPrediction(node) {
    var block=null, air=null;
    for (var k=0;k<node.methods.size();k++) {
        var m=node.methods.get(k);
        if ((m.name==='useItemOn' || m.name===ASMAPI.mapMethod('m_105262_')) &&
                m.desc==='(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;') block=m;
        if ((m.name==='useItem' || m.name===ASMAPI.mapMethod('m_105235_')) &&
                m.desc==='(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;') air=m;
    }
    if (!block || !air) throw new Error('Missing direct client item dispatch');
    clientPrediction(block,true,1,3,4);
    clientPrediction(air,false,1,3);
    return node;
}

function movingSpace(method) {
    var owner='net/minecraft/world/entity/Entity', space='com/nobodiiiii/nexus/SpaceMoves';
    var vec='Lnet/minecraft/world/phys/Vec3;', actor='L'+owner+';';
    var move=uniqueCall(method,Opcodes.INVOKEVIRTUAL,owner,'m_20272_','collide','('+vec+')'+vec);
    var code=new InsnList();
    code.add(new VarInsnNode(Opcodes.ALOAD,0));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,space,'motion','('+vec+actor+')'+vec,false));
    code.add(new InsnNode(Opcodes.DUP));
    code.add(new VarInsnNode(Opcodes.ASTORE,2));
    method.instructions.insertBefore(move,code);
    var count=0;
    for (var n=move.getNext();n!==null;n=n.getNext()) {
        if (n.getOpcode()!==Opcodes.PUTFIELD || n.owner!==owner || n.desc!=='Z'
            || (n.name!=='onGround' && n.name!=='f_19861_')) continue;
        method.instructions.insertBefore(n,new VarInsnNode(Opcodes.ALOAD,0));
        method.instructions.insertBefore(n,new MethodInsnNode(Opcodes.INVOKESTATIC,space,'contact','(Z'+actor+')Z',false));
        count++;
    }
    if (count!==1) throw new Error('Missing native contact update');
    method.maxStack++;
}

// The six per-neighbour updates are inline, before NeighborUpdater was introduced.
function inlineNeighborShape() {
    var access='Lnet/minecraft/world/level/LevelAccessor;', dir='Lnet/minecraft/core/Direction;';
    return {
        target:target('net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase','m_60705_','('+access+viewPos+'II)V'),
        transformer:function(method) {
            var shape=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/level/block/state/BlockState',
                'm_60728_','updateShape','('+dir+stateType+access+viewPos+viewPos+')'+stateType);
            var apply=uniqueCall(method,Opcodes.INVOKESTATIC,'net/minecraft/world/level/block/Block',
                'm_49908_','updateOrDestroy','('+stateType+stateType+access+viewPos+'II)V');
            var origin=prevCode(shape), pos=prevCode(origin), world=prevCode(pos), source=prevCode(world);
            var self=prevCode(source), opposite=prevCode(self), direction=prevCode(opposite), state=prevCode(direction);
            if (state.getOpcode()!==Opcodes.ALOAD || direction.getOpcode()!==Opcodes.ALOAD ||
                opposite.getOpcode()!==Opcodes.INVOKEVIRTUAL || opposite.desc!=='()'+dir ||
                self.getOpcode()!==Opcodes.ALOAD || source.getOpcode()!==Opcodes.INVOKEVIRTUAL || source.desc!=='()'+stateType ||
                world.getOpcode()!==Opcodes.ALOAD || pos.getOpcode()!==Opcodes.ALOAD || origin.getOpcode()!==Opcodes.ALOAD ||
                prevCode(apply).getOpcode()!==Opcodes.ILOAD || prevCode(prevCode(apply)).getOpcode()!==Opcodes.ILOAD)
                throw new Error('Missing inline shape arguments');
            var code=new InsnList(), done=new LabelNode();
            code.add(world.clone(null));
            code.add(direction.clone(null));
            code.add(opposite.clone(null));
            code.add(self.clone(null));
            code.add(source.clone(null));
            code.add(pos.clone(null));
            code.add(origin.clone(null));
            code.add(prevCode(prevCode(apply)).clone(null));
            code.add(prevCode(apply).clone(null));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'neighborShape','('+access+dir+stateType+viewPos+viewPos+'II)Z',false));
            code.add(new JumpInsnNode(Opcodes.IFEQ,done));
            method.instructions.insertBefore(state,code);
            method.instructions.insert(apply,done);
            method.maxStack=Math.max(method.maxStack,7);
            return method;
        }
    };
}

var layerLightOwner='net.minecraft.world.level.lighting.LayerLightEngine';
var layerCheck='m_142202_';
var layerShape='m_75678_', layerInto='m_75667_', layerSource='f_75630_', layerInit='m_9353_';
function layerLightHooks(hooks) {
    hooks.optics_light_opacity={
        target:target(layerLightOwner,'m_75664_','(JLorg/apache/commons/lang3/mutable/MutableInt;)'+stateType),
        transformer:function(method) {
            // Keep the missing-chunk and graph-source branches, including the zero opacity of air.
            var site=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/level/block/state/BlockState',
                'm_60739_','getLightBlock','('+reader+viewPos+')I');
            method.instructions.set(site,new MethodInsnNode(Opcodes.INVOKESTATIC,optics,'lightBlock',
                '('+stateType+reader+viewPos+')I',false));
            return method;
        }
    };
    hooks.optics_block_light_engine={
        target:target('net.minecraft.world.level.lighting.BlockLightEngine','m_75508_','(J)I'),
        transformer:function(method) {
            var site=uniqueCall(method,Opcodes.INVOKEINTERFACE,'net/minecraft/world/level/BlockGetter',
                'm_7146_','getLightEmission','('+viewPos+')I');
            method.instructions.set(site,new MethodInsnNode(Opcodes.INVOKESTATIC,optics,'emission',
                '('+reader+viewPos+')I',false));
            return method;
        }
    };
}

function particleBatch(method) {
    var nativeDraw = ASMAPI.mapMethod('m_157053_');
    for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
        if (i.getOpcode() === Opcodes.INVOKESTATIC && i.owner === 'com/mojang/blaze3d/platform/GlStateManager'
            && (i.name === nativeDraw || i.name === '_drawElements') && i.desc === '(IIIJ)V') {
            method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, particleHook, 'indexed', i.desc, false));
            return method;
        }
    }
    ASMAPI.log('WARN', 'Epoch Nexus: native particle batch draw unavailable');
    return method;
}

// Forge 40 has no AFTER_ENTITIES stage. Use the native transition to the
// block-entity pass and the very same frustum the vanilla loop tests.
function spaceBlockEntities(method) {
    var entry=null, eye=null;
    for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
        if (i.getOpcode()===Opcodes.LDC && i.cst==='blockentities') {
            if (entry!==null) throw new Error('Epoch Nexus: ambiguous block-entity pass');
            entry=nextCode(i);
        }
        if (!entry || i.getOpcode()!==Opcodes.INVOKEVIRTUAL || i.owner!=='net/minecraft/client/renderer/culling/Frustum'
                || i.desc!=='(Lnet/minecraft/world/phys/AABB;)Z') continue;
        var box=prevCode(i);
        if (box.getOpcode()!==Opcodes.INVOKEVIRTUAL || box.owner!=='net/minecraft/world/level/block/entity/BlockEntity'
                || box.name!=='getRenderBoundingBox') continue;
        eye=prevCode(prevCode(box));
        break;
    }
    if (!entry || entry.getOpcode()!==Opcodes.INVOKEINTERFACE || entry.owner!=='net/minecraft/util/profiling/ProfilerFiller'
            || entry.desc!=='(Ljava/lang/String;)V' || !eye || eye.getOpcode()!==Opcodes.ALOAD)
        throw new Error('Epoch Nexus: missing native block-entity pass or frustum');
    var code=new InsnList();
    code.add(new VarInsnNode(Opcodes.ALOAD,1));
    code.add(new VarInsnNode(Opcodes.FLOAD,2));
    code.add(new VarInsnNode(Opcodes.ALOAD,6));
    code.add(eye.clone(null));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceClient','render',
        '(Lcom/mojang/blaze3d/vertex/PoseStack;FLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;)V',false));
    method.instructions.insert(entry,code);
    method.maxStack=Math.max(4,method.maxStack);
}

function platformHooks() {
    generationHooks('m_211741_', '(Lcom/mojang/serialization/DynamicOps;Lnet/minecraft/world/level/DataPackConfig;'
        + 'Lcom/mojang/serialization/Lifecycle;Ljava/io/File;Lcom/mojang/datafixers/DataFixer;)Lnet/minecraft/world/level/storage/PrimaryLevelData;',3,true);
    var space='com/nobodiiiii/nexus/SpaceMoves', vec='Lnet/minecraft/world/phys/Vec3;';
    return {
        // Forge's BlockEntity.setChanged uses this entry directly to avoid duplicate neighbour notifications.
        'forge_tile_changed':{
            target:target('net.minecraft.world.level.Level','blockEntityChangedWithoutNeighborUpdates','('+viewPos+')V'),
            transformer:hooks.terrain_tile_changed.transformer
        },
        // Both block and light packets pass through this single native helper.
        'space_chunk_viewers':{
            target:target('net.minecraft.server.level.ChunkHolder','m_140063_','(Lnet/minecraft/network/protocol/Packet;Z)V'),
            transformer:function(method) {
                var site=uniqueCall(method,Opcodes.INVOKEINTERFACE,'net/minecraft/server/level/ChunkHolder$PlayerProvider',
                    'm_183262_','getPlayers','(Lnet/minecraft/world/level/ChunkPos;Z)Ljava/util/List;');
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceTracking','viewers',
                    '(Ljava/util/List;Lnet/minecraft/server/level/ChunkHolder;)Ljava/util/List;',false));
                method.instructions.insert(site,code);
                method.maxStack++;
                return method;
            }
        },
        'inventory_effect_offset':{
            target:target('net.minecraft.client.gui.screens.inventory.EffectRenderingInventoryScreen','m_194014_',
                '(Lcom/mojang/blaze3d/vertex/PoseStack;II)V'),
            transformer:function(method) {
                var site=null;
                for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                    if (i.getOpcode()!==Opcodes.ISTORE || i.var!==4) continue;
                    if (site || prevCode(i).getOpcode()!==Opcodes.IADD || prevCode(prevCode(i)).getOpcode()!==Opcodes.ICONST_2)
                        throw new Error('Epoch Nexus: unexpected native inventory effect offset');
                    site=i;
                }
                if (!site) throw new Error('Epoch Nexus: missing inventory effect offset');
                method.instructions.insertBefore(site,new VarInsnNode(Opcodes.ALOAD,0));
                method.instructions.insertBefore(site,new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/InventoryTabButton','effectsLeft','(ILnet/minecraft/client/gui/screens/Screen;)I',false));
                method.maxStack=Math.max(2,method.maxStack);
                return method;
            }
        },
        'space_block_reach':{
            target:target('net.minecraftforge.common.extensions.IForgePlayer','canInteractWith','(Lnet/minecraft/core/BlockPos;D)Z'),
            transformer:function(method) {
                var site=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/phys/Vec3','m_82531_','distanceToSqr','(DDD)D');
                method.instructions.insertBefore(site,new VarInsnNode(Opcodes.ALOAD,0));
                method.instructions.set(site,new MethodInsnNode(Opcodes.INVOKESTATIC,space,'reachDistance',
                    '('+vec+'DDDLjava/lang/Object;)D',false));
                method.maxStack++;
                return method;
            }
        },
        'fence_chat_dispatch': {
            target:target('net.minecraft.server.network.ServerGamePacketListenerImpl','m_7388_',
                '(Lnet/minecraft/network/protocol/game/ServerboundChatPacket;)V'),
            transformer:function(method) {
                // Commands are dispatched via PacketUtils, already covered by fence_queued_zone_packets.
                uniqueCall(method,Opcodes.INVOKESTATIC,'net/minecraft/network/protocol/PacketUtils',
                    'm_131359_','ensureRunningOnSameThread','(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V');
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$PacketFence;',true).visitEnd();
                return method;
            }
        },
        'check_native_world_selection': {
            target: target('net.minecraft.client.Minecraft', 'm_91200_', '(Ljava/lang/String;)V'),
            transformer: function(method) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 1));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeStorage',
                    'select', '(Ljava/lang/String;)Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'capture_zone_particle_batch': {
            target: target('com.mojang.blaze3d.vertex.BufferUploader', 'm_166838_',
                '(Ljava/nio/ByteBuffer;Lcom/mojang/blaze3d/vertex/VertexFormat$Mode;Lcom/mojang/blaze3d/vertex/VertexFormat;ILcom/mojang/blaze3d/vertex/VertexFormat$IndexType;IZ)V'),
            transformer: function(method) { return particleBatch(method); }
        },
        'capture_zone_particle_immediate_batch': {
            target: target('com.mojang.blaze3d.vertex.BufferUploader', 'm_166847_', '(Lcom/mojang/blaze3d/vertex/BufferBuilder;)V'),
            transformer: function(method) { return particleBatch(method); }
        },
        'load_authority_before_generation': {
            target: target('net.minecraft.server.level.ChunkMap', 'm_203107_', '(Lnet/minecraft/world/level/ChunkPos;)Lcom/mojang/datafixers/util/Either;'),
            transformer: function(method) {
                var count = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if ((i.getOpcode() === Opcodes.INVOKEVIRTUAL || i.getOpcode() === Opcodes.INVOKESPECIAL) && i.name === ASMAPI.mapMethod('m_140427_')) {
                        var list = new InsnList();
                        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        list.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/server/level/ChunkMap', ASMAPI.mapField('f_140133_'), 'Lnet/minecraft/server/level/ServerLevel;'));
                        list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        list.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/server/level/ChunkMap', ASMAPI.mapField('f_140135_'), 'Lnet/minecraft/util/thread/BlockableEventLoop;'));
                        list.add(call('loadingSync', '(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/util/thread/BlockableEventLoop;)Lnet/minecraft/nbt/CompoundTag;'));
                        method.instructions.insert(i, list); count++;
                    }
                }
                if (count !== 1) throw new Error('Epoch Nexus: expected one native chunk read, found ' + count);
                // Vanilla catches Exception here and generates a replacement chunk. Authority failures
                // must leave the load failed instead of replacing previously committed terrain.
                var guarded = [], reported = false, standard = false;
                for (var n = 0; n < method.tryCatchBlocks.size(); n++) {
                    var block = method.tryCatchBlocks.get(n);
                    if (block.type === 'java/lang/Exception') standard = true;
                    else if (block.type === 'net/minecraft/ReportedException') reported = true;
                    else continue;
                    if (guarded.indexOf(block.handler)!==-1) continue;
                    guarded.push(block.handler);
                    var handler = block.handler.getNext();
                    while (handler !== null && handler.getOpcode() < 0) handler = handler.getNext();
                    if (handler === null || handler.getOpcode() !== Opcodes.ASTORE)
                        throw new Error('Epoch Nexus: unexpected native load exception handler');
                    var guard = new InsnList();
                    guard.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    guard.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/server/level/ChunkMap', ASMAPI.mapField('f_140133_'), 'Lnet/minecraft/server/level/ServerLevel;'));
                    guard.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    guard.add(new VarInsnNode(Opcodes.ALOAD, handler.var));
                    guard.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, 'rejectFallback',
                        '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Ljava/lang/Throwable;)V', false));
                    guard.add(new VarInsnNode(Opcodes.ALOAD, handler.var));
                    guard.add(call('rejectFallback', '(Ljava/lang/Throwable;)V'));
                    method.instructions.insert(handler, guard);
                }
                if (!standard || !reported) throw new Error('Epoch Nexus: native load exception handler missing');
                method.maxStack=Math.max(method.maxStack,4);
                method.visitAnnotation('L'+generation+'$ReadFailure;',true).visitEnd();
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeChunkLoad;', true).visitEnd();
                return method;
            }
        },
        // LivingEntity inherits this implementation in 1.18.2.
        'actor_companion_remove': {
            target:target('net.minecraft.world.entity.Entity','m_142687_','(Lnet/minecraft/world/entity/Entity$RemovalReason;)V'),
            transformer:function(method) {
                var site=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/entity/Entity',
                    'm_142467_','setRemoved','(Lnet/minecraft/world/entity/Entity$RemovalReason;)V');
                var code=new InsnList();
                code.add(new InsnNode(Opcodes.DUP2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/NativeEffectCallbacks','remove',
                    '(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity$RemovalReason;)V',false));
                method.instructions.insertBefore(site,code);
                method.maxStack+=2;
                return method;
            }
        }
    };
}
