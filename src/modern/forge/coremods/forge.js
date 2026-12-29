function spaceSupportTick(method) {
    var site=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/entity/Entity','m_8119_','tick','()V');
    var code=new InsnList();
    code.add(new VarInsnNode(Opcodes.ALOAD,1));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceMoves','supportTick',
        '(Lnet/minecraft/world/entity/Entity;)V',false));
    method.instructions.insert(site,code);
    method.maxStack=Math.max(1,method.maxStack);
    return method;
}

function spaceDistance(vector) {
    var param=vector ? 'Lnet/minecraft/world/phys/Vec3;' : 'DDD';
    return {
        target:target('net.minecraft.world.entity.Entity',vector ? 'm_20238_' : 'm_20275_','('+param+')D'),
        transformer:function(method) {
            var count=0;
            for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                if (i.getOpcode()!==Opcodes.DRETURN) continue;
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                if (vector) code.add(new VarInsnNode(Opcodes.ALOAD,1));
                else for (var k=1;k<7;k+=2) code.add(new VarInsnNode(Opcodes.DLOAD,k));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceMoves','distance',
                    '(DLnet/minecraft/world/entity/Entity;'+param+')D',false));
                method.instructions.insertBefore(i,code);
                count++;
            }
            if (!count) throw new Error('Missing entity distance return');
            method.maxStack+=7;
            return method;
        }
    };
}

function forgeHooks() {
    var vec='Lnet/minecraft/world/phys/Vec3;';
    var grid='com/nobodiiiii/nexus/SpaceClient', tracking='com/nobodiiiii/nexus/SpaceTracking';
    var cache='net.minecraft.client.multiplayer.ClientChunkCache', cacheArg='Lnet/minecraft/client/multiplayer/ClientChunkCache;';
    var levelChunk='Lnet/minecraft/world/level/chunk/LevelChunk;';
    var chunkData='IILnet/minecraft/network/FriendlyByteBuf;Lnet/minecraft/nbt/CompoundTag;Ljava/util/function/Consumer;';
    return {
        'space_predict_support':{
            target:target('net.minecraft.client.multiplayer.ClientLevel','m_104639_','(Lnet/minecraft/world/entity/Entity;)V'),
            transformer:spaceSupportTick
        },
        'space_world_clip':{
            target:target('net.minecraft.world.level.BlockGetter','m_45547_',
                '(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;'),
            transformer:function(method) {
                method.maxStack=Math.max(3,method.maxStack);
                return afterReturns(method,function() {
                    var code=new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD,0));
                    code.add(new VarInsnNode(Opcodes.ALOAD,1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/SpaceClip','world',
                        '(Lnet/minecraft/world/phys/BlockHitResult;Lnet/minecraft/world/level/BlockGetter;'+
                        'Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;',false));
                    return code;
                });
            }
        },
        'space_chunk_receive':{
            target:target(cache,'m_194116_','('+chunkData+')'+levelChunk),
            transformer:function(method) {
                return prependQuery(method,'replace','('+cacheArg+chunkData+')'+levelChunk,[0,-1,-2,3,4,5],false,grid);
            }
        },
        'space_chunk_lookup':{
            target:target(cache,'m_7587_','(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)'+levelChunk),
            transformer:function(method) {
                return prependQuery(method,'get','('+cacheArg+'II)'+levelChunk,[0,-1,-2],false,grid);
            }
        },
        'space_chunk_release':{
            target:target(cache,'m_104455_','(II)V'),
            transformer:function(method) {
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ILOAD,1));
                code.add(new VarInsnNode(Opcodes.ILOAD,2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,grid,'drop','('+cacheArg+'II)V',false));
                method.instructions.insert(code);
                method.maxStack=Math.max(3,method.maxStack);
                return method;
            }
        },
        'space_client_animate':{
            target:target('net.minecraft.client.multiplayer.ClientLevel','m_104784_','(III)V'),
            transformer:function(method) {
                var client='net/minecraft/client/multiplayer/ClientLevel';
                var marker=uniqueCall(method,Opcodes.INVOKEVIRTUAL,client,'m_194187_','getMarkerParticleTarget',
                    '()Lnet/minecraft/world/level/block/Block;');
                var code=new InsnList();
                code.add(new InsnNode(Opcodes.DUP));
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                for (var k=1;k<=3;k++) code.add(new VarInsnNode(Opcodes.ILOAD,k));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,grid,'animate',
                    '(Lnet/minecraft/world/level/block/Block;L'+client+';III)V',false));
                method.instructions.insert(marker,code);
                method.maxStack+=5;
                return method;
            }
        },
        'space_client_particle_range':{
            target:target('net.minecraft.client.renderer.LevelRenderer','m_109804_',
                '(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDDDD)Lnet/minecraft/client/particle/Particle;'),
            transformer:function(method) {
                var test=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/world/phys/Vec3',
                    'm_82531_','distanceToSqr','(DDD)D');
                method.instructions.set(test,new MethodInsnNode(Opcodes.INVOKESTATIC,grid,'particleDistance','('+vec+'DDD)D',false));
                return method;
            }
        },
        'space_server_particle_range':{
            target:target('net.minecraft.server.level.ServerLevel','m_8636_',
                '(Lnet/minecraft/server/level/ServerPlayer;ZDDDLnet/minecraft/network/protocol/Packet;)Z'),
            transformer:function(method) {
                var test=uniqueCall(method,Opcodes.INVOKEVIRTUAL,'net/minecraft/core/BlockPos',
                    'm_203195_','closerToCenterThan','(Lnet/minecraft/core/Position;D)Z');
                method.instructions.insertBefore(test,new VarInsnNode(Opcodes.ALOAD,1));
                method.instructions.set(test,new MethodInsnNode(Opcodes.INVOKESTATIC,tracking,'particleRange',
                    '(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Position;DLnet/minecraft/server/level/ServerPlayer;)Z',false));
                method.maxStack++;
                return method;
            }
        },
        'space_distance_xyz':spaceDistance(false),
        'space_distance_vector':spaceDistance(true),
        'actor_companion_hurt': {
            target: target('net.minecraft.world.entity.LivingEntity', 'm_6469_',
                '(Lnet/minecraft/world/damagesource/DamageSource;F)Z'),
            transformer: function(method) {
                // The newer native effect pass follows the stamp write inside
                // the accepted-damage branch, before advancement triggers.
                var site = null;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.PUTFIELD || n.owner !== 'net/minecraft/world/entity/LivingEntity'
                            || n.desc !== 'J' || n.name !== 'lastDamageStamp' && n.name !== ASMAPI.mapField('f_20930_')) continue;
                    if (site !== null) throw new Error('Epoch Nexus: ambiguous LivingEntity.hurt damage stamp');
                    site = n;
                }
                if (site === null) throw new Error('Epoch Nexus: missing LivingEntity.hurt damage stamp');
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new VarInsnNode(Opcodes.FLOAD, 2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/NativeEffectCallbacks', 'hurt',
                    '(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/damagesource/DamageSource;F)V', false));
                method.instructions.insert(site, code);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'actor_companion_cure_item': {
            target: target('net.minecraft.world.entity.LivingEntity', 'curePotionEffects', '(Lnet/minecraft/world/item/ItemStack;)Z'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.IRETURN) continue;
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'afterCureItem',
                        '(ZLnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;)Z', false));
                    method.instructions.insertBefore(n, code);
                    count++;
                }
                if (count === 0) throw new Error('Epoch Nexus: missing LivingEntity.curePotionEffects return');
                method.maxStack = Math.max(method.maxStack, 4);
                return method;
            }
        }
    };
}
