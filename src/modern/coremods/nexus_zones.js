function initializeCoreMod() {
    var Opcodes = Java.type('org.objectweb.asm.Opcodes');
    var InsnList = Java.type('org.objectweb.asm.tree.InsnList');
    var InsnNode = Java.type('org.objectweb.asm.tree.InsnNode');
    var VarInsnNode = Java.type('org.objectweb.asm.tree.VarInsnNode');
    var FieldInsnNode = Java.type('org.objectweb.asm.tree.FieldInsnNode');
    var MethodInsnNode = Java.type('org.objectweb.asm.tree.MethodInsnNode');
    var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');
    var LabelNode = Java.type('org.objectweb.asm.tree.LabelNode');
    var JumpInsnNode = Java.type('org.objectweb.asm.tree.JumpInsnNode');
    var FrameNode = Java.type('org.objectweb.asm.tree.FrameNode');
    var TryCatchBlockNode = Java.type('org.objectweb.asm.tree.TryCatchBlockNode');
    var hook = 'com/nobodiiiii/nexus/StreamingWorld';
    function prevCode(node) {
        var cur = node === null ? null : node.getPrevious();
        while (cur !== null && cur.getOpcode() < 0) cur = cur.getPrevious();
        return cur;
    }
    function nextCode(node) {
        var cur = node === null ? null : node.getNext();
        while (cur !== null && cur.getOpcode() < 0) cur = cur.getNext();
        return cur;
    }
    function hasLeadingFrame(method) {
        for (var p = method.instructions.getFirst(); p !== null && p.getOpcode() < 0; p = p.getNext()) {
            if (p instanceof FrameNode) return true;
        }
        return false;
    }
    // Keep the native instruction in its caller, including its enclosing exception handlers.
    function protectCall(method, site, before, cleanup, done) {
        var start = new LabelNode(), end = new LabelNode(), failed = new LabelNode();
        if (done === undefined) done = new LabelNode();
        var after = new InsnList();
        before.add(start);
        after.add(end);
        cleanup(after);
        after.add(new JumpInsnNode(Opcodes.GOTO, done));
        after.add(failed);
        cleanup(after);
        after.add(new InsnNode(Opcodes.ATHROW));
        after.add(done);
        method.instructions.insertBefore(site, before);
        method.instructions.insert(site, after);
        // Innermost single-call finally must precede any enclosing try/catch(Throwable).
        method.tryCatchBlocks.add(0, new TryCatchBlockNode(start, end, failed, null));
        method.maxStack = Math.max(method.maxStack + 2, 4);
    }
    function bracketScope(method, site, beginOwner, beginName, beginDesc, endOwner, endName, argSlot, sharedSlot) {
        var slot = sharedSlot !== undefined ? sharedSlot : method.maxLocals++;
        var before = new InsnList();
        if (argSlot !== undefined && argSlot !== null) before.add(new VarInsnNode(Opcodes.ALOAD, argSlot));
        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, beginOwner, beginName, beginDesc, false));
        before.add(new VarInsnNode(Opcodes.ASTORE, slot));
        protectCall(method, site, before, function(after) {
            after.add(new VarInsnNode(Opcodes.ALOAD, slot));
            after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, endOwner, endName, '(Ljava/lang/Runnable;)V', false));
        });
    }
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
        var resume = new LabelNode();
        check.add(new JumpInsnNode(Opcodes.IFNE, resume));
        if (rejectedValue !== null) check.add(rejectedValue);
        check.add(new InsnNode(returnOpcode));
        check.add(resume);
        if (!hasLeadingFrame(method)) check.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        method.instructions.insert(check);
        method.maxStack = Math.max(method.maxStack, 4);
        if (annotation !== null) method.visitAnnotation(annotation, true).visitEnd();
        return method;
    }
    var signalArgs = 'Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;';
    var analogArgs = 'Lnet/minecraft/core/BlockPos;';
    function readMirrorSignal(method, hook) {
        var analog = hook === 'analogSignal';
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD, analog ? 1 : 0));
        code.add(new VarInsnNode(Opcodes.ALOAD, analog ? 2 : 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canReadSignal',
            '(Ljava/lang/Object;' + analogArgs + ')Z', false));
        fenceZoneAction(method, code, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, null);
        // Only a live native box can supply a remote result. The existing
        // mirror fence still keeps streamed copies from executing the query.
        return prependQuery(method, hook, '(Ljava/lang/Object;'+(analog ? analogArgs : signalArgs)+')I',
            analog ? [1,2] : [0,1,2], true);
    }
    function isolateMechanic(type, solidBoundary) {
        var getter = 'Lnet/minecraft/world/level/BlockGetter;';
        var manager = 'com/nobodiiiii/nexus/ZoneTicketManager';
        var block = 'Lnet/minecraft/world/level/block/state/BlockState;';
        var fluid = 'Lnet/minecraft/world/level/material/FluidState;';
        var blockRead = ASMAPI.mapMethod('m_8055_'), fluidRead = ASMAPI.mapMethod('m_6425_');
        for (var m = 0; m < type.methods.size(); m++) {
            var method = type.methods.get(m), touched = false;
            for (var i = method.instructions.getFirst(); i !== null;) {
                var next = i.getNext();
                // A matching method name does not establish the receiver's type.
                if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/world/level/Level'
                        || i.getOpcode() === Opcodes.INVOKEINTERFACE && (i.owner === 'net/minecraft/world/level/BlockGetter'
                            || i.owner === 'net/minecraft/world/level/LevelReader' || i.owner === 'net/minecraft/world/level/LevelAccessor')) {
                    var read = null;
                    if (i.desc === '(' + analogArgs + ')' + block && (i.name === blockRead || i.name === 'getBlockState'))
                        read = solidBoundary ? 'sealedBlock' : 'isolatedBlock';
                    if (i.desc === '(' + analogArgs + ')' + fluid && (i.name === fluidRead || i.name === 'getFluidState'))
                        read = 'sealedFluid';
                    if (read !== null) {
                        // Native worlds, boxes and locally owned mirror cells keep the
                        // exact invocation, including any redirects attached to it.
                        var nativeRead = new LabelNode(), done = new LabelNode(), gate = new InsnList();
                        gate.add(new InsnNode(Opcodes.DUP2));
                        gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, manager, 'remoteMechanicCell',
                            '(' + getter + analogArgs + ')Z', false));
                        gate.add(new JumpInsnNode(Opcodes.IFEQ, nativeRead));
                        gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, manager, read, '(' + getter + i.desc.substring(1), false));
                        gate.add(new JumpInsnNode(Opcodes.GOTO, done));
                        gate.add(nativeRead);
                        method.instructions.insertBefore(i,gate);
                        method.instructions.insert(i,done);
                        touched = true;
                    }
                }
                i = next;
            }
            if (touched) method.maxStack += 2;
        }
        return type;
    }
    var particleHook = 'com/nobodiiiii/nexus/ZoneParticleDraw';
    var lightMixin = false;
    // @platform@
    // The section renderer uses DeltaTracker and passes both matrices directly.
    var sections = typeof sectionHooks === 'function';
    var sendListener = typeof nettyListener === 'string' ? nettyListener : 'Lnet/minecraft/network/PacketSendListener;';
    var timerType = 'Lnet/minecraft/client/DeltaTracker;';
    var frameArgs = sections ? timerType + 'Z' : 'FJZ';
    var layerMatrices = sections ? 'DDDL@matrix@;L@matrix@;' : 'Lcom/mojang/blaze3d/vertex/PoseStack;DDDL@matrix@;';
    function fencePacketDispatch(method, hookName) {
        var site = uniqueCall(method, Opcodes.INVOKEINTERFACE, 'net/minecraft/network/protocol/Packet',
            'm_5797_', 'handle', '(Lnet/minecraft/network/PacketListener;)V');
        method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', hookName,
            '(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;)V', false));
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
                if (!attack) {
                    var hands = uniqueCall(method, Opcodes.INVOKESTATIC, 'net/minecraft/world/InteractionHand',
                        null, 'values', '()[Lnet/minecraft/world/InteractionHand;');
                    method.instructions.insert(hands, new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'hands',
                        '([Lnet/minecraft/world/InteractionHand;)[Lnet/minecraft/world/InteractionHand;', false));
                    if (!disabled('use')) {
                        var air = typeof directAir === 'function' ? directAir(method) :
                            uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/multiplayer/MultiPlayerGameMode',
                            'm_233721_', 'useItem', '(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;');
                        var marker = new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneHeldUse',
                            'airFallback', '(Ljava/lang/Enum;)V', false);
                        method.instructions.insertBefore(air, new InsnNode(Opcodes.DUP));
                        method.instructions.insertBefore(air, marker);
                        method.instructions.insert(air, marker.clone(null));
                        method.instructions.insert(air, new InsnNode(Opcodes.ACONST_NULL));
                        method.maxStack += 1;
                    }
                    // Preserve delay, busy hands, loader input cancellation and feature flags.
                    var Jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
                    var exit = null, hand = null;
                    for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                        if (n.getOpcode() !== Opcodes.INVOKEVIRTUAL) continue;
                        var afterBusy = nextCode(n);
                        if ((n.name === ASMAPI.mapMethod('m_108637_') || n.name === 'isHandsBusy')
                            && afterBusy !== null && afterBusy.getOpcode() === Opcodes.IFNE) exit = afterBusy.label;
                        var beforeItem = prevCode(n);
                        if (n.desc === '(Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/item/ItemStack;'
                            && beforeItem !== null && beforeItem.getOpcode() === Opcodes.ALOAD) hand = beforeItem;
                        var start;
                        if (typeof directAir === 'function') {
                            // 1.18 has no enabled-feature gate. Forge input cancellation has already run.
                            if (!hand || hand !== beforeItem) continue;
                            var store = nextCode(n);
                            if (!exit || store === null || store.getOpcode() !== Opcodes.ASTORE) break;
                            start = store.getNext();
                        } else {
                            if (n.name !== ASMAPI.mapMethod('m_246617_') && n.name !== 'isItemEnabled') continue;
                            var enabled = nextCode(n);
                            if (!exit || !hand || enabled === null || enabled.getOpcode() !== Opcodes.IFNE) break;
                            start = enabled.label;
                        }
                        while (start !== null && start.getOpcode() < 0) start = start.getNext();
                        if (start === null) break;
                        check.add(new VarInsnNode(Opcodes.ALOAD, hand.var));
                        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'click',
                            '(Lnet/minecraft/client/Minecraft;Lnet/minecraft/world/InteractionHand;)Z', false));
                        check.add(new Jump(Opcodes.IFEQ, exit));
                        method.instructions.insertBefore(start, check);
                        return method;
                    }
                    throw new Error('Epoch Nexus: missing native use dispatch');
                }
                check.add(new InsnNode(Opcodes.ICONST_1));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'click', '(Lnet/minecraft/client/Minecraft;Z)Z', false));
                return fenceZoneAction(method, check, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN, null);
            }
        };
    }
    function screenPointer(srg, axis) {
        return {
            target: target(mouseHandler, srg, '()D'),
            transformer: function(method) {
                var site = uniqueOpcode(method, Opcodes.DRETURN);
                var code = new InsnList();
                code.add(new InsnNode(axis));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, screenRelay, 'pointer', '(DI)D', false));
                method.instructions.insertBefore(site, code);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        };
    }
    function routeOwnedActorBuffers(method, slot, block) {
        var buffers = 'Lnet/minecraft/client/renderer/MultiBufferSource;';
        var actor = block ? 'Lnet/minecraft/world/level/block/entity/BlockEntity;' : 'Lnet/minecraft/world/entity/Entity;';
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD, slot));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
            block ? 'ownedBlockActorBuffers' : 'ownedActorBuffers', '(' + buffers + actor + ')' + buffers, false));
        code.add(new VarInsnNode(Opcodes.ASTORE, slot));
        method.instructions.insert(code);
    }
    var terrain = 'com/nobodiiiii/nexus/ModernTerrain';
    var viewPos = 'Lnet/minecraft/core/BlockPos;', reader = 'Lnet/minecraft/world/level/BlockGetter;';
    var worldType = 'Lnet/minecraft/world/level/Level;', stateType = 'Lnet/minecraft/world/level/block/state/BlockState;';
    var blockEntity = 'Lnet/minecraft/world/level/block/entity/BlockEntity;', mob = 'Lnet/minecraft/world/entity/Entity;';
    var collision = 'Lnet/minecraft/world/phys/shapes/VoxelShape;', obj = 'Ljava/lang/Object;';
    var blockHitType='Lnet/minecraft/world/phys/BlockHitResult;';
    // A pick is in the originating world. Block callbacks and the packet's
    // per-axis offsets use the original point on the selected storage grid.
    function gridHit(method,slot) {
        var prefix=new InsnList();
        prefix.add(new VarInsnNode(Opcodes.ALOAD,slot));
        prefix.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/MovingPlots','localHit',
            '('+blockHitType+')'+blockHitType,false));
        prefix.add(new VarInsnNode(Opcodes.ASTORE,slot));
        method.instructions.insert(prefix);
        method.maxStack=Math.max(method.maxStack,1);
        return method;
    }
    // A null reference or negative integer continues into the original method. Do not even
    // look up a native chunk on a hit. Keep the continuation's stack empty for other coremods.
    function terrainQuery(owner, id, descriptor, hookName, signature, loads, integer) {
        return {target:target('net.minecraft.' + owner, id, descriptor),transformer:function(method) {
            return prependQuery(method,hookName,signature,loads,integer);
        }};
    }
    function prependQuery(method, hookName, signature, loads, integer, owner) {
        var Label = Java.type('org.objectweb.asm.tree.LabelNode');
        var Frame = Java.type('org.objectweb.asm.tree.FrameNode');
        var Jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
        var resume = new Label(), code = new InsnList(), temp = method.maxLocals++;
        for (var i = 0; i < loads.length; i++)
            code.add(new VarInsnNode(loads[i] < 0 ? Opcodes.ILOAD : Opcodes.ALOAD, Math.abs(loads[i])));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,owner || terrain,hookName,signature,false));
        code.add(new VarInsnNode(integer ? Opcodes.ISTORE : Opcodes.ASTORE,temp));
        code.add(new VarInsnNode(integer ? Opcodes.ILOAD : Opcodes.ALOAD,temp));
        code.add(new Jump(integer ? Opcodes.IFLT : Opcodes.IFNULL,resume));
        code.add(new VarInsnNode(integer ? Opcodes.ILOAD : Opcodes.ALOAD,temp));
        if (hookName === 'chunkWrite')
            code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,'com/nobodiiiii/nexus/box/NativeBlockAccess$ChunkResult',
                'previous','()'+stateType,false));
        code.add(new InsnNode(integer ? Opcodes.IRETURN : Opcodes.ARETURN));
        code.add(resume);
        if (!hasLeadingFrame(method)) code.add(new Frame(Opcodes.F_SAME,0,null,0,null));
        method.instructions.insert(code);
        method.maxStack = Math.max(method.maxStack,loads.length);
        return method;
    }
    function uniqueOpcode(method, opcode) {
        var site = null;
        for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.getOpcode() !== opcode) continue;
            if (site !== null) throw new Error('Epoch Nexus: ambiguous opcode ' + opcode + ' in ' + method.name);
            site = i;
        }
        if (site === null) throw new Error('Epoch Nexus: missing opcode ' + opcode + ' in ' + method.name);
        return site;
    }
    function uniqueCall(method, opcode, owner, id, name, desc) {
        var mapped = id === null ? name : ASMAPI.mapMethod(id), site = null;
        for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.getOpcode() !== opcode || i.owner !== owner || i.desc !== desc
                    || name !== null && i.name !== mapped && i.name !== name) continue;
            if (site !== null) throw new Error('Epoch Nexus: ambiguous native call ' + owner + '.' + name + desc);
            site = i;
        }
        if (site === null) throw new Error('Epoch Nexus: missing native call ' + owner + '.' + name + desc);
        return site;
    }
    // Keep both startPrediction wrappers and their packet sequences. The native
    // no-item branches already return PASS without changing the predicted stack.
    function clientPrediction(method, block, playerSlot, handSlot, hitSlot) {
        var cooldown = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/item/ItemCooldowns',
            'm_41519_', 'isOnCooldown', '(Lnet/minecraft/world/item/Item;)Z');
        var branch = nextCode(cooldown);
        if (!branch || branch.getOpcode() !== (block ? Opcodes.IFNE : Opcodes.IFEQ))
            throw new Error('Epoch Nexus: missing native prediction branch in ' + method.name);
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD, playerSlot));
        code.add(new VarInsnNode(Opcodes.ALOAD, handSlot));
        code.add(block ? new VarInsnNode(Opcodes.ALOAD, hitSlot) : new InsnNode(Opcodes.ACONST_NULL));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneHeldUse', 'deferPrediction',
            '(Ljava/lang/Object;Ljava/lang/Enum;Ljava/lang/Object;)Z', false));
        if (block) {
            // Both the loader's explicit ALLOW and the ordinary path meet here,
            // after first-use and block callbacks, before creative/survival useOn.
            code.add(new JumpInsnNode(Opcodes.IFNE, branch.label));
            method.instructions.insertBefore(nextCode(branch), code);
        } else {
            // Keep the air packet even if a block event skipped the item stage.
            code.add(new InsnNode(Opcodes.IOR));
            method.instructions.insertBefore(branch, code);
        }
        method.maxStack = Math.max(method.maxStack, 4);
        method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneItemUse$Bound;',true).visitEnd();
    }
    function terrainDispatch(method, owner, id, name, desc, hookName) {
        var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, owner, id, name, desc);
        method.instructions.set(site,new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,hookName,'(L'+owner+';'+desc.substring(1),false));
        return method;
    }
    function packetBlock(method, fromLevel) {
        var site = uniqueCall(method, fromLevel ? Opcodes.INVOKEVIRTUAL : Opcodes.INVOKEINTERFACE,
            fromLevel ? 'net/minecraft/world/level/Level' : 'net/minecraft/world/level/BlockGetter',
            'm_8055_', 'getBlockState', '('+viewPos+')'+stateType);
        method.instructions.set(site,new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'packetBlock',
            '('+reader+viewPos+')'+stateType,false));
        return method;
    }
    function remoteTile() {
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD,0));
        code.add(new VarInsnNode(Opcodes.ALOAD,1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'tile','('+obj+viewPos+')'+blockEntity,false));
        return code;
    }
    function terrainFence(owner, id, desc, first, tile, hook) {
        return {target:target('net.minecraft.' + owner,id,desc),transformer:function(method) {
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD,first));
            code.add(new VarInsnNode(Opcodes.ALOAD,first+1));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,hook || (tile ? 'nativeTile' : 'nativeCallback'),
                '('+obj+(tile ? blockEntity : viewPos)+')Z',false));
            if (desc.slice(-1) === 'Z') return fenceZoneAction(method,code,new InsnNode(Opcodes.ICONST_0),Opcodes.IRETURN,null);
            if (desc.slice(-blockEntity.length) === blockEntity) return fenceZoneAction(method,code,remoteTile(),Opcodes.ARETURN,null);
            return fenceZoneAction(method, code, null, Opcodes.RETURN, null);
        }};
    }
    var hooks = {
        'zone_observer_login_data': {
            target: target('net.minecraft.server.players.PlayerList', '@playerLoad@',
                '(Lnet/minecraft/server/level/ServerPlayer;)@playerLoadResult@'),
            transformer: function(method) {
                method.maxStack = Math.max(method.maxStack, 2);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneObserverSession$NativeObserverLoadFence;',true).visitEnd();
                return afterReturns(method, function() {
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession',
                        'loginData', '(@playerLoadResult@Lnet/minecraft/server/level/ServerPlayer;)@playerLoadResult@', false));
                    return code;
                });
            }
        },
        'zone_feedback_recipients': {
            target: target('net.minecraft.server.players.PlayerList', 'm_11241_',
                '(Lnet/minecraft/world/entity/player/Player;DDDDLnet/minecraft/resources/ResourceKey;Lnet/minecraft/network/protocol/Packet;)V'),
            transformer: function(method) {
                var filter = new InsnList();
                filter.add(new VarInsnNode(Opcodes.ALOAD, 1));
                filter.add(new VarInsnNode(Opcodes.ALOAD, 11));
                filter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'feedbackExclusion',
                    '(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/network/protocol/Packet;)Lnet/minecraft/world/entity/player/Player;', false));
                filter.add(new VarInsnNode(Opcodes.ASTORE, 1));
                method.instructions.insert(filter);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeFeedback;', true).visitEnd();
                method.maxStack = Math.max(method.maxStack, 2);
                return method;
            }
        },
        'zone_feedback_mining_tick': {
            target: target('net.minecraft.server.level.ServerPlayer', 'm_8119_', '()V'),
            transformer: function(method) {
                var found = null;
                var owner = 'net/minecraft/server/level/ServerPlayerGameMode';
                var observer = 'com/nobodiiiii/nexus/ZoneObserverSession';
                var menu = 'net/minecraft/world/inventory/AbstractContainerMenu';
                var valid = null, close = null;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() === Opcodes.INVOKEVIRTUAL && n.owner === menu
                        && (n.name === 'stillValid' || n.name === 'm_6875_') && n.desc === '(Lnet/minecraft/world/entity/player/Player;)Z') {
                        if (valid !== null) throw new Error('Epoch Nexus: ambiguous player menu validation');
                        valid = n;
                    }
                    if (n.getOpcode() === Opcodes.INVOKEVIRTUAL && n.owner === 'net/minecraft/server/level/ServerPlayer'
                        && (n.name === 'closeContainer' || n.name === 'm_6915_') && n.desc === '()V') {
                        if (close !== null) throw new Error('Epoch Nexus: ambiguous player menu close');
                        close = n;
                    }
                    if (n.getOpcode() !== Opcodes.INVOKEVIRTUAL || n.owner !== owner || n.desc !== '()V'
                        || (n.name !== 'tick' && n.name !== 'm_7712_')) continue;
                    if (found !== null) throw new Error('Epoch Nexus: ambiguous native mining tick');
                    found = n;
                }
                if (found === null) throw new Error('Epoch Nexus: missing native mining tick');
                if (valid === null || close === null) throw new Error('Epoch Nexus: missing player menu validation or close');
                // Keep the two native work sections available to the borrower. Only
                // the player owner advances timers, camera, attributes and criteria.
                var sync = uniqueCall(method, Opcodes.INVOKEVIRTUAL, menu, 'm_38946_', 'broadcastChanges', '()V');
                var afterMining = nextCode(found), menuStart = prevCode(prevCode(sync)), validExit = nextCode(valid);
                if (menuStart.getOpcode() !== Opcodes.ALOAD || menuStart.var !== 0 || prevCode(sync).getOpcode() !== Opcodes.GETFIELD
                        || validExit.getOpcode() !== Opcodes.IFNE || method.instructions.indexOf(validExit.label) <= method.instructions.indexOf(close))
                    throw new Error('Epoch Nexus: missing native player menu bounds');
                function permit(name) {
                    var check = new InsnList();
                    check.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, observer, name,
                        '(Lnet/minecraft/server/level/ServerPlayer;)Z', false));
                    return check;
                }
                var menuEntry = new LabelNode(), afterMenu = validExit.label;
                var timers = permit('permitsPlayerTick');
                timers.add(new JumpInsnNode(Opcodes.IFEQ, menuEntry));
                method.instructions.insertBefore(afterMining, timers);
                var menuCheck = permit('permitsMenuTick');
                menuCheck.insert(menuEntry);
                menuCheck.add(new JumpInsnNode(Opcodes.IFEQ, afterMenu));
                method.instructions.insertBefore(menuStart, menuCheck);
                var tail = permit('permitsPlayerTick'), resume = new LabelNode();
                tail.add(new JumpInsnNode(Opcodes.IFNE, resume));
                tail.add(new InsnNode(Opcodes.RETURN));
                tail.add(resume);
                method.instructions.insertBefore(nextCode(afterMenu), tail);
                var scopeSlot = method.maxLocals++;
                bracketScope(method, valid, observer, 'beginMenuPose', '(Lnet/minecraft/world/entity/player/Player;)Ljava/lang/Runnable;', observer, 'endScope', 0, scopeSlot);
                bracketScope(method, close, observer, 'beginMenuPose', '(Lnet/minecraft/world/entity/player/Player;)Ljava/lang/Runnable;', observer, 'endScope', 0, scopeSlot);
                bracketScope(method, found, interaction, 'beginFeedbackTick', '(Lnet/minecraft/server/level/ServerPlayer;)Ljava/lang/Runnable;', observer, 'endScope', 0, scopeSlot);
                // The hand update in beginFeedbackTick is independent of mining.
                var mine = permit('permitsMiningTick'), run = new LabelNode(), done = new LabelNode();
                mine.add(new JumpInsnNode(Opcodes.IFNE, run));
                mine.add(new InsnNode(Opcodes.POP));
                mine.add(new JumpInsnNode(Opcodes.GOTO, done));
                mine.add(run);
                method.instructions.insertBefore(found, mine);
                method.instructions.insert(found, done);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneObserverSession$NativePlayerWorkFence;', true).visitEnd();
                return method;
            }
        },
        'zone_feedback_cracks': {
            target: target('net.minecraft.server.level.ServerLevel', 'm_6801_', '(ILnet/minecraft/core/BlockPos;I)V'),
            transformer: function(method) {
                var found = null;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.IF_ICMPEQ) continue;
                    var actor = prevCode(n);
                    var getter = prevCode(actor);
                    if (actor === null || actor.getOpcode() !== Opcodes.ILOAD || actor.var !== 1
                        || getter === null || getter.getOpcode() !== Opcodes.INVOKEVIRTUAL || getter.desc !== '()I'
                        || (getter.name !== 'getId' && getter.name !== 'm_142049_' && getter.name !== 'm_19879_')) continue;
                    if (found !== null) throw new Error('Epoch Nexus: ambiguous crack recipient check');
                    found = n;
                }
                if (found === null) throw new Error('Epoch Nexus: missing crack recipient check');
                var filter = new InsnList();
                filter.add(new VarInsnNode(Opcodes.ALOAD, 0));
                filter.add(new VarInsnNode(Opcodes.ALOAD, 2));
                filter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'excludesCrackRecipient',
                    '(IILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)Z', false));
                method.instructions.insertBefore(found, filter);
                var JumpInsnNode = Java.type('org.objectweb.asm.tree.JumpInsnNode');
                method.instructions.set(found, new JumpInsnNode(Opcodes.IFNE, found.label));
                method.maxStack = Math.max(method.maxStack, 4);
                return method;
            }
        },
        'cross_zone_attack': clickGate('m_202354_', true),
        'cross_zone_use': clickGate('m_91277_', false),
        // Both loaders put the default on a direct interface of BlockState.
        // Keep that default and its virtual block dispatch for local calls.
        'target_item_state': {
            target: {type:'CLASS', name:'net.minecraft.world.level.block.state.BlockState'},
            transformer: function(node) {
                var itf='@pickStateInterface@', name='getCloneItemStack';
                var args='Lnet/minecraft/world/phys/HitResult;Lnet/minecraft/world/level/';
                var end=';Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/item/ItemStack;';
                var desc='('+args+'@pickReader@'+end;
                if (!node.interfaces.contains(itf)) throw new Error('Epoch Nexus: missing block state item interface');
                var method=null;
                for (var k=0;k<node.methods.size();k++) {
                    var m=node.methods.get(k);
                    if (m.name===name && m.desc===desc) method=m;
                }
                function load(list) {
                    for (var i=0;i<=4;i++) list.add(new VarInsnNode(Opcodes.ALOAD,i));
                }
                if (method===null) {
                    method=node.visitMethod(Opcodes.ACC_PUBLIC,name,desc,null,null);
                    load(method.instructions);
                    method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,itf,name,desc,true));
                    method.instructions.add(new InsnNode(Opcodes.ARETURN));
                    method.maxLocals=5;
                }
                var prefix=new InsnList(), local=new LabelNode();
                load(prefix);
                prefix.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/ModernPick','mapped',
                    '(L'+node.name+';'+args+'BlockGetter'+end,false));
                prefix.add(new InsnNode(Opcodes.DUP));
                prefix.add(new JumpInsnNode(Opcodes.IFNULL,local));
                prefix.add(new InsnNode(Opcodes.ARETURN));
                prefix.add(local);
                prefix.add(new FrameNode(Opcodes.F_SAME1,0,null,1,['net/minecraft/world/item/ItemStack']));
                prefix.add(new InsnNode(Opcodes.POP));
                prefix.add(new VarInsnNode(Opcodes.ALOAD,1));
                prefix.add(new VarInsnNode(Opcodes.ALOAD,0));
                prefix.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/MovingPlots','localTarget',
                    '(Lnet/minecraft/world/phys/HitResult;'+stateType+')Lnet/minecraft/world/phys/HitResult;',false));
                prefix.add(new VarInsnNode(Opcodes.ASTORE,1));
                method.instructions.insert(prefix);
                method.maxStack=Math.max(5,method.maxStack);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ModernPick$Bound;',true).visitEnd();
                return node;
            }
        },
        'space_use_block': {
            target:typeof directUseTarget==='function' ? directUseTarget() : target('net.minecraft.client.multiplayer.MultiPlayerGameMode','m_233732_',
                '(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/world/InteractionHand;'+blockHitType+')Lnet/minecraft/world/InteractionResult;'),
            transformer:function(method) { return gridHit(method,typeof directUseTarget==='function' ? 4 : 3); }
        },
        'space_use_context': {
            target:target('net.minecraft.world.item.context.UseOnContext','<init>',
                '('+worldType+'Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/item/ItemStack;'+blockHitType+')V'),
            transformer:function(method) { return gridHit(method,5); }
        },
        'space_use_packet': {
            target:target('net.minecraft.network.protocol.game.ServerboundUseItemOnPacket','<init>',
                '(Lnet/minecraft/world/InteractionHand;'+blockHitType+(typeof directUseTarget==='function' ? ')V' : 'I)V')),
            transformer:function(method) { return gridHit(method,2); }
        },
        'space_write_hit': {
            target:target('net.minecraft.network.FriendlyByteBuf','m_130062_','('+blockHitType+')V'),
            transformer:function(method) { return gridHit(method,1); }
        },
        'native_client_prediction': {
            target: {type:'CLASS', name:'net.minecraft.client.multiplayer.MultiPlayerGameMode'},
            transformer: function(node) {
                if (typeof directPrediction === 'function') return directPrediction(node);
                var block = null, air = null;
                for (var k = 0; k < node.methods.size(); k++) {
                    var m = node.methods.get(k);
                    if (m.desc === '(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;'
                            && (m.name === ASMAPI.mapMethod('m_233746_') || m.name === 'performUseItemOn')) block = m;
                    // Bind the prediction callback by captured arguments, independent of lambda numbering.
                    if (m.desc === '(Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/entity/player/Player;Lorg/apache/commons/lang3/mutable/MutableObject;I)Lnet/minecraft/network/protocol/Packet;') {
                        if (air) throw new Error('Epoch Nexus: ambiguous native air prediction');
                        air = m;
                    }
                }
                if (!block || !air) throw new Error('Epoch Nexus: missing native client prediction');
                clientPrediction(block, true, 1, 2, 3);
                clientPrediction(air, false, 2, 1);
                return node;
            }
        },
        'native_held_air_dispatch': {
            target: target('net.minecraft.server.network.ServerGamePacketListenerImpl','m_5760_',
                '(Lnet/minecraft/network/protocol/game/ServerboundUseItemPacket;)V'),
            transformer: function(method) {
                var owner = 'net/minecraft/server/level/ServerPlayerGameMode';
                var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, owner, 'm_6261_', 'useItem',
                    '(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;');
                method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'nativeAir',
                    '(L'+owner+';'+site.desc.substring(1), false));
                return method;
            }
        },
        'native_held_use_dispatch': {
            target: target('net.minecraft.server.network.ServerGamePacketListenerImpl','m_6371_',
                '(Lnet/minecraft/network/protocol/game/ServerboundUseItemOnPacket;)V'),
            transformer: function(method) {
                var owner = 'net/minecraft/server/level/ServerPlayerGameMode';
                var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, owner, 'm_7179_', 'useItemOn',
                    '(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;');
                method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, interaction, 'nativeUseOn',
                    '(L'+owner+';'+site.desc.substring(1), false));
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneItemUse$Bound;',true).visitEnd();
                return method;
            }
        },
        'native_use_item_stage': {
            target: target('net.minecraft.server.level.ServerPlayerGameMode','m_7179_',
                '(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;'),
            transformer: function(method) {
                var uses = [];
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.INVOKEVIRTUAL || n.owner !== 'net/minecraft/world/item/ItemStack'
                        || n.name !== ASMAPI.mapMethod('m_41661_') && n.name !== 'useOn'
                        || n.desc !== '(Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;') continue;
                    uses.push(n);
                }
                if (uses.length !== 2) throw new Error('Epoch Nexus: missing native creative or survival item use');
                for (var k = 0; k < uses.length; k++) {
                    var code = new InsnList();
                    [1,3,4,5].forEach(function(slot) { code.add(new VarInsnNode(Opcodes.ALOAD, slot)); });
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneItemUse','beforeItem',
                        '(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V',false));
                    method.instructions.insertBefore(uses[k],code);
                }
                method.maxStack += 4;
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneItemUse$Bound;',true).visitEnd();
                return gridHit(method,5);
            }
        },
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
                var site = uniqueCall(method, Opcodes.INVOKESTATIC, 'org/lwjgl/glfw/GLFW', null, 'glfwGetKey', '(JI)I');
                var override = new InsnList();
                override.add(new VarInsnNode(Opcodes.LLOAD, 0));
                override.add(new VarInsnNode(Opcodes.ILOAD, 2));
                override.add(new MethodInsnNode(Opcodes.INVOKESTATIC, screenRelay, 'keyState', '(IJI)I', false));
                method.instructions.insert(site, override);
                method.maxStack = Math.max(method.maxStack, 4);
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
                var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/Minecraft', null, null,
                    '(Ljava/lang/Runnable;)V');
                method.instructions.insertBefore(site, new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'queueCursor',
                    '(Ljava/lang/Runnable;)Ljava/lang/Runnable;', false));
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
                var uses = [], held = null;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.INVOKEVIRTUAL || n.owner !== 'net/minecraft/client/KeyMapping') continue;
                    var key = prevCode(n);
                    if (key === null || key.getOpcode() !== Opcodes.GETFIELD || key.name !== 'f_92095_' && key.name !== 'keyUse') continue;
                    if (uses.length > 0 && (n.name === ASMAPI.mapMethod('m_90857_') || n.name === 'isDown')) held = n;
                    if (n.name === ASMAPI.mapMethod('m_90859_') || n.name === 'consumeClick') uses.push(n);
                }
                if (uses.length !== 2 || !held) throw new Error('Epoch Nexus: missing use key dispatch');
                // Guard the native KeyMapping calls without replacing them so input/action mixins keep their targets.
                function guardUseKey(site, predicate) {
                    var callNative = new LabelNode(), done = new LabelNode();
                    var before = new InsnList();
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, predicate, '()Z', false));
                    before.add(new JumpInsnNode(Opcodes.IFNE, callNative));
                    before.add(new InsnNode(Opcodes.POP));
                    before.add(new InsnNode(Opcodes.ICONST_0));
                    before.add(new JumpInsnNode(Opcodes.GOTO, done));
                    before.add(callNative);
                    method.instructions.insertBefore(site, before);
                    method.instructions.insert(site, done);
                }
                guardUseKey(uses[0], 'canConsumeUse');
                guardUseKey(uses[1], 'canConsumeUse');
                // Only the repeat check follows both click drains. Leave releaseUsingItem alone.
                guardUseKey(held, 'canRepeatUse');
                method.maxStack = Math.max(method.maxStack + 1, 4);
                var check = new InsnList();
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turnAllowed', '()Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'route_window_turn': {
            target: target(mouseHandler, 'm_91523_', sections ? '(D)V' : '()V'),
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
                // Keep LocalPlayer.turn and the original local slots on NeoForge.
                // Input extensions can consume the filtered deltas at that invocation.
                var nativeUse = 'com/nobodiiiii/nexus/ZoneNativeUse';
                var mul = prevCode(found), cast = prevCode(mul), flip = prevCode(cast);
                var dy = prevCode(flip), dx = prevCode(dy);
                if (mul === null || cast === null || flip === null || dy === null || dx === null ||
                    mul.getOpcode() !== Opcodes.DMUL || cast.getOpcode() !== Opcodes.I2D ||
                    flip.getOpcode() !== Opcodes.ILOAD || dx.getOpcode() !== Opcodes.DLOAD || dy.getOpcode() !== Opcodes.DLOAD)
                    throw new Error('Epoch Nexus: missing filtered native turn arguments');
                var skip = dx;
                while (skip !== null && skip.getOpcode() !== Opcodes.IFNULL) skip = skip.getPrevious();
                if (skip === null) throw new Error('Epoch Nexus: missing native turn player guard');
                var code = new InsnList();
                for (var axis = 0; axis < 2; axis++) {
                    var slot = axis === 0 ? dx.var : dy.var;
                    code.add(new VarInsnNode(Opcodes.DLOAD, slot));
                    code.add(new InsnNode(axis === 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, nativeUse, 'axis', '(DI)D', false));
                    code.add(new VarInsnNode(Opcodes.DSTORE, slot));
                }
                code.add(new VarInsnNode(Opcodes.ILOAD, flip.var));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, nativeUse, 'inversion', '(I)I', false));
                code.add(new VarInsnNode(Opcodes.ISTORE, flip.var));
                if (sections) {
                    var Jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
                    for (var a = skip.getNext(); a !== found; a = a.getNext())
                        if (a.getOpcode() >= 0) code.add(a.clone(null));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, nativeUse, 'localTurn', '(L' + player + ';DD)Z', false));
                    code.add(new Jump(Opcodes.IFEQ, skip.label));
                    method.instructions.insert(found, new MethodInsnNode(Opcodes.INVOKESTATIC, nativeUse, 'passed', '()V', false));
                } else {
                    // The 1.20 callback includes the window guards inside the sampler.
                    var guards = [];
                    for (var test = method.instructions.getFirst(); test !== skip; test = test.getNext()) {
                        var branch = nextCode(test);
                        if (test.getOpcode() !== Opcodes.INVOKEVIRTUAL || test.desc !== '()Z' ||
                            branch === null || branch.getOpcode() !== Opcodes.IFEQ ||
                            (test.name !== 'isMouseGrabbed' && test.name !== 'm_91600_' &&
                             test.name !== 'isWindowActive' && test.name !== 'm_91302_')) continue;
                        guards.push(test);
                    }
                    if (guards.length !== 2) throw new Error('Epoch Nexus: missing native turn focus checks');
                    guards.forEach(function(site) {
                        method.instructions.insert(site, new MethodInsnNode(Opcodes.INVOKESTATIC, nativeUse, 'focus', '(Z)Z', false));
                    });
                    method.instructions.set(found, new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turn', '(L' + player + ';DD)V', false));
                }
                method.instructions.insert(skip, code);
                var check = new InsnList();
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'turnAllowed', '()Z', false));
                return fenceZoneAction(method, check, null, Opcodes.RETURN, null);
            }
        },
        'route_window_focus': {
            target: target('net.minecraft.client.Minecraft', 'm_7440_', '(Z)V'),
            transformer: function(method) {
                var site = uniqueOpcode(method, Opcodes.RETURN);
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new VarInsnNode(Opcodes.ILOAD, 1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, inputRouter, 'focus', '(Lnet/minecraft/client/Minecraft;Z)V', false));
                method.instructions.insertBefore(site, code);
                return method;
            }
        },
        'sync_zone_pause': {
            target: target('net.minecraft.client.server.IntegratedServer', 'm_5705_', '(Ljava/util/function/BooleanSupplier;)V'),
            transformer: function(method) {
                var server = 'net/minecraft/client/server/IntegratedServer';
                var read = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/Minecraft', 'm_91104_', 'isPaused', '()Z');
                var tick = uniqueCall(method, Opcodes.INVOKEVIRTUAL, server, 'm_174968_', 'tickPaused', '()V');
                function append(site, name, desc) {
                    var after = new InsnList();
                    after.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZonePause', name, desc, false));
                    method.instructions.insert(site, after);
                }
                append(read, 'serverPaused', '(ZL'+server+';)Z');
                append(tick, 'tickPaused', '(L'+server+';)V');
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'wake_zone_control': {
            target: target('net.minecraft.server.MinecraftServer', 'm_130012_', '()V'),
            transformer: function(method) {
                var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/server/MinecraftServer',
                    'm_18701_', 'managedBlock', '(Ljava/util/function/BooleanSupplier;)V');
                var wrap = new InsnList();
                wrap.add(new VarInsnNode(Opcodes.ALOAD, 0));
                wrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', 'waitCondition',
                    '(Ljava/util/function/BooleanSupplier;Lnet/minecraft/server/MinecraftServer;)Ljava/util/function/BooleanSupplier;', false));
                method.instructions.insertBefore(site, wrap);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'bind_local_use_write': {
            target: target('net.minecraft.network.Connection', '@connectionDispatch@',
                '(Lnet/minecraft/network/protocol/Packet;'+sendListener+'@connectionSendFlags@)V'),
            transformer: function(method) {
                var site=null;
                for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                    if (i.getOpcode()!==Opcodes.INVOKEINTERFACE || i.owner!=='io/netty/channel/EventLoop'
                            || i.name!=='execute' || i.desc!=='(Ljava/lang/Runnable;)V') continue;
                    if (typeof packetWrite === 'function' && !packetWrite(i)) continue;
                    if (site!==null) throw new Error('Epoch Nexus: ambiguous play packet write');
                    site=i;
                }
                if (site===null) throw new Error('Epoch Nexus: missing play packet write');
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ALOAD,1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,'com/nobodiiiii/nexus/ZoneServerWake','bindWrite',
                    '(Ljava/lang/Runnable;Lnet/minecraft/network/Connection;Lnet/minecraft/network/protocol/Packet;)Ljava/lang/Runnable;',false));
                method.instructions.insertBefore(site,code);
                method.maxStack+=2;
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$UseWriteFence;',true).visitEnd();
                return method;
            }
        },
        'bind_local_menu_send': {
            target: target('net.minecraft.network.Connection', '@connectionSend@',
                '(Lnet/minecraft/network/protocol/Packet;'+sendListener+'@connectionSendFlags@)V'),
            transformer: function(method) {
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneServerWake', 'sent',
                    '(Lnet/minecraft/network/Connection;Lnet/minecraft/network/protocol/Packet;)V', false));
                method.instructions.insert(code);
                method.maxStack = Math.max(method.maxStack, 2);
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneServerWake$MenuSendFence;', true).visitEnd();
                return method;
            }
        },
        'fence_queued_zone_packets': {
            target: target('net.minecraft.network.protocol.PacketUtils', '@dispatchPacket@',
                '(Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/protocol/Packet;)V'),
            transformer: function(method) { return fencePacketDispatch(method, 'dispatchPacket'); }
        },
        'fence_direct_zone_packets': {
            target: target('net.minecraft.network.Connection', 'm_129517_',
                '(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;)V'),
            transformer: function(method) { return fencePacketDispatch(method, 'receivePacket'); }
        },
        // Scope the read-only neighbour view to liquid meshing, including height and flow reads.
        'zone_liquid_mesh': {
            target: target('net.minecraft.client.renderer.block.LiquidBlockRenderer', '@liquidMesh@',
                '(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)@liquidResult@'),
            transformer: function(method) {
                var code = new InsnList();
                var view = 'Lnet/minecraft/world/level/BlockAndTintGetter;';
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new VarInsnNode(Opcodes.ALOAD, 2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/box/ZoneFluidView',
                    'forMeshing', '(' + view + analogArgs + ')' + view, false));
                code.add(new VarInsnNode(Opcodes.ASTORE, 1));
                method.instructions.insert(code);
                return method;
            }
        },
        // Legacy disposable streaming mirrors only. Native box operations share the ordinary world view.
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
            target: target('@weakSignalOwner@', '@weakSignal@', '(' + signalArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, 'signal'); }
        },
        'read_zone_mirror_direct_signal': {
            target: target('@directSignalOwner@', '@directSignal@', '(' + signalArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, 'directSignal'); }
        },
        'read_zone_mirror_analog_signal': {
            target: target('net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase', 'm_60674_',
                '(Lnet/minecraft/world/level/Level;' + analogArgs + ')I'),
            transformer: function(method) { return readMirrorSignal(method, 'analogSignal'); }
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
        // The native compiler supplies both the original block position and the actual
        // buffer/layer. Never infer an origin from the centroid of an offset model.
        'zone_block_geometry': {
            target: target(sections ? 'net.minecraft.client.renderer.chunk.SectionCompiler' : 'net.minecraft.client.renderer.chunk.ChunkRenderDispatcher$RenderChunk$RebuildTask',
                '@meshCompile@', '@meshDescriptor@'),
            transformer: function(method) {
                var dispatcher = 'net/minecraft/client/renderer/block/BlockRenderDispatcher';
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== dispatcher) continue;
                    var block = i.name === 'renderBatched' && i.desc === '@meshBlock@';
                    var fluid = (i.name === 'renderLiquid' || i.name === ASMAPI.mapMethod('@meshFluid@'))
                        && i.desc === '(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/BlockAndTintGetter;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)@liquidResult@';
                    if (!block && !fluid) continue;
                    i.setOpcode(Opcodes.INVOKESTATIC);
                    i.owner = 'com/nobodiiiii/nexus/ZoneTerrainDraw';
                    i.name = block ? 'emitBlock' : 'emitFluid';
                    i.desc = '(L' + dispatcher + ';' + i.desc.substring(1);
                }
                return method;
            }
        },
        'filter_zone_terrain_draw': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_172993_',
                '(Lnet/minecraft/client/renderer/RenderType;' + layerMatrices + ')V'),
            transformer: function(method) {
                var originName = ASMAPI.mapMethod('m_112839_');
                var drawName = ASMAPI.mapMethod('@drawVertexBuffer@');
                var compiledName = ASMAPI.mapMethod('m_112835_');
                var emptyName = ASMAPI.mapMethod('m_112758_');
                var renderer = 'net/minecraft/client/renderer/LevelRenderer';
                var renderChunk = sections ? 'net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection'
                    : 'net/minecraft/client/renderer/chunk/ChunkRenderDispatcher$RenderChunk';
                var compiledChunk = sections ? 'net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection'
                    : 'net/minecraft/client/renderer/chunk/ChunkRenderDispatcher$CompiledChunk';
                var layers = 'Lnet/minecraft/client/renderer/RenderType;';
                var empty = null;
                function previous(node) {
                    var step = node === null ? null : node.getPrevious();
                    while (step !== null && step.getOpcode() < 0) step = step.getPrevious();
                    return step;
                }
                var origin = null;
                var draw = null;
                var clear = null;
                var clearName = ASMAPI.mapMethod('m_173362_');
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL) continue;
                    if (draw !== null && i.owner === 'net/minecraft/client/renderer/ShaderInstance'
                        && (i.name === clearName || i.name === 'clear') && i.desc === '()V') {
                        if (clear !== null) throw new Error('Epoch Nexus: ambiguous section shader cleanup');
                        clear = i;
                    }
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
                    if (i.owner === 'com/mojang/blaze3d/vertex/VertexBuffer' && (i.name === drawName || i.name === '@nativeDraw@')
                        && i.desc === '()V') {
                        if (draw !== null || origin === null) throw new Error('Epoch Nexus: ambiguous native section draw');
                        draw = i;
                    }
                }
                // A renderer can own the entire layer before our transformer runs. The
                // caller still brackets it; never guess at a partially changed VBO loop.
                if (origin === null && draw === null && empty === null) return method;
                if (origin === null || draw === null || empty === null || clear === null) {
                    ASMAPI.log('WARN', 'Epoch Nexus: native terrain layer partially modified by another renderer; skipping per-section filter');
                    return method;
                }
                var compiled = prevCode(prevCode(empty));
                if (compiled === null || compiled.getOpcode() !== Opcodes.INVOKEVIRTUAL || compiled.owner !== renderChunk
                    || (compiled.name !== compiledName && compiled.name !== 'getCompiledChunk')
                    || compiled.desc !== '()L' + compiledChunk + ';') {
                    ASMAPI.log('WARN', 'Epoch Nexus: native section guard input modified by another renderer; skipping per-section filter');
                    return method;
                }
                method.instructions.remove(compiled);
                method.instructions.set(empty, new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTerrainDraw',
                    'skipChunk', '(L' + renderChunk + ';' + layers + ')Z', false));
                method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/ZoneRenderCapture', 'sectionLayer', '()V', false));
                // The native loop is done. Its program, samplers and uniforms
                // are still live, unlike at the caller's afterLayer boundary.
                method.instructions.insertBefore(clear, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/ZoneRenderCapture', 'flushSections', '()V', false));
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
                var axes = 0, coordinates = [];
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'net/minecraft/client/player/LocalPlayer'
                        || i.desc !== '()D') continue;
                    var axis = names.indexOf(String(i.name));
                    if (axis < 0) axis = nativeNames.indexOf(String(i.name));
                    if (axis < 0) continue;
                    if (axes & (1 << axis)) throw new Error('Epoch Nexus: ambiguous native view area coordinate');
                    axes |= 1 << axis;
                    coordinates[axis] = i;
                }
                if (axes === 0) return method;
                if (axes !== 7) throw new Error('Epoch Nexus: missing native view area coordinates');
                for (var axis = 0; axis < 3; ++axis) {
                    var code = new InsnList();
                    code.add(new InsnNode(Opcodes.ICONST_0 + axis));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                        'viewAreaCoordinate', '(DI)D', false));
                    method.instructions.insert(coordinates[axis], code);
                }
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'nexus_window_startup': {
            target: target('com.mojang.blaze3d.platform.Window', '<init>',
                '(Lcom/mojang/blaze3d/platform/WindowEventHandler;Lcom/mojang/blaze3d/platform/ScreenManager;Lcom/mojang/blaze3d/platform/DisplayData;Ljava/lang/String;Ljava/lang/String;)V'),
            transformer: function(method) {
                var supplier = 'Ljava/util/function/LongSupplier;', sites = [];
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!(i instanceof MethodInsnNode) || i.owner !== '@windowOwner@'
                        || i.name !== '@windowMethod@' || !i.desc.endsWith(supplier + ')J')) continue;
                    sites.push(i);
                }
                if (sites.length !== 1) {
                    ASMAPI.log('WARN', 'Epoch Nexus: Forge window handoff modified by another mod (' + sites.length + '); skipping borderless startup monitor hook');
                    return method;
                }
                method.instructions.insertBefore(sites[0], new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/BorderlessWindow',
                    'startupMonitor', '(' + supplier + ')' + supplier, false));
                return method;
            }
        },
        'nexus_window_mode': {
            target: target('com.mojang.blaze3d.platform.Window', 'm_85453_', '()V'),
            transformer: function(method) {
                var api = 'com/nobodiiiii/nexus/BorderlessWindow', glfw = 'org/lwjgl/glfw/GLFW';
                var monitor = 'com/mojang/blaze3d/platform/Monitor', readNodes = [], modeNodes = [], writeNodes = [];
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (!(i instanceof MethodInsnNode)) continue;
                    if (i.owner === glfw && i.name === 'glfwGetWindowMonitor' && i.desc === '(J)J') readNodes.push(i);
                    else if (i.owner === monitor && i.desc === '(Ljava/util/Optional;)Lcom/mojang/blaze3d/platform/VideoMode;') modeNodes.push(i);
                    else if (i.owner === glfw && i.name === 'glfwSetWindowMonitor' && i.desc === '(JJIIIII)V') writeNodes.push(i);
                }
                if (readNodes.length !== 1 || modeNodes.length !== 1 || writeNodes.length !== 2) {
                    ASMAPI.log('WARN', 'Epoch Nexus: Window.setMode modified by another mod ('
                        + readNodes.length + '/' + modeNodes.length + '/' + writeNodes.length + '); skipping borderless fullscreen hook');
                    return method;
                }
                var placement = api + '$Placement', slot = method.maxLocals;
                var args = ['handle', 'monitor', 'x', 'y', 'width', 'height', 'refresh'];
                method.maxLocals = slot + 1;
                var read = new InsnList();
                read.add(new VarInsnNode(Opcodes.ALOAD, 0));
                read.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'previousMonitor',
                    '(JLcom/mojang/blaze3d/platform/Window;)J', false));
                method.instructions.insert(readNodes[0], read);
                // Keep Monitor.getPreferredVidMode intact for fullscreen/video-settings mods.
                var dupMonitor = new InsnList();
                dupMonitor.add(new InsnNode(Opcodes.SWAP));
                dupMonitor.add(new InsnNode(Opcodes.DUP_X1));
                dupMonitor.add(new InsnNode(Opcodes.SWAP));
                method.instructions.insertBefore(modeNodes[0], dupMonitor);
                method.instructions.insert(modeNodes[0], new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'desktopMode',
                    '(L' + monitor + ';Lcom/mojang/blaze3d/platform/VideoMode;)Lcom/mojang/blaze3d/platform/VideoMode;', false));
                for (var w = 0; w < writeNodes.length; w++) {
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
                    method.instructions.insertBefore(writeNodes[w], before);
                    method.instructions.insert(writeNodes[w], after);
                }
                method.maxStack = Math.max(method.maxStack + 1, 9);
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
                    ['net/minecraft/client/renderer/GameRenderer', 'render', 'm_109093_', '(' + frameArgs + ')V',
                        'renderWorld', '(Lnet/minecraft/client/renderer/GameRenderer;' + frameArgs + ')V', Opcodes.INVOKEVIRTUAL],
                    ['com/mojang/blaze3d/systems/RenderSystem', 'limitDisplayFPS', '@limitDisplayFPS@', '(I)V',
                        'limit', '(I)V', Opcodes.INVOKESTATIC],
                    ['com/mojang/blaze3d/pipeline/RenderTarget', 'blitToScreen', 'm_83938_', '(II)V',
                        'present', '(Lcom/mojang/blaze3d/pipeline/RenderTarget;II)V', Opcodes.INVOKEVIRTUAL],
                    ['com/mojang/blaze3d/platform/Window', 'updateDisplay', 'm_85435_', '()V',
                        'swap', '(Lcom/mojang/blaze3d/platform/Window;)V', Opcodes.INVOKEVIRTUAL]
                ];
                var sites = [];
                for (var r = 0; r < rules.length; r++) {
                    var rule = rules[r], mapped = ASMAPI.mapMethod(rule[2]), found = null;
                    for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                        if (i.getOpcode() !== rule[6] || i.owner !== rule[0] || i.desc !== rule[3] ||
                            (i.name !== rule[1] && i.name !== rule[2] && i.name !== mapped)) continue;
                        if (found !== null) throw new Error('Epoch Nexus: ambiguous frame hook ' + rule[1]);
                        found = i;
                    }
                    if (found === null) throw new Error('Epoch Nexus: missing frame hook ' + rule[1]);
                    sites.push(found);
                }
                for (var index = 0; index < sites.length; ++index) {
                    var found = sites[index], rule = rules[index];
                    if (sections) nativeFrameCall(method, found, api);
                    else method.instructions.set(found, new MethodInsnNode(Opcodes.INVOKESTATIC, api, rule[4], rule[5], false));
                }
                return method;
            }
        },
        'sync_zone_listener': {
            target: target('net.minecraft.client.Minecraft', 'm_91383_', '(Z)V'),
            transformer: function(method) {
                var call = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/sounds/SoundManager',
                    'm_120361_', 'updateSource', '(Lnet/minecraft/client/Camera;)V');
                method.instructions.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/ClientAudio', 'listenerCamera',
                    '(Lnet/minecraft/client/Camera;)Lnet/minecraft/client/Camera;', false));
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
                routeOwnedActorBuffers(method, 10, false);
                return fenceZoneAction(method, code, null, Opcodes.RETURN, null);
            }
        },
        'scope_zone_block_entities': {
            target: target('net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher', 'm_112267_',
                '(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V'),
            transformer: function(method) {
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture', 'drawBlockActor',
                    '(Lnet/minecraft/world/level/block/entity/BlockEntity;)Z', false));
                routeOwnedActorBuffers(method, 4, true);
                return fenceZoneAction(method, code, null, Opcodes.RETURN, null);
            }
        },
        'capture_zone_world': {
            target: target('net.minecraft.client.renderer.LevelRenderer', 'm_109599_',
                sections ? '(' + timerType + 'ZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;L@matrix@;L@matrix@;)V'
                : '(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;L@matrix@;)V'),
            transformer: function(method) {
                if (typeof spaceBlockEntities === 'function' && !disabled('space')) spaceBlockEntities(method);
                var cloudsName = ASMAPI.mapMethod('@clouds@'), weatherName = ASMAPI.mapMethod('m_109703_');
                var skyName = ASMAPI.mapMethod('m_202423_'), borderName = ASMAPI.mapMethod('m_173012_');
                var skyArgs = '(' + (sections ? 'L@matrix@;' : 'Lcom/mojang/blaze3d/vertex/PoseStack;')
                    + 'L@matrix@;FLnet/minecraft/client/Camera;ZLjava/lang/Runnable;)V';
                var compiled = ASMAPI.mapMethod('m_202430_'), setup = ASMAPI.mapMethod('m_194338_');
                var renderer = 'net/minecraft/client/renderer/LevelRenderer', api = 'com/nobodiiiii/nexus/ZoneRenderCapture';
                var drawLayer = ASMAPI.mapMethod('m_172993_'), layer = 'Lnet/minecraft/client/renderer/RenderType;';
                var layerArgs = '(' + layer + layerMatrices + ')V';
                var layers = [], sky = [], clouds = [], weather = [], border = [], visibility = [], actorSections = [], begins = [], ends = [], returns = [];
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() === Opcodes.RETURN) returns.push(i);
                    if (i.getOpcode() === Opcodes.LDC) {
                        if (String(i.cst) === 'entities') begins.push(i);
                        if (String(i.cst) === 'destroyProgress') ends.push(i);
                    }
                    if ((i.getOpcode() !== Opcodes.INVOKEVIRTUAL && i.getOpcode() !== Opcodes.INVOKESPECIAL)
                            || i.owner !== renderer) continue;
                    if ((i.name === drawLayer || i.name === 'renderChunkLayer' || i.name === 'renderSectionLayer')
                            && i.desc === layerArgs) layers.push(i);
                    if ((i.name === compiled || i.name === 'isChunkCompiled' || i.name === 'isSectionCompiled')
                            && i.desc === '(Lnet/minecraft/core/BlockPos;)Z') actorSections.push(i);
                    if ((i.name === setup || i.name === 'setupRender')
                            && i.desc === '(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;ZZ)V') visibility.push(i);
                    if ((i.name === skyName || i.name === 'renderSky') && i.desc === skyArgs) sky.push(i);
                    if ((i.name === cloudsName || i.name === 'renderClouds')
                            && i.desc === (sections ? '(Lcom/mojang/blaze3d/vertex/PoseStack;L@matrix@;L@matrix@;FDDD)V'
                                : '(Lcom/mojang/blaze3d/vertex/PoseStack;L@matrix@;FDDD)V')) clouds.push(i);
                    if ((i.name === weatherName || i.name === 'renderSnowAndRain')
                            && i.desc === '(Lnet/minecraft/client/renderer/LightTexture;FDDD)V') weather.push(i);
                    if ((i.name === borderName || i.name === 'renderWorldBorder')
                            && i.desc === '(Lnet/minecraft/client/Camera;)V') border.push(i);
                }
                // Validate the complete group before editing. The executed branch and its
                // actual RenderTypes are checked separately for each captured scene.
                var insns = method.instructions;
                if (visibility.length !== 1 || begins.length !== 1 || ends.length !== 1 || returns.length === 0
                        || layers.length === 0 || insns.indexOf(visibility[0]) >= insns.indexOf(layers[0])
                        || insns.indexOf(layers[0]) >= insns.indexOf(begins[0]) || insns.indexOf(begins[0]) >= insns.indexOf(ends[0])
                        || insns.indexOf(ends[0]) >= insns.indexOf(layers[layers.length-1]))
                    throw new Error('Epoch Nexus: missing or unordered setup / opaque / actors / translucent / return stages in LevelRenderer.renderLevel');
                if (sky.length !== 1 || clouds.length !== (sections ? 1 : 2) || weather.length !== 2 || border.length !== 2)
                    ASMAPI.log('ERROR', 'Epoch Nexus: unexpected LevelRenderer.renderLevel environment calls: sky='
                        + sky.length + ', clouds=' + clouds.length + ', weather=' + weather.length + ', border=' + border.length);
                if (actorSections.length === 0)
                    ASMAPI.log('WARN', 'Epoch Nexus: missing native actor visibility calls in LevelRenderer.renderLevel');
                var residency = new InsnList();
                residency.add(new VarInsnNode(Opcodes.ALOAD, 0));
                residency.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'retainSpecialSections', '(L'+renderer+';)V', false));
                insns.insert(visibility[0], residency);
                insns.insertBefore(begins[0], new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'beginActors', '()V', false));
                insns.insertBefore(ends[0], new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'endActors', '()V', false));
                // Save the evaluated arguments above RenderType. The layer can originate
                // from a local, a field or any expression. Nothing is evaluated twice.
                var types = Java.type('org.objectweb.asm.Type').getArgumentTypes(layerArgs);
                var base = method.maxLocals, slots = [];
                for (var a = 1; a < types.length; a++) {
                    slots[a] = method.maxLocals;
                    method.maxLocals += types[a].getSize();
                }
                for (var l = 0; l < layers.length; l++) {
                    var before = new InsnList();
                    for (var s = types.length - 1; s > 0; s--)
                        before.add(new VarInsnNode(types[s].getOpcode(Opcodes.ISTORE), slots[s]));
                    before.add(new InsnNode(Opcodes.DUP));
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'beforeLayer', '(' + layer + ')V', false));
                    for (var t = 1; t < types.length; t++)
                        before.add(new VarInsnNode(types[t].getOpcode(Opcodes.ILOAD), slots[t]));
                    insns.insertBefore(layers[l], before);
                    insns.insert(layers[l], new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'afterLayer', '()V', false));
                }
                for (var p = 0; p < actorSections.length; p++) {
                    var savePos = new InsnList(), checkVisible = new InsnList();
                    savePos.add(new InsnNode(Opcodes.DUP));
                    savePos.add(new VarInsnNode(Opcodes.ASTORE, base));
                    checkVisible.add(new VarInsnNode(Opcodes.ALOAD, base));
                    checkVisible.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'actorSectionVisible', '(ZLnet/minecraft/core/BlockPos;)Z', false));
                    insns.insertBefore(actorSections[p], savePos);
                    insns.insert(actorSections[p], checkVisible);
                }
                // Scope the decision to these world calls. Keep the caller's fog, weather target,
                // render-stage events and cleanup intact, including both transparency paths.
                function environment(site, late) {
                    var draw = new LabelNode(), done = new LabelNode(), before = new InsnList();
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'drawEnvironment', '()Z', false));
                    before.add(new JumpInsnNode(Opcodes.IFNE, draw));
                    var args = Java.type('org.objectweb.asm.Type').getArgumentTypes(site.desc);
                    for (var j = args.length - 1; j >= 0; --j)
                        before.add(new InsnNode(args[j].getSize() === 2 ? Opcodes.POP2 : Opcodes.POP));
                    before.add(new InsnNode(Opcodes.POP));
                    // The scene boundary must execute once even when this draw is omitted.
                    if (late) before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'beforeBackgroundEffects', '()V', false));
                    before.add(new JumpInsnNode(Opcodes.GOTO, done));
                    before.add(draw);
                    if (late) before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'beforeBackgroundEffects', '()V', false));
                    insns.insertBefore(site, before);
                    insns.insert(site, done);
                }
                sky.concat(border).forEach(function(site) { environment(site, false); });
                clouds.concat(weather).forEach(function(site) { environment(site, true); });
                for (var r = 0; r < returns.length; r++) {
                    var finish = new InsnList();
                    if (sections) {
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 6));
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 3));
                        finish.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneNativeCamera',
                            'finish', '(L@matrix@;' + timerType + 'Lnet/minecraft/client/Camera;)V', false));
                    } else {
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        finish.add(new VarInsnNode(Opcodes.FLOAD, 2));
                        finish.add(new VarInsnNode(Opcodes.ALOAD, 6));
                        finish.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                            'endNativeWorld', '(Lcom/mojang/blaze3d/vertex/PoseStack;FLnet/minecraft/client/Camera;)V', false));
                    }
                    insns.insertBefore(returns[r], finish);
                }
                method.maxStack = Math.max(method.maxStack+1, 4);
                var scope = new InsnList();
                scope.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneRenderCapture',
                    'beginNativeWorld', '()Z', false));
                return fenceZoneAction(method, scope, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneRenderCapture$NativeWorldPass;');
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
            target: target('net.minecraft.client.renderer.GameRenderer', 'm_109093_', '(' + frameArgs + ')V'),
            transformer: function(method) {
                var glClear = ASMAPI.mapMethod('m_69421_');
                var firstClear = null, worldGate = null, returns = [];
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    // GameRenderer tests the level flag twice. Only the first test guards
                    // renderLevel and post-processing. Leave the native GUI pass untouched.
                    var prevLoad = prevCode(i);
                    if (!firstClear && i.getOpcode() === Opcodes.IFEQ && prevLoad !== null && prevLoad.getOpcode() === Opcodes.ILOAD
                            && prevLoad.var === (sections ? 2 : 4)) {
                        var block = i.getNext();
                        while (block !== null && block !== i.label && block.getOpcode() !== Opcodes.IFNULL)
                            block = block.getNext();
                        var prevField = block === null ? null : prevCode(block);
                        if (block !== null && block !== i.label && block.label === i.label
                                && prevField !== null && prevField.getOpcode() === Opcodes.GETFIELD
                                && prevField.desc === 'Lnet/minecraft/client/multiplayer/ClientLevel;') {
                            if (worldGate !== null) throw new Error('Epoch Nexus: ambiguous native world/GUI split');
                            worldGate = i;
                        }
                    }
                    if (!firstClear && i.getOpcode() === Opcodes.INVOKESTATIC && i.owner === 'com/mojang/blaze3d/systems/RenderSystem'
                        && (i.name === 'clear' || i.name === glClear || i.name === 'm_69421_') && i.desc === '(IZ)V') {
                        var mask = i.getPrevious();
                        while (mask !== null && mask.getOpcode() < 0) mask = mask.getPrevious();
                        if (mask !== null) mask = mask.getPrevious(); // skip the platform-error boolean
                        while (mask !== null && mask.getOpcode() < 0) mask = mask.getPrevious();
                        if (mask === null || mask.getOpcode() !== Opcodes.SIPUSH || mask.operand !== 256) continue;
                        firstClear = i;
                    }
                    if (i.getOpcode() === Opcodes.RETURN) returns.push(i);
                }
                if (!firstClear || !returns.length) throw new Error('Epoch Nexus: missing native GUI render phase');
                if (!worldGate) throw new Error('Epoch Nexus: missing native world/GUI split');
                var api = 'com/nobodiiiii/nexus/ZoneFramePresenter';
                method.instructions.insertBefore(worldGate, new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'drawLevel', '(Z)Z', false));
                method.instructions.insertBefore(firstClear, new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'beginScreen', '()V', false));
                returns.forEach(function(site) {
                    method.instructions.insertBefore(site, new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'endScreen', '()V', false));
                });
                return method;
            }
        },
        'share_zone_world_projection': {
            target: target('net.minecraft.client.renderer.GameRenderer', 'm_109089_', '(FJLcom/mojang/blaze3d/vertex/PoseStack;)V'),
            transformer: function(method) {
                var matrix = 'L@matrix@;';
                var api = 'com/nobodiiiii/nexus/ZoneNativeCamera';
                var projection = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/renderer/GameRenderer',
                    '@projection@', 'resetProjectionMatrix', '('+matrix+')V');
                var frustum = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/client/renderer/LevelRenderer',
                    '@prepareFrustum@', 'prepareCullFrustum', '(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/world/phys/Vec3;'+matrix+')V');
                var local = prevCode(projection);
                if (local === null || local.getOpcode() !== Opcodes.ALOAD || method.instructions.indexOf(projection) >= method.instructions.indexOf(frustum))
                    throw new Error('Epoch Nexus: missing world projection before frustum');
                var shared = new InsnList();
                shared.add(new VarInsnNode(Opcodes.ALOAD, 4));
                shared.add(new VarInsnNode(Opcodes.ALOAD, local.var));
                shared.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'align', '(Lcom/mojang/blaze3d/vertex/PoseStack;'+matrix+')V', false));
                shared.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'projection', '('+matrix+')'+matrix, false));
                method.instructions.insertBefore(projection, new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'projection', '('+matrix+')'+matrix, false));
                method.instructions.insertBefore(frustum, shared);
                method.maxStack = Math.max(method.maxStack, 6);
                return method;
            }
        },
        'zone_observer_spawn': {
            target: target('net.minecraft.server.level.ServerPlayer', '@observerSpawn@', '@observerSpawnDescriptor@'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession', 'needsSpawnSearch',
                    '(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/server/level/ServerLevel;)Z', false));
                // Forge already placed the player at the shared spawn in Player.<init>.
                // NeoForge asks for the position to pass to its own moveTo call.
                var returnsPos = method.desc.indexOf(')V') < 0;
                return fenceZoneAction(method, gate, returnsPos ? new VarInsnNode(Opcodes.ALOAD, 2) : null,
                    returnsPos ? Opcodes.ARETURN : Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneObserverSession$NativeObserverSpawnFence;');
            }
        },
        'freeze_zone_observer_player_tick': {
            target: target('net.minecraft.server.level.ServerPlayer', 'm_9240_', '()V'),
            transformer: function(method) {
                var site = uniqueCall(method, Opcodes.INVOKESPECIAL, 'net/minecraft/world/entity/player/Player',
                    'm_8119_', 'tick', '()V');
                bracketScope(method, site, terrain, 'beginPlayerScope',
                    '(Lnet/minecraft/server/level/ServerPlayer;)Ljava/lang/Runnable;', terrain, 'endScope', 0);
                // The connection also drives doTick outside the level loop.
                // Keep the shared observer/save authorization independent.
                var admission = new InsnList();
                admission.add(new VarInsnNode(Opcodes.ALOAD, 0));
                admission.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession',
                    'permitsPlayerTick', '(Lnet/minecraft/server/level/ServerPlayer;)Z', false));
                fenceZoneAction(method, admission, null, Opcodes.RETURN, null);
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneObserverSession', 'permitsSimulation',
                    '(Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, gate, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneObserverSession$NativeObserverTickFence;');
            }
        },
        'actor_player_move': {
            target: target('net.minecraft.server.network.ServerGamePacketListenerImpl', 'm_7185_',
                '(Lnet/minecraft/network/protocol/game/ServerboundMovePlayerPacket;)V'),
            transformer: function(method) {
                return terrainDispatch(method, 'net/minecraft/server/level/ServerPlayer', 'm_6478_', 'move',
                    '(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V', 'movePlayer');
            }
        },
        'actor_observer_hurt': {
            target: target('net.minecraft.server.level.ServerPlayer', 'm_6469_',
                '(Lnet/minecraft/world/damagesource/DamageSource;F)Z'),
            transformer: function(method) {
                var resume = new LabelNode(), code = new InsnList(), temp = method.maxLocals++;
                code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                code.add(new VarInsnNode(Opcodes.FLOAD, 2));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'companionHurt',
                    '(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/damagesource/DamageSource;F)I', false));
                code.add(new VarInsnNode(Opcodes.ISTORE, temp));
                code.add(new VarInsnNode(Opcodes.ILOAD, temp));
                code.add(new JumpInsnNode(Opcodes.IFLT, resume));
                code.add(new VarInsnNode(Opcodes.ILOAD, temp));
                code.add(new InsnNode(Opcodes.IRETURN));
                code.add(resume);
                if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
                method.instructions.insert(code);
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
            }
        },
        'actor_companion_effects': {
            target: target('net.minecraft.world.entity.LivingEntity', 'm_21217_', '()V'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.RETURN) continue;
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'afterTickEffects',
                        '(Lnet/minecraft/world/entity/LivingEntity;)V', false));
                    method.instructions.insertBefore(n, code);
                    count++;
                }
                if (count === 0) throw new Error('Epoch Nexus: missing LivingEntity.tickEffects return');
                method.maxStack = Math.max(method.maxStack, 2);
                return method;
            }
        },
        'actor_companion_clear': {
            target: target('net.minecraft.world.entity.LivingEntity', 'm_21219_', '()Z'),
            transformer: function(method) {
                var count = 0;
                for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                    if (n.getOpcode() !== Opcodes.IRETURN) continue;
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'afterRemoveAllEffects',
                        '(ZLnet/minecraft/world/entity/LivingEntity;)Z', false));
                    method.instructions.insertBefore(n, code);
                    count++;
                }
                if (count === 0) throw new Error('Epoch Nexus: missing LivingEntity.removeAllEffects return');
                method.maxStack = Math.max(method.maxStack, 3);
                return method;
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
                if (typeof spaceSupportTick === 'function' && !disabled('space')) spaceSupportTick(method);
                terrainDispatch(method,'net/minecraft/world/entity/Entity','m_8119_','tick','()V','tickMob');
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canTickEntity',
                    '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)Z', false));
                return fenceZoneAction(method, gate, null, Opcodes.RETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeEntityFence;');
            }
        },
        'hold_native_scheduled_ticks': {
            target: {type:'CLASS','name':'net.minecraft.server.level.ServerLevel'},
            transformer: function(node) {
                var sites = [], method = null;
                var tick = '(JILjava/util/function/BiConsumer;)V';
                var api = 'com/nobodiiiii/nexus/NativeTickFence', callType = api + '$Call';
                for (var n = 0; n < node.methods.size(); n++) {
                    var candidate = node.methods.get(n);
                    if (candidate.desc !== '(Ljava/util/function/BooleanSupplier;)V') continue;
                    for (var i = candidate.instructions.getFirst(); i !== null; i = i.getNext()) {
                        if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'net/minecraft/world/ticks/LevelTicks'
                                || i.desc !== tick) continue;
                        if (method !== null && method !== candidate)
                            throw new Error('Epoch Nexus: disjoint block and fluid scheduler calls');
                        method = candidate;
                        sites.push(i);
                    }
                }
                if (sites.length !== 2) throw new Error('Epoch Nexus: expected block and fluid scheduler calls, got ' + sites.length);
                var admission = new InsnList();
                admission.add(new VarInsnNode(Opcodes.ALOAD, 0));
                admission.add(new VarInsnNode(Opcodes.ALOAD, 1));
                admission.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZonePause', 'tickLevel',
                    '(Lnet/minecraft/server/level/ServerLevel;Ljava/util/function/BooleanSupplier;)Z', false));
                fenceZoneAction(method, admission, null, Opcodes.RETURN, null);
                var slot = method.maxLocals++;
                for (var k = 0; k < sites.length; k++) {
                    var before = new InsnList();
                    before.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, api, 'prepare',
                        '(Lnet/minecraft/world/ticks/LevelTicks;JILjava/util/function/BiConsumer;Lnet/minecraft/server/level/ServerLevel;)L' + callType + ';', false));
                    before.add(new VarInsnNode(Opcodes.ASTORE, slot));
                    before.add(new VarInsnNode(Opcodes.ALOAD, slot));
                    before.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, callType, 'scheduler', '()Lnet/minecraft/world/ticks/LevelTicks;', false));
                    before.add(new VarInsnNode(Opcodes.ALOAD, slot));
                    before.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, callType, 'now', '()J', false));
                    before.add(new VarInsnNode(Opcodes.ALOAD, slot));
                    before.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, callType, 'count', '()I', false));
                    before.add(new VarInsnNode(Opcodes.ALOAD, slot));
                    before.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, callType, 'task', '()Ljava/util/function/BiConsumer;', false));
                    protectCall(method, sites[k], before, function(after) {
                        after.add(new VarInsnNode(Opcodes.ALOAD, slot));
                        after.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, callType, 'finish', '()V', false));
                    });
                }
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeSchedulerFence;', true).visitEnd();
                return node;
            }
        },
        'filter_zone_column_ticks': {
            target: target('net.minecraft.server.level.ServerLevel', 'm_183438_', '(J)Z'),
            transformer: function(method) {
                var count = 0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.IRETURN) continue;
                    var gate = new InsnList();
                    gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'nativeTickEntered', '()V', false));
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
                    var nextCmp = nextCode(i);
                    if (i.getOpcode()===Opcodes.SIPUSH && i.operand===441 && nextCmp!==null &&
                        (nextCmp.getOpcode()===Opcodes.IF_ICMPEQ || nextCmp.getOpcode()===Opcodes.IF_ICMPNE)) comparison=nextCmp;
                }
                // Keep both vanilla operations together when another mod changes the preload loop.
                if (ticket===null || comparison===null) {
                    ASMAPI.log('WARN', 'Epoch Nexus: spawn preload loop modified by another mod; skipping spawn preload limit');
                    return method;
                }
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
        'project_entity_page_before_registration': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.entity.PersistentEntitySectionManager'},
            transformer: function(node) {
                var page='net/minecraft/world/level/entity/ChunkEntities', match=null, site=null;
                for(var m=0;m<node.methods.size();m++) {
                    var method=node.methods.get(m);
                    if(method.desc!=='()V')continue;
                    for(var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                        if(i.getOpcode()!==Opcodes.INVOKEVIRTUAL || i.owner!==page || i.desc!=='()Ljava/util/stream/Stream;')continue;
                        if (site !== null) throw new Error('Epoch Nexus: ambiguous native entity registration');
                        match=method;
                        site=i;
                    }
                }
                if (site === null) throw new Error('Epoch Nexus: missing native entity registration');
                var extra=new InsnList();
                extra.add(new VarInsnNode(Opcodes.ALOAD,0));
                extra.add(call('objectLoad','(L'+page+';Ljava/lang/Object;)L'+page+';'));
                match.instructions.insertBefore(site,extra);
                match.maxStack++;
                return node;
            }
        },
        'capture_entity_page_before_native_save': {
            target: {type:'CLASS', 'name':'net.minecraft.world.level.chunk.storage.EntityStorage'},
            transformer: function(node) {
                var level='Lnet/minecraft/server/level/ServerLevel;', page='Lnet/minecraft/world/level/entity/ChunkEntities;';
                var field=null, candidates=[], save=null;
                for(var n=0;n<node.fields.size();n++) {
                    var candidate=node.fields.get(n);
                    if((candidate.access & Opcodes.ACC_STATIC)!==0 || candidate.desc!==level) continue;
                    if(candidate.name==='level' || candidate.name==='f_156538_') { field=candidate.name; break; }
                    candidates.push(candidate.name);
                }
                if(field===null && candidates.length===1) field=candidates[0];
                if(field===null)throw new Error('Epoch Nexus: native entity world unavailable');
                for(var m=0;m<node.methods.size();m++) {
                    var method=node.methods.get(m);
                    if ((method.access & Opcodes.ACC_STATIC)!==0 || method.desc!=='('+page+')V') continue;
                    if (save!==null) throw new Error('Epoch Nexus: ambiguous native entity storage method');
                    save=method;
                }
                if (save===null) throw new Error('Epoch Nexus: missing native entity storage method');
                var extra=new InsnList();
                extra.add(new VarInsnNode(Opcodes.ALOAD,0));
                extra.add(new FieldInsnNode(Opcodes.GETFIELD,node.name,field,level));
                extra.add(new VarInsnNode(Opcodes.ALOAD,1));
                extra.add(call('objectSave','('+level+page+')V'));
                save.instructions.insert(extra);
                save.maxStack=Math.max(save.maxStack,2);
                return node;
            }
        },
        'apply_authority_before_chunk_activation': {
            target: target('net.minecraft.world.level.chunk.storage.ChunkSerializer', 'm_188230_',
                '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/ai/village/poi/PoiManager;'
                + (sections ? 'Lnet/minecraft/world/level/chunk/storage/RegionStorageInfo;' : '') + 'Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;'),
            transformer: function(method) { var entry = new InsnList();
                // The heightmap reconstructed during deserialization belongs to this
                // native chunk. Never fill it with another server's block states.
                var site = uniqueCall(method, Opcodes.INVOKESTATIC, 'net/minecraft/world/level/levelgen/Heightmap',
                    'm_64256_', 'primeHeightmaps', '(Lnet/minecraft/world/level/chunk/ChunkAccess;Ljava/util/Set;)V');
                var exit = method.instructions.getFirst();
                while (exit !== null && exit.getOpcode() !== Opcodes.ARETURN) exit = exit.getNext();
                if (exit === null) throw new Error('Epoch Nexus: missing decoded chunk return');
                var rawSlot = method.maxLocals++, before = new InsnList();
                before.add(new InsnNode(Opcodes.SWAP));
                before.add(new InsnNode(Opcodes.DUP_X1));
                before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'beginRawHeightmaps',
                    '(Lnet/minecraft/world/level/chunk/ChunkAccess;)Lcom/nobodiiiii/nexus/ZoneWorld;', false));
                before.add(new VarInsnNode(Opcodes.ASTORE, rawSlot));
                protectCall(method, site, before, function(after) {
                    after.add(new VarInsnNode(Opcodes.ALOAD, rawSlot));
                    after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'endRaw', '(Lcom/nobodiiiii/nexus/ZoneWorld;)V', false));
                });
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeHeightmapFence;', true).visitEnd();
                entry.add(new VarInsnNode(Opcodes.ALOAD,0)); entry.add(new VarInsnNode(Opcodes.ALOAD, sections ? 3 : 2)); entry.add(new VarInsnNode(Opcodes.ALOAD, sections ? 4 : 3));
                entry.add(call('objectTags','(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)V'));
                method.instructions.insert(entry);
                if (generation) {
                    prependQuery(method, 'decode', '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;'
                        + 'Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;',
                        [0, sections ? 3 : 2, sections ? 4 : 3], false, generation);
                    method.visitAnnotation('Lcom/nobodiiiii/nexus/ModernGeneration$ReadCarrier;', true).visitEnd();
                }
                return afterReturns(method, function() {
                var list = new InsnList();
                list.add(new VarInsnNode(Opcodes.ALOAD, 0)); list.add(new VarInsnNode(Opcodes.ALOAD, sections ? 3 : 2)); list.add(new VarInsnNode(Opcodes.ALOAD, sections ? 4 : 3));
                list.add(call('decoded', '(Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;'));
                if (generation) {
                    list.add(new VarInsnNode(Opcodes.ALOAD, sections ? 4 : 3));
                    list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, 'loaded',
                        '(Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/ProtoChunk;',false));
                }
                return list;
            }); }
        },
        'persist_projection_with_native_chunk': {
            target: target('net.minecraft.world.level.chunk.storage.ChunkSerializer', 'm_63454_', '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;'),
            transformer: function(method) {
                afterReturns(method, function() {
                    var list = new InsnList(); list.add(new VarInsnNode(Opcodes.ALOAD, 0)); list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    list.add(call('encoded', '(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;'));
                    if (generation) {
                        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        list.add(new VarInsnNode(Opcodes.ALOAD, 1));
                        list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, 'saved',
                            '(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;',false));
                    }
                    return list;
                });
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeChunkSave;', true).visitEnd();
                return method;
            }
        },
        // Incremental updates must carry the same local states as full chunks.
        'sync_zone_block_update': {
            target: target('net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket','<init>',
                '('+reader+viewPos+')V'),
            transformer: function(method) { return packetBlock(method,false); }
        },
        'sync_zone_section_update': {
            target: target('net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket','<init>',
                '(Lnet/minecraft/core/SectionPos;Lit/unimi/dsi/fastutil/shorts/ShortSet;Lnet/minecraft/world/level/chunk/LevelChunkSection;'
                + (typeof sectionUpdateFlag === 'string' ? sectionUpdateFlag : '') + ')V'),
            transformer: function(method) {
                return terrainDispatch(method,'net/minecraft/world/level/chunk/LevelChunkSection',
                    'm_62982_','getBlockState','(III)'+stateType,'packetBlock');
            }
        },
        'sync_zone_written_block': {
            target: target('net.minecraft.world.level.Level','markAndNotifyBlock',
                '('+viewPos+'Lnet/minecraft/world/level/chunk/LevelChunk;'+stateType+stateType+'II)V'),
            transformer: function(method) {
                return terrainDispatch(method,'net/minecraft/world/level/Level',
                    'm_8055_','getBlockState','('+viewPos+')'+stateType,'writtenBlock');
            }
        },
        // Keep the native masks, light packet and broadcast order. Only the light query
        // asks the player provider to restrict its result to the tracking border.
        'sync_zone_boundary_light': {
            target: target('net.minecraft.server.level.ChunkHolder', 'm_140054_',
                '(Lnet/minecraft/world/level/chunk/LevelChunk;)V'),
            transformer: function(method) {
                if (typeof broadcastLight === 'function') {
                    broadcastLight(method);
                    method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeLightTracking;', true).visitEnd();
                    return packetBlock(method,true);
                }
                var players = ASMAPI.mapMethod('m_183262_'), flag = null;
                var recipients=0;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.INVOKEINTERFACE
                            || i.owner !== 'net/minecraft/server/level/ChunkHolder$PlayerProvider'
                            || (i.name !== players && i.name !== 'getPlayers')
                            || i.desc !== '(Lnet/minecraft/world/level/ChunkPos;Z)Ljava/util/List;') continue;
                    var argument = prevCode(i);
                    if (typeof spaceViewers === 'function' && !disabled('space')) spaceViewers(method,i);
                    recipients++;
                    if (argument === null || argument.getOpcode() !== Opcodes.ICONST_1) continue;
                    if (flag !== null) throw new Error('Epoch Nexus: ambiguous light tracking border');
                    flag = argument;
                }
                if (flag === null) throw new Error('Epoch Nexus: missing light tracking border');
                if (typeof spaceViewers === 'function' && recipients!==2)
                    throw new Error('Epoch Nexus: unexpected chunk broadcast recipients '+recipients);
                method.instructions.insertBefore(flag,new VarInsnNode(Opcodes.ALOAD,1));
                method.instructions.set(flag,new MethodInsnNode(Opcodes.INVOKESTATIC,
                    'com/nobodiiiii/nexus/ZoneTicketManager','borderOnlyLight',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;)Z',false));
                method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeLightTracking;', true).visitEnd();
                // The single-change branch resolves its state before packet construction.
                return packetBlock(method,true);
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
                return fenceZoneAction(method, gate, remoteTile(), Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeTileLookupFence;');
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
                '(Lnet/minecraft/world/level/Level;' + (sections ? viewPos + stateType : '') + 'DDD)Lnet/minecraft/world/Container;'),
            transformer: function(method) {
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.DLOAD, sections ? 3 : 1));
                gate.add(new VarInsnNode(Opcodes.DLOAD, sections ? 5 : 3));
                gate.add(new VarInsnNode(Opcodes.DLOAD, sections ? 7 : 5));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canReadContainer',
                    '(Lnet/minecraft/world/level/Level;DDD)Z', false));
                method.maxStack = Math.max(method.maxStack, 7);
                return fenceZoneAction(method, gate, new InsnNode(Opcodes.ACONST_NULL), Opcodes.ARETURN, 'Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeContainerLookupFence;');
            }
        },
        'track_direct_block_mutations': {
            target: target('net.minecraft.world.level.chunk.LevelChunk', 'm_6978_', '(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;'),
            transformer: function(method) {
                if (generation) {
                    var place = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/block/state/BlockState',
                        'm_60696_', 'onPlace', '(Lnet/minecraft/world/level/Level;'+viewPos+stateType+'Z)V');
                    method.instructions.set(place,new MethodInsnNode(Opcodes.INVOKESTATIC,
                        'com/nobodiiiii/nexus/box/BlockBoxMigrator','onPlace','('+stateType+place.desc.substring(1),false));
                }
                afterReturns(method, function() {
                    var list = new InsnList();
                    list.add(new VarInsnNode(Opcodes.ALOAD,0)); list.add(new VarInsnNode(Opcodes.ALOAD,1)); list.add(new VarInsnNode(Opcodes.ALOAD,2));
                    list.add(call('blockChanged','(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/level/block/state/BlockState;')); return list;
                });
                prependQuery(method,'chunkWrite',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;'+viewPos+stateType+'Z)Lcom/nobodiiiii/nexus/box/NativeBlockAccess$ChunkResult;',
                    [0,1,2,-3],false);
                var gate = new InsnList();
                gate.add(new VarInsnNode(Opcodes.ALOAD, 0));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
                gate.add(new VarInsnNode(Opcodes.ALOAD, 2));
                gate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager', 'canMutate',
                    '(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z', false));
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
    var getter = 'world.level.', chunk = getter+'chunk.LevelChunk', level = getter+'Level';
    var path = getter+'PathNavigationRegion', base = getter+'block.state.BlockBehaviour$BlockStateBase';
    var fluidState = 'Lnet/minecraft/world/level/material/FluidState;';
    var lightLayer = 'Lnet/minecraft/world/level/LightLayer;', motion = 'Lnet/minecraft/world/level/pathfinder/PathComputationType;';
    function addReads(owner, suffix) {
        // On NeoForge, attach to the final Level / LevelChunk method bodies
        // during Mixin's injection pass, after whole-method replacements.
        if (!sections || owner === path)
            hooks['terrain_state_'+suffix] = terrainQuery(owner,'m_8055_','('+viewPos+')'+stateType,
                'block','('+obj+viewPos+')'+stateType,[0,1],false);
        hooks['terrain_fluid_'+suffix] = terrainQuery(owner,'m_6425_','('+viewPos+')'+fluidState,
            'liquid','('+obj+viewPos+')'+fluidState,[0,1],false);
        if (owner !== chunk) hooks['terrain_column_'+suffix] = terrainQuery(owner,'m_7925_','(II)'+reader,
            'collisionChunk','('+obj+'II)'+reader,[0,-1,-2],false);
    }
    addReads(level,'world');
    addReads(chunk,'chunk');
    addReads(path,'path');
    // One try/finally around the native iterator step. All reads and shape
    // callbacks stay in the original loop, including its early returns.
    hooks.collision_scan = {
        target:target('net.minecraft.world.level.BlockCollisions','computeNext',
            '()'+(typeof collisionResult === 'string' ? collisionResult : 'Ljava/lang/Object;')),
        transformer:function(method) {
            var Label=Java.type('org.objectweb.asm.tree.LabelNode');
            var Jump=Java.type('org.objectweb.asm.tree.JumpInsnNode');
            var Catch=Java.type('org.objectweb.asm.tree.TryCatchBlockNode');
            var scope='Lcom/nobodiiiii/nexus/ZoneWorld;', access='Lnet/minecraft/world/level/CollisionGetter;';
            var start=new Label(), done=new Label(), failed=new Label(), field=null, exits=[];
            for (var op=method.instructions.getFirst(); op!==null; op=op.getNext()) {
                if (op.getOpcode()===Opcodes.GETFIELD && op.desc===access && op.owner==='net/minecraft/world/level/BlockCollisions') {
                    if (field && field.name!==op.name) throw new Error('Ambiguous native collision iterator access');
                    field=op;
                }
                if (op.getOpcode()===Opcodes.ARETURN) exits.push(op);
            }
            if (!field || !exits.length) throw new Error('Missing native collision iterator access or return');
            exits.forEach(function(site) { method.instructions.set(site,new Jump(Opcodes.GOTO,done)); });
            var slot=method.maxLocals++, head=new InsnList();
            head.add(new VarInsnNode(Opcodes.ALOAD,0));
            head.add(new FieldInsnNode(Opcodes.GETFIELD,field.owner,field.name,field.desc));
            head.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'beginCollisionScan','('+access+')'+scope,false));
            head.add(new VarInsnNode(Opcodes.ASTORE,slot));
            head.add(start);
            method.instructions.insert(head);
            function finish(label,opcode) {
                method.instructions.add(label);
                method.instructions.add(new VarInsnNode(Opcodes.ALOAD,slot));
                method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'endCollisionScan','('+scope+')V',false));
                method.instructions.add(new InsnNode(opcode));
            }
            finish(done,Opcodes.ARETURN);
            finish(failed,Opcodes.ATHROW);
            method.tryCatchBlocks.add(new Catch(start,done,failed,null));
            method.maxStack=Math.max(2,method.maxStack);
            return method;
        }
    };
    var nativeSection = getter+'chunk.LevelChunkSection', palette = getter+'chunk.PalettedContainer';
    var counter = 'Lnet/minecraft/world/level/chunk/PalettedContainer$CountConsumer;';
    var predicate = 'Ljava/util/function/Predicate;', consumer = 'Ljava/util/function/Consumer;';
    var heights = 'Lnet/minecraft/world/level/levelgen/Heightmap$Types;';
    hooks.terrain_section = terrainQuery(nativeSection,'m_62982_','(III)'+stateType,
        'sectionBlock','('+obj+'III)'+stateType,[0,-1,-2,-3],false);
    hooks.terrain_section_fluid = terrainQuery(nativeSection,'m_63007_','(III)'+fluidState,
        'sectionFluid','('+obj+'III)'+fluidState,[0,-1,-2,-3],false);
    hooks.terrain_section_empty = terrainQuery(nativeSection,'m_188008_','()Z',
        'sectionEmpty','('+obj+')I',[0],true);
    hooks.terrain_section_write = terrainQuery(nativeSection,'m_62991_','(III'+stateType+'Z)'+stateType,
        'sectionWrite','('+obj+'III'+stateType+'Z)'+stateType,[0,-1,-2,-3,4,-5],false);
    hooks.terrain_palette_read = terrainQuery(palette,'m_63087_','(III)'+obj,
        'sectionBlock','('+obj+'III)'+stateType,[0,-1,-2,-3],false);
    hooks.terrain_palette_matches = terrainQuery(palette,'m_63109_','('+predicate+')Z',
        'paletteMatches','('+obj+predicate+')I',[0,1],true);
    hooks.terrain_palette_exchange = terrainQuery(palette,'m_63096_','(I'+obj+')'+obj,
        'paletteWrite','('+obj+'I)'+stateType,[0,-1],false);
    // Forward the public operation before acquiring a local palette lock.
    // Keep the indexed storage fences for native internal writes.
    var exchangeArgs = '(III'+obj+')', paletteArgs = '('+obj+'III'+obj+')';
    hooks.block_access_palette_exchange = terrainQuery(palette,'m_63091_',exchangeArgs+obj,
        'paletteExchange',paletteArgs+stateType,[0,-1,-2,-3,4],false);
    hooks.block_access_palette_unchecked = terrainQuery(palette,'m_63127_',exchangeArgs+obj,
        'paletteUnchecked',paletteArgs+stateType,[0,-1,-2,-3,4],false);
    hooks.block_access_palette_set = {target:target('net.minecraft.'+palette,'m_156470_',exchangeArgs+'V'),
        transformer:function(method) {
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            for (var i = 1; i <= 3; i++) code.add(new VarInsnNode(Opcodes.ILOAD,i));
            code.add(new VarInsnNode(Opcodes.ALOAD,4));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'paletteSet',paletteArgs+'Z',false));
            method.maxStack = Math.max(method.maxStack,5);
            return fenceZoneAction(method,code,null,Opcodes.RETURN,null);
        }};
    function paletteAction(srg,desc,name,parameter) {
        return {target:target('net.minecraft.'+palette,srg,desc),transformer:function(method) {
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            code.add(new VarInsnNode(parameter==='I' ? Opcodes.ILOAD : Opcodes.ALOAD,1));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,name,'('+obj+parameter+')Z',false));
            return fenceZoneAction(method,code,null,Opcodes.RETURN,null);
        }};
    }
    hooks.terrain_palette_set = paletteAction('m_63132_','(I'+obj+')V','paletteWritable','I');
    hooks.terrain_palette_all = paletteAction('m_196879_','('+consumer+')V','nativePalette',consumer);
    hooks.terrain_palette_count = paletteAction('m_63099_','('+counter+')V','nativeCounts',counter);
    hooks.terrain_raw_count = {target:target('net.minecraft.'+nativeSection,'m_63018_','()V'),
        transformer:function(method) {
            return terrainDispatch(method,'net/minecraft/world/level/chunk/PalettedContainer','m_63099_','count',
                '('+counter+')V','rawCount');
        }};
    hooks.terrain_height = {target:target('net.minecraft.world.level.chunk.ChunkAccess','m_5885_','('+heights+'II)I'),
        transformer:function(method) {
            for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                if (i.getOpcode()!==Opcodes.IRETURN) continue;
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ALOAD,1));
                code.add(new VarInsnNode(Opcodes.ILOAD,2));
                code.add(new VarInsnNode(Opcodes.ILOAD,3));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'height','(I'+obj+heights+'II)I',false));
                method.instructions.insertBefore(i,code);
            }
            method.maxStack = Math.max(method.maxStack,5);
            return method;
        }};
    hooks.optics_heightmap_prime = {target:target('net.minecraft.world.level.levelgen.Heightmap','m_64256_',
        '(Lnet/minecraft/world/level/chunk/ChunkAccess;Ljava/util/Set;)V'),
        transformer:function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/chunk/ChunkAccess',
                'm_8055_', 'getBlockState', '('+viewPos+')'+stateType);
            method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'rawHeightmapBlock',
                '(Lnet/minecraft/world/level/chunk/ChunkAccess;'+viewPos+')'+stateType, false));
            return method;
        }};
    hooks.optics_heightmap_update = {target:target('net.minecraft.world.level.levelgen.Heightmap','m_64249_','(III'+stateType+')Z'),
        transformer:function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/chunk/ChunkAccess',
                'm_8055_', 'getBlockState', '('+viewPos+')'+stateType);
            method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'rawHeightmapBlock',
                '(Lnet/minecraft/world/level/chunk/ChunkAccess;'+viewPos+')'+stateType, false));
            return method;
        }};
    var sectionPos = 'Lnet/minecraft/core/SectionPos;';
    hooks.terrain_relit = {target:target('net.minecraft.server.level.ServerChunkCache','m_6506_','('+lightLayer+sectionPos+')V'),
        transformer:function(method) {
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            code.add(new VarInsnNode(Opcodes.ALOAD,2));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'lightChanged','('+obj+sectionPos+')V',false));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack,2);
            return method;
        }};
    hooks.terrain_ground = {target:target('net.minecraft.world.entity.Entity','m_6478_',
            '(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V'),
        transformer:function(method) {
            if (typeof movingSpace === 'function' && !disabled('space')) movingSpace(method);
            var mapped = ASMAPI.mapMethod('m_7840_');
            for (var n = method.instructions.getFirst(); n !== null; n = n.getNext()) {
                if (n.getOpcode() !== Opcodes.INVOKEVIRTUAL || (n.name !== mapped && n.name !== 'checkFallDamage')
                        || n.desc !== '(DZ'+stateType+viewPos+')V') continue;
                var pos = prevCode(n), surface = prevCode(pos);
                if (pos === null || surface === null || pos.getOpcode() !== Opcodes.ALOAD || surface.getOpcode() !== Opcodes.ALOAD) break;
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ALOAD,pos['var']));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'ground','('+stateType+mob+viewPos+')'+stateType,false));
                code.add(new InsnNode(Opcodes.DUP));
                code.add(new VarInsnNode(Opcodes.ASTORE,surface['var']));
                method.instructions.insert(surface,code);
                method.maxStack += 2;
                return method;
            }
            throw new Error('Epoch Nexus: missing movement surface');
        }};
    if (!sections)
        hooks.terrain_raw_fluid = terrainQuery(chunk,'m_62814_','(III)'+fluidState,
            'chunkLiquid','('+obj+'III)'+fluidState,[0,-1,-2,-3],false);
    // Reject a foreign write before vanilla looks up the old state, drops loot or schedules neighbours.
    var blockType = 'Lnet/minecraft/world/level/block/Block;', fluidType = 'Lnet/minecraft/world/level/material/Fluid;';
    var priority = 'Lnet/minecraft/world/ticks/TickPriority;';
    hooks.terrain_set = terrainQuery(level,'m_6933_','('+viewPos+stateType+'II)Z',
        'setNative','('+worldType+viewPos+stateType+'II)I',[0,1,2,-3,-4],true);
    hooks.terrain_break = terrainQuery(level,'m_7740_','('+viewPos+'Z'+mob+'I)Z',
        'destroyNative','('+worldType+viewPos+'Z'+mob+'I)I',[0,1,-2,3,-4],true);
    // Synchronous block calls share the native dispatcher's lifetime. They do not
    // enable a terrain page scope or take a lease on ordinary local callbacks.
    hooks.block_access_event = {
        target:target('net.minecraft.server.level.ServerLevel','m_8698_','(Lnet/minecraft/world/level/BlockEventData;)Z'),
        transformer:function(method) {
            var mapped = ASMAPI.mapMethod('m_60677_'), site = null;
            for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                if (i.getOpcode() === Opcodes.INVOKEVIRTUAL && i.owner === 'net/minecraft/world/level/block/state/BlockState'
                    && i.desc === '('+worldType+viewPos+'II)Z' && (i.name === mapped || i.name === 'triggerEvent')) {
                    if (site !== null) throw new Error('Epoch Nexus: unexpected terrain dispatch blockEvent >1');
                    site = i;
                }
            }
            if (site === null) throw new Error('Epoch Nexus: unexpected terrain dispatch blockEvent 0');
            bracketScope(method, site, terrain, 'beginBlockEventScope', '('+worldType+')Ljava/lang/Runnable;', terrain, 'endScope', 0);
            method.maxStack = Math.max(method.maxStack, 6);
            return method;
        }
    };
    hooks.space_entity_pick = {
        target:target('net.minecraft.world.entity.Entity','m_19907_','(DFZ)Lnet/minecraft/world/phys/HitResult;'),
        transformer:function(method) {
            for (var i=method.instructions.getFirst();i!==null;i=i.getNext()) {
                if (i.getOpcode()!==Opcodes.INVOKEVIRTUAL || i.owner!=='net/minecraft/world/level/Level' ||
                        i.desc!=='(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;') continue;
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ILOAD,4));
                method.instructions.insertBefore(i,code);
                method.instructions.set(i,new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'clip',
                    '(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/ClipContext;'+
                    'Lnet/minecraft/world/entity/Entity;Z)Lnet/minecraft/world/phys/BlockHitResult;',false));
                method.maxStack+=2;
                return method;
            }
            throw new Error('Missing native Entity.pick clip');
        }
    };
    hooks.block_access_task = {
        target:target('net.minecraft.server.TickTask','run','()V'),
        transformer:function(method) {
            var site = null;
            for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                if (i.getOpcode() === Opcodes.INVOKEINTERFACE && i.owner === 'java/lang/Runnable'
                    && i.name === 'run' && i.desc === '()V') {
                    if (site !== null) throw new Error('Epoch Nexus: unexpected terrain dispatch runTask >1');
                    site = i;
                }
            }
            if (site === null) throw new Error('Epoch Nexus: unexpected terrain dispatch runTask 0');
            bracketScope(method, site, terrain, 'beginTaskScope', '()Ljava/lang/Runnable;', terrain, 'endScope', null);
            return method;
        }
    };
    hooks.terrain_tile = terrainFence(level,'m_7702_','('+viewPos+')'+blockEntity,0,false);
    hooks.terrain_tile_changed = {target:target('net.minecraft.'+level,'m_151543_','('+viewPos+')V'),
        transformer:function(method) {
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD,0));
            code.add(new VarInsnNode(Opcodes.ALOAD,1));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'tileChanged','('+obj+viewPos+')V',false));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack,2);
            return method;
        }};
    hooks.terrain_level_set_tile = terrainFence(level,'m_151523_','('+blockEntity+')V',0,true);
    hooks.terrain_level_remove_tile = terrainFence(level,'m_46747_','('+viewPos+')V',0,false,'nativeRemoval');
    // Intercept the individual calls selected by the native updater, after
    // cancellations, direction exclusions and the native chain limit.
    function neighborDispatch(owner,id,args,hook,first,objects,integers) {
        return {target:target('net.minecraft.'+owner,id,'('+args+')V'),transformer:function(method) {
            var code=new InsnList();
            for (var slot=0;slot<objects+integers;slot++)
                code.add(new VarInsnNode(slot<objects ? Opcodes.ALOAD : Opcodes.ILOAD,first+slot));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,hook,'('+args+')Z',false));
            method.maxStack=Math.max(method.maxStack,objects+integers);
            return fenceZoneAction(method,code,null,Opcodes.RETURN,null);
        }};
    }
    hooks.terrain_neighbor = neighborDispatch(base,'m_60690_',worldType+viewPos+blockType+viewPos+'Z','neighborChanged',1,4,1);
    hooks.neighbor_shape_update = typeof inlineNeighborShape === 'function' ? inlineNeighborShape() : neighborDispatch(getter+'redstone.NeighborUpdater','m_230770_',
        'Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/Direction;'+stateType+viewPos+viewPos+'II','neighborShape',0,5,2);
    hooks.neighbor_output_update = {
        target:target('net.minecraft.world.level.Level','m_46717_','('+viewPos+blockType+')V'),
        transformer:function(method) {
            return terrainDispatch(method,'net/minecraft/world/level/block/state/BlockState',null,'onNeighborChange',
                '(Lnet/minecraft/world/level/LevelReader;'+viewPos+viewPos+')V','neighborOutput');
        }
    };
    hooks.terrain_plan_block = terrainFence(getter+'LevelAccessor','m_186460_','('+viewPos+blockType+'I)V',0,false);
    hooks.terrain_plan_fluid = terrainFence(getter+'LevelAccessor','m_186469_','('+viewPos+fluidType+'I)V',0,false);
    hooks.terrain_plan_priority_block = terrainFence(getter+'LevelAccessor','m_186464_','('+viewPos+blockType+'I'+priority+')V',0,false);
    hooks.terrain_plan_priority_fluid = terrainFence(getter+'LevelAccessor','m_186473_','('+viewPos+fluidType+'I'+priority+')V',0,false);
    hooks.terrain_collision = terrainQuery(base,'m_60742_','('+reader+viewPos+'Lnet/minecraft/world/phys/shapes/CollisionContext;)'+collision,
        'collision','('+reader+viewPos+')'+collision,[1,2],false);
    hooks.terrain_motion = terrainQuery(base,'m_60647_','('+reader+viewPos+motion+')Z','path','('+reader+viewPos+motion+')I',[1,2,3],true);
    if (!lightMixin) {
        hooks.terrain_light = terrainQuery(getter+'BlockAndTintGetter','m_45517_','('+lightLayer+viewPos+')I',
            'brightness','('+obj+lightLayer+viewPos+')I',[0,1,2],true);
        hooks.terrain_raw_light = terrainQuery(getter+'BlockAndTintGetter','m_45524_','('+viewPos+'I)I',
            'rawBrightness','('+obj+viewPos+'I)I',[0,1,-2],true);
    }
    hooks.terrain_callback = terrainFence(base,'m_60682_','('+worldType+viewPos+mob+')V',1,false);
    hooks.terrain_set_tile = terrainFence(chunk,'m_142169_','('+blockEntity+')V',0,true);
    hooks.terrain_remove_tile = terrainFence(chunk,'m_8114_','('+viewPos+')V',0,false,'nativeRemoval');
    hooks.terrain_passenger = {target:target('net.minecraft.server.level.ServerLevel','m_8662_','('+mob+mob+')V'),
        transformer:function(method) {
            return terrainDispatch(method,'net/minecraft/world/entity/Entity','m_6083_','rideTick','()V','tickPassenger');
        }};
    hooks.terrain_machine = {target:target('net.minecraft.'+chunk+'$BoundTickingBlockEntity','m_142224_','()V'),
        transformer:function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEINTERFACE, 'net/minecraft/world/level/block/entity/BlockEntityTicker',
                'm_155252_', 'tick', '('+worldType+viewPos+stateType+blockEntity+')V');
            // A redirected LevelChunk.isTicking can bypass the early check. Use the
            // actual arguments here, without re-reading the tile or its block state.
            var args = method.maxLocals, scope = args + 4;
            method.maxLocals = scope + 1;
            var before = new InsnList(), allowed = new LabelNode(), done = new LabelNode();
            for (var i=3; i>=0; --i) before.add(new VarInsnNode(Opcodes.ASTORE, args+i));
            before.add(new VarInsnNode(Opcodes.ALOAD, args));
            before.add(new VarInsnNode(Opcodes.ALOAD, args+1));
            before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneTicketManager',
                'canRunTicker', '('+worldType+viewPos+')Z', false));
            before.add(new JumpInsnNode(Opcodes.IFNE, allowed));
            before.add(new InsnNode(Opcodes.POP));
            before.add(new JumpInsnNode(Opcodes.GOTO, done));
            before.add(allowed);
            before.add(new VarInsnNode(Opcodes.ALOAD, args));
            before.add(new VarInsnNode(Opcodes.ALOAD, args+2));
            before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, terrain, 'beginMachineTick',
                '('+worldType+stateType+')Lcom/nobodiiiii/nexus/ZoneWorld;', false));
            before.add(new VarInsnNode(Opcodes.ASTORE, scope));
            for (var j=0; j<4; ++j) before.add(new VarInsnNode(Opcodes.ALOAD, args+j));
            protectCall(method, site, before, function(after) {
                after.add(new VarInsnNode(Opcodes.ALOAD, scope));
                after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, 'com/nobodiiiii/nexus/ZoneWorld',
                    'exitMachine', '(Lcom/nobodiiiii/nexus/ZoneWorld;)V', false));
            }, done);
            method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeTileTickFence;', true).visitEnd();
            return method;
        }};
    var optics = 'com/nobodiiiii/nexus/ModernOptics';
    var lightGetter = 'Lnet/minecraft/world/level/chunk/LightChunkGetter;';
    var dirType = 'Lnet/minecraft/core/Direction;';
    var chunkAccessType = 'Lnet/minecraft/world/level/chunk/ChunkAccess;';
    var chunkPosType = 'Lnet/minecraft/world/level/ChunkPos;';
    var heightAccType = 'Lnet/minecraft/world/level/LevelHeightAccessor;';
    var tintGetter = 'Lnet/minecraft/world/level/BlockAndTintGetter;';
    var MethodNode = Java.type('org.objectweb.asm.tree.MethodNode');
    var layerEngine = typeof layerLightHooks === 'function';
    if (layerEngine) layerLightHooks(hooks);
    else hooks.optics_light_opacity = {
        target: target('net.minecraft.world.level.lighting.LightEngine', 'm_284404_', '('+stateType+viewPos+')I'),
        transformer: function(method) {
            var resume = new LabelNode(), temp = method.maxLocals++;
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/world/level/lighting/LightEngine',
                ASMAPI.mapField('f_283884_'), lightGetter));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new VarInsnNode(Opcodes.ALOAD, 2));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'opacity', '('+lightGetter+stateType+viewPos+')I', false));
            code.add(new VarInsnNode(Opcodes.ISTORE, temp));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new JumpInsnNode(Opcodes.IFLT, resume));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new InsnNode(Opcodes.IRETURN));
            code.add(resume);
            if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack, 3);
            return method;
        }
    };
    hooks.optics_light_occlusion_shape = {
        target: target(layerEngine ? layerLightOwner : 'net.minecraft.world.level.lighting.LightEngine', layerEngine ? layerShape : 'm_284428_', '('+stateType+'J'+dirType+')'+collision),
        transformer: function(method) {
            var resume = new LabelNode(), temp = method.maxLocals++;
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, layerEngine ? layerLightOwner.replace(/\./g,'/') : 'net/minecraft/world/level/lighting/LightEngine',
                ASMAPI.mapField(layerEngine ? layerSource : 'f_283884_'), lightGetter));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new VarInsnNode(Opcodes.LLOAD, 2));
            code.add(new VarInsnNode(Opcodes.ALOAD, 4));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'faceOcclusionShape',
                '('+lightGetter+stateType+'J'+dirType+')'+collision, false));
            code.add(new VarInsnNode(Opcodes.ASTORE, temp));
            code.add(new VarInsnNode(Opcodes.ALOAD, temp));
            code.add(new JumpInsnNode(Opcodes.IFNULL, resume));
            code.add(new VarInsnNode(Opcodes.ALOAD, temp));
            code.add(new InsnNode(Opcodes.ARETURN));
            code.add(resume);
            if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack, 5);
            return method;
        }
    };
    hooks.optics_light_block_into = {
        target: target(layerEngine ? layerLightOwner : 'net.minecraft.world.level.lighting.LightEngine', layerEngine ? layerInto : 'm_284282_',
            '('+reader+stateType+viewPos+stateType+viewPos+dirType+'I)I'),
        transformer: function(method) {
            var resume = new LabelNode(), temp = method.maxLocals++;
            var code = new InsnList();
            for (var s = 0; s < 6; s++) code.add(new VarInsnNode(Opcodes.ALOAD, s));
            code.add(new VarInsnNode(Opcodes.ILOAD, 6));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'lightBlockInto',
                '('+reader+stateType+viewPos+stateType+viewPos+dirType+'I)I', false));
            code.add(new VarInsnNode(Opcodes.ISTORE, temp));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new JumpInsnNode(Opcodes.IFLT, resume));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new InsnNode(Opcodes.IRETURN));
            code.add(resume);
            if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack, 7);
            return method;
        }
    };
    if (!layerEngine) hooks.optics_block_light_engine = {
        target: {type:'CLASS', name:'net.minecraft.world.level.lighting.BlockLightEngine'},
        transformer: function(cls) {
            var sink = 'com/nobodiiiii/nexus/OpticalLightBridge$EmitterSink';
            if (!cls.interfaces.contains(sink)) cls.interfaces.add(sink);
            var emitMethod = new MethodNode(Opcodes.ACC_PUBLIC, 'nexus$emit', '(JJ)V', null, null);
            emitMethod.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            emitMethod.instructions.add(new VarInsnNode(Opcodes.LLOAD, 1));
            emitMethod.instructions.add(new VarInsnNode(Opcodes.LLOAD, 3));
            emitMethod.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, cls.name,
                ASMAPI.mapMethod('m_284218_'), '(JJ)V', false));
            emitMethod.instructions.add(new InsnNode(Opcodes.RETURN));
            emitMethod.maxStack = 5;
            emitMethod.maxLocals = 5;
            cls.methods.add(emitMethod);
            var getEmName = ASMAPI.mapMethod('m_284436_'), propName = ASMAPI.mapMethod('m_142519_');
            var foundEm = false, foundProp = false;
            for (var m = 0; m < cls.methods.size(); m++) {
                var method = cls.methods.get(m);
                if ((method.name === getEmName || method.name === 'getEmission') && method.desc === '(J'+stateType+')I') {
                    var call = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/block/state/BlockState',
                        null, 'getLightEmission', '('+reader+viewPos+')I');
                    method.instructions.insertBefore(call, new VarInsnNode(Opcodes.LLOAD, 1));
                    method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'emission',
                        '('+stateType+reader+viewPos+'J)I', false));
                    method.maxStack = Math.max(method.maxStack + 2, 5);
                    foundEm = true;
                } else if ((method.name === propName || method.name === 'propagateLightSources') && method.desc === '('+chunkPosType+')V') {
                    var ret = uniqueOpcode(method, Opcodes.RETURN);
                    var inject = new InsnList();
                    inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    inject.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/world/level/lighting/LightEngine',
                        ASMAPI.mapField('f_283884_'), lightGetter));
                    inject.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    inject.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    inject.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'emitForeignSources',
                        '('+lightGetter+chunkPosType+'L'+sink+';)V', false));
                    method.instructions.insertBefore(ret, inject);
                    method.maxStack = Math.max(method.maxStack, 3);
                    foundProp = true;
                }
            }
            if (!foundEm || !foundProp) throw new Error('Epoch Nexus: missing BlockLightEngine optical hooks');
            return cls;
        }
    };
    if (!layerEngine) hooks.optics_sky_sources = {
        target: {type:'CLASS', name:'net.minecraft.world.level.lighting.ChunkSkyLightSources'},
        transformer: function(cls) {
            var fillName = ASMAPI.mapMethod('m_284271_'), findName = ASMAPI.mapMethod('m_284264_');
            var updName = ASMAPI.mapMethod('m_284521_'), edgeName = ASMAPI.mapMethod('m_284529_');
            var lowName = ASMAPI.mapMethod('m_284402_'), highLowName = ASMAPI.mapMethod('m_284191_');
            var hits = 0;
            for (var m = 0; m < cls.methods.size(); m++) {
                var method = cls.methods.get(m);
                if ((method.name === fillName || method.name === 'fillFrom') && method.desc === '('+chunkAccessType+')V') {
                    method.access |= Opcodes.ACC_SYNCHRONIZED;
                    var hi = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/chunk/ChunkAccess',
                        'm_280525_', 'getHighestFilledSectionIndex', '()I');
                    var wrap = new InsnList();
                    wrap.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    wrap.add(new InsnNode(Opcodes.SWAP));
                    wrap.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'highestLightSectionIndex',
                        '('+chunkAccessType+'I)I', false));
                    method.instructions.insert(hi, wrap);
                    method.maxStack = Math.max(method.maxStack + 1, 3);
                    hits++;
                } else if ((method.name === findName || method.name === 'findLowestSourceY') && method.desc === '('+chunkAccessType+'III)I') {
                    var getSec = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/chunk/ChunkAccess',
                        'm_183278_', 'getSection', '(I)Lnet/minecraft/world/level/chunk/LevelChunkSection;');
                    var idxLoad = prevCode(getSec);
                    if (idxLoad === null || idxLoad.getOpcode() !== Opcodes.ILOAD)
                        throw new Error('Epoch Nexus: missing section index load in ChunkSkyLightSources.findLowestSourceY');
                    var hasAir = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/chunk/LevelChunkSection',
                        'm_188008_', 'hasOnlyAir', '()Z');
                    var check = new InsnList();
                    check.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    check.add(new VarInsnNode(Opcodes.ILOAD, idxLoad.var));
                    check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'sectionEmptyForSky',
                        '(Z'+chunkAccessType+'I)Z', false));
                    method.instructions.insert(hasAir, check);
                    method.maxStack = Math.max(method.maxStack + 2, 4);
                    hits++;
                } else if ((method.name === edgeName || method.name === 'isEdgeOccluded')
                        && method.desc === '('+reader+viewPos+stateType+viewPos+stateType+')Z') {
                    var resume = new LabelNode(), temp = method.maxLocals++;
                    var code = new InsnList();
                    for (var s = 0; s < 5; s++) code.add(new VarInsnNode(Opcodes.ALOAD, s));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'isSkyEdgeOccluded',
                        '('+reader+viewPos+stateType+viewPos+stateType+')I', false));
                    code.add(new VarInsnNode(Opcodes.ISTORE, temp));
                    code.add(new VarInsnNode(Opcodes.ILOAD, temp));
                    code.add(new JumpInsnNode(Opcodes.IFLT, resume));
                    code.add(new VarInsnNode(Opcodes.ILOAD, temp));
                    code.add(new InsnNode(Opcodes.IRETURN));
                    code.add(resume);
                    if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
                    method.instructions.insert(code);
                    method.maxStack = Math.max(method.maxStack, 5);
                    hits++;
                } else if ((method.name === updName || method.name === 'update') && method.desc === '('+reader+'III)Z'
                        || (method.name === lowName || method.name === 'getLowestSourceY') && method.desc === '(II)I'
                        || (method.name === highLowName || method.name === 'getHighestLowestSourceY') && method.desc === '()I') {
                    method.access |= Opcodes.ACC_SYNCHRONIZED;
                    hits++;
                }
            }
            if (hits !== 6) throw new Error('Epoch Nexus: expected 6 ChunkSkyLightSources hooks, found ' + hits);
            return cls;
        }
    };
    hooks.optics_level_light_engine = {
        target: {type:'CLASS', name:'net.minecraft.world.level.lighting.LevelLightEngine'},
        transformer: function(cls) {
            var statusName = ASMAPI.mapMethod('m_6191_'), checkName = ASMAPI.mapMethod(layerEngine ? layerCheck : 'm_7174_');
            var heightField = ASMAPI.mapField('f_164445_');
            var hits = 0;
            for (var m = 0; m < cls.methods.size(); m++) {
                var method = cls.methods.get(m);
                if ((method.name === statusName || method.name === 'updateSectionStatus') && method.desc === '('+sectionPos+'Z)V') {
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new FieldInsnNode(Opcodes.GETFIELD, cls.name, heightField, heightAccType));
                    code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code.add(new VarInsnNode(Opcodes.ILOAD, 2));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'effectiveSectionEmpty',
                        '(Lnet/minecraft/world/level/lighting/LevelLightEngine;'+heightAccType+sectionPos+'Z)Z', false));
                    code.add(new VarInsnNode(Opcodes.ISTORE, 2));
                    method.instructions.insert(code);
                    method.maxStack = Math.max(method.maxStack, 4);
                    hits++;
                } else if ((method.name === checkName || method.name === 'checkBlock') && method.desc === '('+viewPos+')V') {
                    var code2 = new InsnList();
                    code2.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code2.add(new FieldInsnNode(Opcodes.GETFIELD, cls.name, heightField, heightAccType));
                    code2.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code2.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'onCheckBlock',
                        '('+heightAccType+viewPos+')V', false));
                    method.instructions.insert(code2);
                    method.maxStack = Math.max(method.maxStack, 2);
                    hits++;
                }
            }
            if (hits !== 2) throw new Error('Epoch Nexus: expected 2 LevelLightEngine optical hooks, found ' + hits);
            return cls;
        }
    };
    hooks.optics_threaded_light_engine = {
        target: {type:'CLASS', name:'net.minecraft.server.level.ThreadedLevelLightEngine'},
        transformer: function(cls) {
            var bridge = 'com/nobodiiiii/nexus/OpticalLightBridge';
            var taskType = 'net/minecraft/server/level/ThreadedLevelLightEngine$TaskType';
            var addTaskName = ASMAPI.mapMethod('m_9312_');
            var scheduleName = ASMAPI.mapMethod('m_9409_');
            var statusName = ASMAPI.mapMethod('m_6191_');
            var checkName = ASMAPI.mapMethod(layerEngine ? layerCheck : 'm_7174_');
            var initName = ASMAPI.mapMethod(layerEngine ? layerInit : 'm_284138_');
            var heightField = ASMAPI.mapField('f_164445_');
            if (!cls.interfaces.contains(bridge)) cls.interfaces.add(bridge);

            var rawStatus = new MethodNode(Opcodes.ACC_PUBLIC, 'nexus$rawSectionStatus', '('+sectionPos+'Z)V', null, null);
            rawStatus.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            rawStatus.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            rawStatus.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
            rawStatus.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,
                'net/minecraft/world/level/lighting/LevelLightEngine', statusName, '('+sectionPos+'Z)V', false));
            rawStatus.instructions.add(new InsnNode(Opcodes.RETURN));
            rawStatus.maxStack = 3; rawStatus.maxLocals = 3;
            cls.methods.add(rawStatus);

            var rawCheck = new MethodNode(Opcodes.ACC_PUBLIC, 'nexus$rawCheckBlock', '('+viewPos+')V', null, null);
            rawCheck.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            rawCheck.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            rawCheck.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL,
                'net/minecraft/world/level/lighting/LevelLightEngine', checkName, '('+viewPos+')V', false));
            rawCheck.instructions.add(new InsnNode(Opcodes.RETURN));
            rawCheck.maxStack = 2; rawCheck.maxLocals = 2;
            cls.methods.add(rawCheck);

            var queue = new MethodNode(Opcodes.ACC_PUBLIC, 'nexus$queueOptics', '(IILjava/lang/Runnable;Ljava/lang/Runnable;)V', null, null);
            var skipPre = new LabelNode(), skipPost = new LabelNode();
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 3));
            queue.instructions.add(new JumpInsnNode(Opcodes.IFNULL, skipPre));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            queue.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
            queue.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
            queue.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, taskType, 'PRE_UPDATE', 'L'+taskType+';'));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 3));
            queue.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, cls.name, addTaskName,
                '(IIL'+taskType+';Ljava/lang/Runnable;)V', false));
            queue.instructions.add(skipPre);
            queue.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 4));
            queue.instructions.add(new JumpInsnNode(Opcodes.IFNULL, skipPost));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            queue.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
            queue.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
            queue.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, taskType, 'POST_UPDATE', 'L'+taskType+';'));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 4));
            queue.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, cls.name, addTaskName,
                '(IIL'+taskType+';Ljava/lang/Runnable;)V', false));
            queue.instructions.add(skipPost);
            queue.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            queue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            queue.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, cls.name, scheduleName, '()V', false));
            queue.instructions.add(new InsnNode(Opcodes.RETURN));
            queue.maxStack = 5; queue.maxLocals = 5;
            cls.methods.add(queue);

            var foundInit = false;
            for (var m = 0; m < cls.methods.size(); m++) {
                var method = cls.methods.get(m);
                if ((method.name === initName || method.name === (layerEngine ? 'lightChunk' : 'initializeLight'))
                        && method.desc === '('+chunkAccessType+'Z)Ljava/util/concurrent/CompletableFuture;') {
                    var initHook = new InsnList();
                    initHook.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    initHook.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    initHook.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/world/level/lighting/LevelLightEngine',
                        heightField, heightAccType));
                    initHook.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    initHook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'initializeLight',
                        '(Lnet/minecraft/server/level/ThreadedLevelLightEngine;'+heightAccType+chunkAccessType+')V', false));
                    method.instructions.insert(initHook);
                    method.maxStack = Math.max(method.maxStack, 3);
                    foundInit = true;
                }
            }
            if (!foundInit) throw new Error('Epoch Nexus: missing ThreadedLevelLightEngine.initializeLight');
            return cls;
        }
    };
    hooks.optics_light_color = {
        target: target('net.minecraft.client.renderer.LevelRenderer', 'm_109537_', '('+tintGetter+stateType+viewPos+')I'),
        transformer: function(method) {
            var resume = new LabelNode(), temp = method.maxLocals++;
            var code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new VarInsnNode(Opcodes.ALOAD, 2));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'lightColor', '('+tintGetter+stateType+viewPos+')I', false));
            code.add(new VarInsnNode(Opcodes.ISTORE, temp));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new JumpInsnNode(Opcodes.IFLT, resume));
            code.add(new VarInsnNode(Opcodes.ILOAD, temp));
            code.add(new InsnNode(Opcodes.IRETURN));
            code.add(resume);
            if (!hasLeadingFrame(method)) code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            method.instructions.insert(code);
            method.maxStack = Math.max(method.maxStack, 3);
            return method;
        }
    };
    hooks.optics_ao_shade = {
        target: target('net.minecraft.client.renderer.block.ModelBlockRenderer$Cache', 'm_111226_',
            '('+stateType+tintGetter+viewPos+')F'),
        transformer: function(method) {
            var site = uniqueCall(method, Opcodes.INVOKEVIRTUAL, 'net/minecraft/world/level/block/state/BlockState',
                'm_60792_', 'getShadeBrightness', '('+reader+viewPos+')F');
            method.instructions.set(site, new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'shadeBrightness',
                '('+stateType+reader+viewPos+')F', false));
            return method;
        }
    };
    hooks.optics_ao_face = {
        target: target('net.minecraft.client.renderer.block.ModelBlockRenderer$AmbientOcclusionFace', 'm_111167_',
            '('+tintGetter+stateType+viewPos+dirType+'[FLjava/util/BitSet;Z)V'),
        transformer: function(method) {
            var viewMap = ASMAPI.mapMethod('m_60831_'), lightMap = ASMAPI.mapMethod('m_60739_'), solidMap = ASMAPI.mapMethod('m_60804_');
            var views = 0, lights = 0, solids = 0;
            var ops = method.instructions.toArray();
            for (var k = 0; k < ops.length; k++) {
                var i = ops[k];
                if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'net/minecraft/world/level/block/state/BlockState') continue;
                if ((i.name === viewMap || i.name === 'isViewBlocking') && i.desc === '('+reader+viewPos+')Z') {
                    method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'isViewBlocking',
                        '('+stateType+reader+viewPos+')Z', false));
                    views++;
                } else if ((i.name === lightMap || i.name === 'getLightBlock') && i.desc === '('+reader+viewPos+')I') {
                    method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'lightBlock',
                        '('+stateType+reader+viewPos+')I', false));
                    lights++;
                } else if ((i.name === solidMap || i.name === 'isSolidRender') && i.desc === '('+reader+viewPos+')Z') {
                    method.instructions.set(i, new MethodInsnNode(Opcodes.INVOKESTATIC, optics, 'isSolidRender',
                        '('+stateType+reader+viewPos+')Z', false));
                    solids++;
                }
            }
            if (views !== 4 || lights !== 4 || solids !== 1)
                throw new Error('Epoch Nexus: unexpected AO optical hooks ' + views + '/' + lights + '/' + solids);
            return method;
        }
    };
    if (sections) sectionHooks(hooks);
    var generation = null;
    function generationHooks(read, descriptor, pathSlot, fileInput) {
        generation = 'com/nobodiiiii/nexus/ModernGeneration';
        var terrain = 'com/nobodiiiii/nexus/TerrainGeneration';
        var storage = 'net/minecraft/world/level/chunk/storage/';
        var level = 'Lnet/minecraft/server/level/ServerLevel;';
        var access = 'Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;';
        // The superclass owns the chunk IOWorker now. The rest of ChunkMap's
        // constructor (including the native generator) has not yet run.
        hooks.open_terrain_storage = {
            target: {type:'CLASS', name:'net.minecraft.server.level.ChunkMap'},
            transformer: function(node) {
                var args='('+level+access+'Lcom/mojang/datafixers/DataFixer;'
                    +'Lnet/minecraft/world/level/levelgen/structure/templatesystem/@templateManager@;'
                    +'Ljava/util/concurrent/Executor;Lnet/minecraft/util/thread/BlockableEventLoop;';
                var ctor=null, site=null;
                for (var m=0; m<node.methods.size(); m++) {
                    var method=node.methods.get(m);
                    if (method.name!=='<init>' || method.desc.indexOf(args)!==0) continue;
                    for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                        if (i.getOpcode()!==Opcodes.INVOKESPECIAL || i.name!=='<init>' || i.owner!==storage+'ChunkStorage') continue;
                        if (site!==null) throw new Error('Epoch Nexus: ambiguous native region storage');
                        ctor=method; site=i;
                    }
                }
                if (site===null) throw new Error('Epoch Nexus: missing native region storage');
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ALOAD,1));
                code.add(new VarInsnNode(Opcodes.ALOAD,2));
                code.add(new VarInsnNode(Opcodes.ALOAD,6));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'openStorage',
                    '(Lnet/minecraft/server/level/ChunkMap;'+level+access+'Ljava/util/concurrent/Executor;)V',false));
                ctor.instructions.insert(site,code);
                ctor.maxStack=Math.max(ctor.maxStack,4);
                return node;
            }
        };
        hooks.mark_terrain_store = {
            target: target('net.minecraft.world.level.chunk.storage.IOWorker','m_63538_',
                '(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Ljava/util/concurrent/CompletableFuture;'),
            transformer: function(method) {
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new VarInsnNode(Opcodes.ALOAD,1));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,terrain,'storing',
                    '(L'+storage+'IOWorker;Lnet/minecraft/world/level/ChunkPos;)V',false));
                method.instructions.insert(code);
                method.maxStack=Math.max(method.maxStack,2);
                method.visitAnnotation('L'+terrain+'$Store;',true).visitEnd();
                return method;
            }
        };
        // The same unload continuation saves both live LevelChunks and dependency
        // wrappers. ChunkEvent.Unload fires before save and only for the former.
        hooks.retire_terrain_carrier = {
            target: {type:'CLASS', name:'net.minecraft.server.level.ChunkMap'},
            transformer: function(node) {
                var chunk='Lnet/minecraft/world/level/chunk/ChunkAccess;', found=null, save=null;
                for (var m=0; m<node.methods.size(); m++) {
                    var method=node.methods.get(m), site=null, unload=false;
                    for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                        if (i.getOpcode()!==Opcodes.INVOKEVIRTUAL) continue;
                        if (i.owner===node.name && i.desc==='('+chunk+')Z'
                                && (i.name==='save' || i.name===ASMAPI.mapMethod('m_140258_'))) site=i;
                        if (site!==null && i.owner==='net/minecraft/server/level/ServerLevel'
                                && i.desc==='(Lnet/minecraft/world/level/chunk/LevelChunk;)V') unload=true;
                    }
                    if (!unload) continue;
                    if (found!==null) throw new Error('Epoch Nexus: ambiguous chunk retirement');
                    found=method; save=site;
                }
                if (save===null) throw new Error('Epoch Nexus: missing chunk retirement');
                var arg=prevCode(save), self=prevCode(arg), drop=nextCode(save);
                if (arg.getOpcode()!==Opcodes.ALOAD || self.getOpcode()!==Opcodes.ALOAD || self.var!==0
                        || drop.getOpcode()!==Opcodes.POP) throw new Error('Epoch Nexus: invalid unload save call');
                var before=new InsnList();
                before.add(new VarInsnNode(Opcodes.ALOAD,arg.var));
                before.add(new InsnNode(Opcodes.DUP));
                before.add(new MethodInsnNode(Opcodes.INVOKESTATIC,generation,'dirty','('+chunk+')Z',false));
                found.instructions.insertBefore(self,before);
                found.instructions.set(drop,new MethodInsnNode(Opcodes.INVOKESTATIC,generation,'retired','('+chunk+'ZZ)V',false));
                found.maxStack+=2;
                found.visitAnnotation('L'+generation+'$RetireCarrier;',true).visitEnd();
                return node;
            }
        };
        hooks.native_terrain_settings = {
            target: target('net.minecraft.world.level.storage.LevelStorageSource', read, descriptor),
            transformer: function(method) {
                var data = null;
                for (var i = method.instructions.getFirst(); i !== null; i = i.getNext()) {
                    if (i.getOpcode() !== Opcodes.LDC || i.cst !== 'Data') continue;
                    var site = nextCode(i);
                    if (!site || site.getOpcode() !== Opcodes.INVOKEVIRTUAL || site.owner !== 'net/minecraft/nbt/CompoundTag'
                            || site.desc !== '(Ljava/lang/String;)Lnet/minecraft/nbt/CompoundTag;' || data !== null)
                        throw new Error('Epoch Nexus: invalid level data read');
                    data = site;
                }
                if (data === null) throw new Error('Epoch Nexus: missing level data read');
                var code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, pathSlot));
                if (fileInput) code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,'java/io/File','toPath','()Ljava/nio/file/Path;',false));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, 'settings',
                    '(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)Lnet/minecraft/nbt/CompoundTag;', false));
                method.instructions.insert(data, code);
                method.maxStack = Math.max(method.maxStack, 2);
                return method;
            }
        };
        function write(methodName, argument, check, annotation) {
            return {
                target: target('net.minecraft.server.level.WorldGenRegion', methodName, '(' + argument + ')Z'),
                transformer: function(method) {
                    var code = new InsnList();
                    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    code.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, check,
                        '(Lnet/minecraft/server/level/WorldGenRegion;' + argument + ')Z', false));
                    return fenceZoneAction(method, code, new InsnNode(Opcodes.ICONST_0), Opcodes.IRETURN,
                        'L' + generation + '$' + annotation + ';');
                }
            };
        }
        hooks.native_terrain_write = write('m_180807_', 'Lnet/minecraft/core/BlockPos;', 'block', 'WriteBlock');
        hooks.native_terrain_entity = write('m_7967_', 'Lnet/minecraft/world/entity/Entity;', 'entity', 'WriteEntity');
    }
    function generationFailure(method, levelField) {
        var code = new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new FieldInsnNode(Opcodes.GETFIELD, 'net/minecraft/server/level/ChunkMap', ASMAPI.mapField(levelField),
            'Lnet/minecraft/server/level/ServerLevel;'));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, generation, 'rejectFallback',
            '(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Ljava/lang/Throwable;)V', false));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(call('rejectFallback', '(Ljava/lang/Throwable;)V'));
        method.instructions.insert(code);
        method.maxStack = Math.max(method.maxStack, 3);
        method.visitAnnotation('Lcom/nobodiiiii/nexus/ModernGeneration$ReadFailure;', true).visitEnd();
        return method;
    }
    var nativeHooks = platformHooks();
    if (typeof forgeHooks === 'function') {
        var commonForge = forgeHooks();
        Object.keys(commonForge).forEach(function(key) {
            if (nativeHooks[key]) throw new Error('Duplicate Epoch Nexus Forge hook ' + key);
            nativeHooks[key] = commonForge[key];
        });
    }
    // Use the executor attached to the native decode continuation. Verify both
    // operands before modifying the chunk-loading method.
    function loadChunk(method, readName, levelField) {
        var owner = 'net/minecraft/server/level/ChunkMap', future = 'Ljava/util/concurrent/CompletableFuture;';
        var read = uniqueCall(method, Opcodes.INVOKEVIRTUAL, owner, readName, 'readChunk',
            '(Lnet/minecraft/world/level/ChunkPos;)' + future);
        var queue = null;
        for (var i = read.getNext(); i !== null; i = i.getNext()) {
            if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'java/util/concurrent/CompletableFuture'
                || i.name !== 'thenApplyAsync' || i.desc !== '(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)' + future) continue;
            var field = prevCode(i);
            if (field === null || field.getOpcode() !== Opcodes.GETFIELD || field.owner !== owner
                    || field.desc !== 'Lnet/minecraft/util/thread/BlockableEventLoop;') continue;
            if (queue !== null && queue.name !== field.name) throw new Error('Epoch Nexus: ambiguous native chunk executor');
            queue = field;
        }
        if (queue === null) throw new Error('Epoch Nexus: native chunk executor unavailable');
        var args = new InsnList();
        args.add(new VarInsnNode(Opcodes.ALOAD, 0));
        args.add(new FieldInsnNode(Opcodes.GETFIELD, owner, ASMAPI.mapField(levelField), 'Lnet/minecraft/server/level/ServerLevel;'));
        args.add(new VarInsnNode(Opcodes.ALOAD, 1));
        args.add(new VarInsnNode(Opcodes.ALOAD, 0));
        args.add(new FieldInsnNode(Opcodes.GETFIELD, queue.owner, queue.name, queue.desc));
        args.add(call('loading', '('+future+'Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;Ljava/util/concurrent/Executor;)'+future));
        method.instructions.insert(read, args);
        method.maxStack = Math.max(method.maxStack, 4);
        method.visitAnnotation('Lcom/nobodiiiii/nexus/ZoneTicketManager$NativeChunkLoad;', true).visitEnd();
        return method;
    }
    function recordBiomeEdits(node) {
        var chunk = 'Lnet/minecraft/world/level/chunk/ChunkAccess;', site = null, match = null;
        for (var m=0; m<node.methods.size(); m++) {
            var method = node.methods.get(m);
            if ((method.access & Opcodes.ACC_STATIC) === 0 || method.desc.indexOf('('+chunk) !== 0
                    || method.desc.indexOf('IIILnet/minecraft/world/level/biome/Climate$Sampler;)') < 0) continue;
            for (var i=method.instructions.getFirst(); i!==null; i=i.getNext()) {
                if (i.getOpcode() !== Opcodes.INVOKEVIRTUAL || i.owner !== 'org/apache/commons/lang3/mutable/MutableInt'
                        || i.name !== 'increment' || i.desc !== '()V') continue;
                if (site !== null) throw new Error('Epoch Nexus: ambiguous native biome edit');
                site = i;
                match = method;
            }
        }
        if (site === null) throw new Error('Epoch Nexus: missing native biome edit');
        var edit = new InsnList();
        edit.add(new VarInsnNode(Opcodes.ALOAD,0));
        edit.add(new VarInsnNode(Opcodes.ILOAD,5));
        edit.add(new VarInsnNode(Opcodes.ILOAD,6));
        edit.add(new VarInsnNode(Opcodes.ILOAD,7));
        edit.add(call('biomeEdited','('+chunk+'III)V'));
        match.instructions.insert(site,edit);
        match.maxStack = Math.max(match.maxStack,4);
        return node;
    }
    Object.keys(nativeHooks).forEach(function(key) {
        if (hooks[key]) throw new Error('Duplicate Epoch Nexus hook ' + key);
        hooks[key] = nativeHooks[key];
    });
    var actorPrefix = 'com/nobodiiiii/nexus/';
    function actorRoot(cls) {
        var guard = Java.type('org.objectweb.asm.tree.TypeInsnNode');
        var jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
        var label = Java.type('org.objectweb.asm.tree.LabelNode');
        var frame = Java.type('org.objectweb.asm.tree.FrameNode');
        var ids=[], sizes=[], events=[];
        var loader = sections ? 'net/neoforged/neoforge/' : 'net/minecraftforge/';
        var sizeOwner = loader + (sections ? 'event/EventHooks' : 'event/ForgeEventFactory');
        var sizeDesc = '(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Pose;Lnet/minecraft/world/entity/EntityDimensions;'
            + (sections ? '' : 'F') + ')L' + loader + 'event/entity/EntityEvent$Size;';
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if (m.name !== '<init>') continue;
            for (var h=m.instructions.getFirst();h!==null;h=h.getNext()) {
                if (h.getOpcode()===Opcodes.INVOKEVIRTUAL && h.owner==='java/util/concurrent/atomic/AtomicInteger'
                        && h.name==='incrementAndGet' && h.desc==='()I') ids.push({method:m,site:h});
                if (h.getOpcode()===Opcodes.INVOKESTATIC && h.owner===sizeOwner && h.name==='getEntitySizeForge'
                        && h.desc===sizeDesc) sizes.push({method:m,site:h});
                if (h.getOpcode()===Opcodes.GETSTATIC && h.name==='EVENT_BUS') {
                    var nextNew=nextCode(h);
                    if (nextNew!==null && nextNew.getOpcode()===Opcodes.NEW
                            && nextNew.desc===loader+'event/entity/EntityEvent$EntityConstructing') events.push({method:m,site:h});
                }
            }
        }
        if (ids.length!==1 || sizes.length!==1 || events.length!==1
                || ids[0].method!==sizes[0].method || ids[0].method!==events[0].method)
            throw new Error('Epoch Nexus: entity constructor guards '+ids.length+'/'+sizes.length+'/'+events.length);
        var constructor=ids[0].method, insns=constructor.instructions;
        var id=ids[0].site, size=sizes[0].site, event=events[0].site;
        if (insns.indexOf(id)>=insns.indexOf(size) || insns.indexOf(size)>=insns.indexOf(event))
            throw new Error('Epoch Nexus: entity constructor guard order');
        var normal=new label(), code=new InsnList();
        code.add(new VarInsnNode(Opcodes.ALOAD,0));
        code.add(new guard(Opcodes.INSTANCEOF,actorPrefix+'ActorReference'));
        code.add(new jump(Opcodes.IFEQ,normal));
        code.add(new InsnNode(Opcodes.RETURN));
        code.add(normal);
        code.add(new frame(Opcodes.F_FULL,1,[cls.name],0,null));
        insns.insertBefore(id,new VarInsnNode(Opcodes.ALOAD,0));
        insns.set(id,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ActorLink','allocate',
            '(Ljava/util/concurrent/atomic/AtomicInteger;Ljava/lang/Object;)I',false));
        size.owner=actorPrefix+'NativeActorEvents';
        size.name='size';
        insns.insertBefore(event,code);
        constructor.maxStack+=2;
        cls.interfaces.add(actorPrefix+'ActorLink$Guarded');
        return cls;
    }

    function actorLists(cls) {
        var queries=[], bounded=false;
        var typed='(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;';
        var limited=typed+'Ljava/util/List;I)V', list='Ljava/util/List;';
        for(var n=0;n<cls.methods.size();n++) if(cls.methods.get(n).desc===limited) bounded=true;
        for(var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k), append=m.desc===limited;
            if(m.desc!=='(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;'
                    && !append && (bounded || m.desc!==typed+')'+list)) continue;
            if ((m.access & Opcodes.ACC_STATIC)!==0) continue;
            var exits=[];
            for (var i=m.instructions.getFirst();i!==null;i=i.getNext())
                if (i.getOpcode()===(append?Opcodes.RETURN:Opcodes.ARETURN)) exits.push(i);
            if (!exits.length) throw new Error('Epoch Nexus: missing entity query return');
            queries.push({method:m,append:append,exits:exits});
        }
        if (queries.length!==2 || queries[0].method.desc===queries[1].method.desc)
            throw new Error('Epoch Nexus: expected both native entity query forms');
        queries.forEach(function(query) {
            var m=query.method, append=query.append;
            var guard=new InsnList();
            guard.add(new VarInsnNode(Opcodes.ALOAD,0));
            guard.add(new VarInsnNode(Opcodes.ALOAD,3));
            guard.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'NativeActors','eligible',
                '(Ljava/lang/Object;Ljava/util/function/Predicate;)Ljava/util/function/Predicate;',false));
            guard.add(new VarInsnNode(Opcodes.ASTORE,3));
            m.instructions.insert(guard);
            query.exits.forEach(function(site) {
                var args=new InsnList();
                if(append) args.add(new VarInsnNode(Opcodes.ALOAD,4));
                for(var slot=0;slot<4;slot++) args.add(new VarInsnNode(Opcodes.ALOAD,slot));
                if(append) args.add(new VarInsnNode(Opcodes.ILOAD,5));
                var prefix='(Ljava/util/List;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;';
                args.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'NativeActors',append?'append':'merge',
                        prefix+(append?'I)V':')'+list),false));
                m.instructions.insertBefore(site,args);
            });
            m.maxStack+=6;
        });
        return cls;
    }

    // Bind only primitive inputs of ChunkMap's player index. The native player manager
    // retains its own player keys, sets, distance propagation and ticket lifetimes.
    function playerIndex(cls) {
        var player='net/minecraft/server/level/ServerPlayer', entity='net/minecraft/world/entity/Entity';
        var modes=0, xs=0, zs=0, lists=0, any=null;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            var distance=m.desc==='(Lnet/minecraft/world/level/ChunkPos;L'+entity+';)D'
                && (m.name==='euclideanDistanceSquared' || m.name===ASMAPI.mapMethod('m_140226_'));
            var candidates=m.desc==='('+chunkPosType+')Ljava/util/List;'
                && (m.name==='getPlayersCloseForSpawning' || m.name===ASMAPI.mapMethod('m_183888_'));
            if (m.desc==='('+chunkPosType+')Z' && (m.name==='anyPlayerCloseEnoughForSpawning' || m.name===ASMAPI.mapMethod('m_183879_')))
                any=m;
            var nodes=m.instructions.toArray();
            for (var j=0;j<nodes.length;j++) {
                var n=nodes[j];
                if (candidates && (n.getOpcode()===Opcodes.INVOKEVIRTUAL || n.getOpcode()===Opcodes.INVOKESPECIAL)
                        && n.owner===cls.name && n.desc==='(L'+player+';'+chunkPosType+')Z'
                        && (n.name==='playerIsCloseEnoughForSpawning' || n.name===ASMAPI.mapMethod('m_183751_'))) {
                    // Keep the list and its native builder intact. A projected distance
                    // source cannot grant its physical observer a ServerPlayer result.
                    var check=new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC,'nexus$objectCandidate',n.desc,null,null);
                    var skip=new LabelNode();
                    check.instructions.add(new VarInsnNode(Opcodes.ALOAD,1));
                    check.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZonePlayerIndex',
                        'objectCandidate','(L'+player+';)Z',false));
                    check.instructions.add(new JumpInsnNode(Opcodes.IFEQ,skip));
                    for (var slot=0;slot<3;slot++) check.instructions.add(new VarInsnNode(Opcodes.ALOAD,slot));
                    check.instructions.add(new MethodInsnNode(n.getOpcode(),cls.name,n.name,n.desc,false));
                    check.instructions.add(new InsnNode(Opcodes.IRETURN));
                    check.instructions.add(skip);
                    check.instructions.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));
                    check.instructions.add(new InsnNode(Opcodes.ICONST_0));
                    check.instructions.add(new InsnNode(Opcodes.IRETURN));
                    check.maxStack=3; check.maxLocals=3;
                    cls.methods.add(check);
                    n.name=check.name;
                    lists++;
                }
                if (n.getOpcode()!==Opcodes.INVOKEVIRTUAL) continue;
                if (n.owner===player && n.desc==='()Z' && (n.name==='isSpectator' || n.name===ASMAPI.mapMethod('m_5833_'))) {
                    m.instructions.set(n,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZonePlayerIndex','indexSpectator','(L'+player+';)Z',false));
                    modes++;
                }
                if (!distance || n.owner!==entity || n.desc!=='()D') continue;
                var x=n.name==='getX' || n.name===ASMAPI.mapMethod('m_20185_');
                if (!x && n.name!=='getZ' && n.name!==ASMAPI.mapMethod('m_20189_')) continue;
                m.instructions.set(n,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZonePlayerIndex',x?'indexX':'indexZ','(L'+entity+';)D',false));
                if (x) xs++; else zs++;
            }
        }
        if (modes!==2 || xs!==1 || zs!==1 || lists!==1 || !any) throw new Error('Epoch Nexus: unexpected ChunkMap index '+modes+'/'+xs+'/'+zs+'/'+lists);
        var member=new MethodNode(Opcodes.ACC_PUBLIC,'nexus$hasMember',any.desc,null,null);
        member.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));
        member.instructions.add(new VarInsnNode(Opcodes.ALOAD,1));
        member.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,cls.name,any.name,any.desc,false));
        member.instructions.add(new InsnNode(Opcodes.IRETURN));
        member.maxStack=2; member.maxLocals=2;
        cls.methods.add(member);
        cls.interfaces.add(actorPrefix+'ZonePlayerIndex$Membership');
        return cls;
    }
    hooks.zone_player_index = {target:{type:'CLASS',name:'net.minecraft.server.level.ChunkMap'},transformer:playerIndex};
    // The two loops use their elements only as Map keys. Erase the redundant
    // player casts and the unused factory argument, preserving the native counters.
    function localCountKeys(cls) {
        var player='net/minecraft/server/level/ServerPlayer', map='net/minecraft/server/level/ChunkMap';
        var factory='(L'+player+';)L'+cls.name+'$MobCounts;', erased='(Ljava/lang/Object;)L'+cls.name+'$MobCounts;';
        var casts=0, lookups=0, factories=0, handles=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k), nodes=m.instructions.toArray();
            if (m.desc===factory && (m.access & Opcodes.ACC_STATIC)!==0) {
                for (var u=0;u<nodes.length;u++) if (nodes[u].getOpcode()===Opcodes.ALOAD)
                    throw new Error('Epoch Nexus: mob counter factory consumes player');
                m.desc=erased;
                factories++;
            }
            for (var j=0;j<nodes.length;j++) {
                var n=nodes[j];
                if (n.getOpcode()===Opcodes.CHECKCAST && n.desc===player) {
                    n.desc='java/lang/Object';
                    casts++;
                }
                if (n.getOpcode()===Opcodes.INVOKEDYNAMIC && n.desc==='()Ljava/util/function/Function;') {
                    var impl=n.bsmArgs[1];
                    if (impl.getOwner()!==cls.name || impl.getDesc()!==factory) continue;
                    var Handle=Java.type('org.objectweb.asm.Handle');
                    n.bsmArgs[1]=new Handle(impl.getTag(),cls.name,impl.getName(),erased,false);
                    n.bsmArgs[2]=Java.type('org.objectweb.asm.Type').getMethodType(erased);
                    handles++;
                }
                if (n.getOpcode()===Opcodes.INVOKEVIRTUAL && n.owner===map && n.desc==='('+chunkPosType+')Ljava/util/List;'
                        && (n.name==='getPlayersCloseForSpawning' || n.name===ASMAPI.mapMethod('m_183888_'))) {
                    m.instructions.set(n,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZonePlayerIndex',
                        'countKeys','(L'+map+';'+chunkPosType+')Ljava/util/List;',false));
                    lookups++;
                }
            }
        }
        if (casts!==2 || lookups!==1 || factories!==1 || handles!==1)
            throw new Error('Epoch Nexus: unexpected local count keys '+casts+'/'+lookups+'/'+factories+'/'+handles);
        return cls;
    }
    hooks.zone_count_keys = {target:{type:'CLASS',name:'net.minecraft.world.level.LocalMobCapCalculator'},transformer:localCountKeys};
    function spawnCategoryCounts(cls) {
        var counts='Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;', local='Lnet/minecraft/world/level/LocalMobCapCalculator;';
        var hits=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if (m.name!=='<init>' || m.desc!=='(I'+counts+'Lnet/minecraft/world/level/PotentialCalculator;'+local+')V') continue;
            var init=m.instructions.getFirst();
            while (init && init.getOpcode()!==Opcodes.INVOKESPECIAL) init=init.getNext();
            if (!init || init.owner!=='java/lang/Object' || init.name!=='<init>') throw new Error('Epoch Nexus: missing state constructor');
            var entry=new InsnList();
            entry.add(new VarInsnNode(Opcodes.ALOAD,2));
            entry.add(new VarInsnNode(Opcodes.ALOAD,0));
            entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZoneSpawnCounts','bind','('+counts+'L'+cls.name+';)'+counts,false));
            entry.add(new VarInsnNode(Opcodes.ASTORE,2));
            m.instructions.insert(init,entry);
            hits++;
        }
        var fields=0;
        for (var i=0;i<cls.fields.size();i++) {
            var f=cls.fields.get(i);
            if (f.desc!==counts || (f.access & Opcodes.ACC_STATIC)!==0) continue;
            var publish=new MethodNode(Opcodes.ACC_PUBLIC,'nexus$publish','()V',null,null);
            publish.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));
            publish.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,cls.name,f.name,f.desc));
            publish.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'ZoneSpawnCounts',
                'register','(Ljava/lang/Object;)V',false));
            publish.instructions.add(new InsnNode(Opcodes.RETURN));
            publish.maxStack=1; publish.maxLocals=1;
            cls.methods.add(publish);
            var owns=new MethodNode(Opcodes.ACC_PUBLIC,'nexus$owns','(Ljava/lang/Object;)Z',null,null);
            var other=new LabelNode();
            owns.instructions.add(new VarInsnNode(Opcodes.ALOAD,0));
            owns.instructions.add(new FieldInsnNode(Opcodes.GETFIELD,cls.name,f.name,f.desc));
            owns.instructions.add(new VarInsnNode(Opcodes.ALOAD,1));
            owns.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPNE,other));
            owns.instructions.add(new InsnNode(Opcodes.ICONST_1));
            owns.instructions.add(new InsnNode(Opcodes.IRETURN));
            owns.instructions.add(other);
            owns.instructions.add(new FrameNode(Opcodes.F_SAME,0,null,0,null));
            owns.instructions.add(new InsnNode(Opcodes.ICONST_0));
            owns.instructions.add(new InsnNode(Opcodes.IRETURN));
            owns.maxStack=2; owns.maxLocals=2;
            cls.methods.add(owns);
            cls.interfaces.add(actorPrefix+'ZoneSpawnCounts$Census');
            fields++;
        }
        if (hits!==1 || fields!==1) throw new Error('Epoch Nexus: missing native category counters');
        return cls;
    }
    hooks.zone_spawn_counts = {target:{type:'CLASS',name:'net.minecraft.world.level.NaturalSpawner$SpawnState'},transformer:spawnCategoryCounts};
    function actorPlayers(cls) {
        var hits=0, candidates=0, shapes=0;
        var entity='Lnet/minecraft/world/entity/Entity;', bounds='Lnet/minecraft/world/phys/AABB;';
        var query='('+entity+bounds+'Ljava/util/function/Predicate;)Ljava/util/List;';
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if ((m.access & Opcodes.ACC_STATIC)!==0 || m.desc.indexOf('Ljava/util/UUID;')>=0) continue;
            var collision=m.desc==='('+entity+bounds+')Ljava/util/List;' &&
                (m.name==='getEntityCollisions' || m.name===ASMAPI.mapMethod('m_183134_'));
            var nodes=m.instructions.toArray();
            for(var j=0;j<nodes.length;j++) {
                var n=nodes[j];
                if(collision && n.getOpcode()===Opcodes.INVOKEINTERFACE && n.owner===cls.name && n.desc===query) {
                    m.instructions.set(n,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'NativeActors',
                        'collisionCandidates','(L'+cls.name+';'+query.substring(1),false));
                    candidates++;
                    continue;
                }
                if(collision && n.getOpcode()===Opcodes.INVOKEVIRTUAL && n.owner==='net/minecraft/world/entity/Entity'
                        && n.desc==='()'+bounds && (n.name==='getBoundingBox' || n.name===ASMAPI.mapMethod('@entityBounds@'))) {
                    m.instructions.set(n,new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'NativeActors',
                        'collisionBox','('+entity+')'+bounds,false));
                    shapes++;
                    continue;
                }
                if(n.getOpcode()!==Opcodes.INVOKEINTERFACE || n.owner!==cls.name || n.desc!=='()Ljava/util/List;') continue;
                var code=new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD,0));
                code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,actorPrefix+'NativeActors','players',
                    '(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;',false));
                m.instructions.insert(n,code);m.maxStack++;hits++;
            }
        }
        if(!hits) throw new Error('Epoch Nexus: missing native player search');
        if(candidates!==1 || shapes!==1) throw new Error('Epoch Nexus: entity collision query/shape '+candidates+'/'+shapes);
        return cls;
    }
    hooks.entity_argument = {target:{type:'CLASS',name:'net.minecraft.world.entity.Entity'},transformer:actorRoot};
    hooks.entity_enumeration = {target:{type:'CLASS',name:'net.minecraft.world.level.Level'},transformer:actorLists};
    hooks.entity_players = {target:{type:'CLASS',name:'net.minecraft.world.level.EntityGetter'},transformer:actorPlayers};
    if (!sections) hooks.entity_brain = {target:{type:'CLASS',name:'net.minecraft.world.entity.LivingEntity'},transformer:function(cls) {
        for(var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if(m.name!=='<init>') continue;
            for(var h=m.instructions.getFirst();h!==null;h=h.getNext()) {
                if(h.getOpcode()===Opcodes.INVOKESTATIC && h.name==='onLivingMakeBrain') {
                    h.owner=actorPrefix+'ActorBrain'; h.name='create';
                }
            }
        }
        return cls;
    }};
    // ModLauncher registers coremods before the Mixin bootstrap. Decide at transformation
    // time, when the class bytes are still pristine and the launch profile is available.
    function disabled(group) {
        return typeof ASMAPI.getSystemPropertyFlag === 'function'
            && ASMAPI.getSystemPropertyFlag('epoch_nexus.skip.' + group);
    }
    var optional = {
        actor_companion_cure_item:'effects', actor_companion_cure_key:'effects', actor_absorption:'effects',
        actor_companion_hurt:'effects', actor_companion_remove:'effects',
        actor_companion_effects:'effects', actor_companion_clear:'effects', actor_observer_hurt:'damage',
        collect_remote_screen:'menu',
        sync_zone_listener:'audio', nexus_window_startup:'window', nexus_window_mode:'window',
        zone_feedback_recipients:'feedback', zone_feedback_cracks:'cracks',
        native_client_prediction:'use', native_held_air_dispatch:'use', native_held_use_dispatch:'use', native_use_item_stage:'use',
        // cross_zone_mining also fences local digging while another input owns the player.
        bind_local_use_write:'use', bind_local_menu_send:'menu', zone_screen_mouse_x:'menu',
        zone_screen_mouse_y:'menu', zone_screen_modifiers:'menu',
        space_distance_xyz:'space', space_distance_vector:'space', space_predict_support:'space',
        space_use_block:'space', space_use_context:'space', space_use_packet:'space', space_write_hit:'space',
        space_world_clip:'space', space_chunk_receive:'space', space_chunk_lookup:'space', space_chunk_release:'space', space_chunk_viewers:'space',
        space_client_animate:'space', space_client_particle_range:'space', space_server_particle_range:'space',
        space_block_reach:'space', space_block_reach_raw:'space'
    };
    Object.keys(hooks).forEach(function(name) {
        // Still refuse unmanaged opening of a save containing foreign ownership.
        if (name === 'reject_canceled_projection_start' || name === 'check_native_world_selection') return;
        var transform = hooks[name].transformer;
        hooks[name].transformer = function(node) {
            if (disabled('session') || (optional[name] && disabled(optional[name]))) return node;
            return transform(node);
        };
    });
    return hooks;
}
