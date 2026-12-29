// Forge 36, SRG names. No mod or game class is loaded by the transformer.
function initializeCoreMod() {
    var O = Java.type('org.objectweb.asm.Opcodes');
    var List = Java.type('org.objectweb.asm.tree.InsnList');
    var Insn = Java.type('org.objectweb.asm.tree.InsnNode');
    var Var = Java.type('org.objectweb.asm.tree.VarInsnNode');
    var Call = Java.type('org.objectweb.asm.tree.MethodInsnNode');
    var Label = Java.type('org.objectweb.asm.tree.LabelNode');
    var Jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
    var Frame = Java.type('org.objectweb.asm.tree.FrameNode');
    var api = Java.type('net.minecraftforge.coremod.api.ASMAPI');
    var hooks = 'com/nobodiiiii/nexus/LegacyHooks';
    var nativeHooks = 'com/nobodiiiii/nexus/LegacyNative';
    var optics = 'com/nobodiiiii/nexus/LegacyOptics';
    var rays = 'com/nobodiiiii/nexus/LegacyRays';
    var spaceClient = 'com/nobodiiiii/nexus/SpaceClient', tracking = 'com/nobodiiiii/nexus/SpaceTracking';
    var mob = 'com/nobodiiiii/nexus/LegacyMobTerrain';
    var use = 'com/nobodiiiii/nexus/ZoneItemUse';
    var worldType = 'Lnet/minecraft/world/World;', block = 'Lnet/minecraft/block/Block;';
    var direction = 'Lnet/minecraft/util/Direction;', reader = 'Lnet/minecraft/world/IBlockReader;';
    var entityType = 'Lnet/minecraft/entity/Entity;', hit = 'Lnet/minecraft/util/math/BlockRayTraceResult;';
    var runnable = 'Ljava/lang/Runnable;';
    var terrain = 'com/nobodiiiii/nexus/LegacyTerrainAccess';
    var obj = 'Ljava/lang/Object;', pos = 'Lnet/minecraft/util/math/BlockPos;';
    var player = 'Lnet/minecraft/entity/player/PlayerEntity;';
    var result = {};

    function call(owner, name, desc) { return new Call(O.INVOKESTATIC,owner,name,desc,false); }
    function arg(i) { return new Var(O.ALOAD,i); }
    function op(code) { return new Insn(code); }
    function code() {
        var list = new List();
        for (var i = 0; i < arguments.length; i++) list.add(arguments[i]);
        return list;
    }
    function patch(type, apply) {
        result[type] = {target: {type:'CLASS', name:type.indexOf('net.minecraftforge.')==0 ? type : 'net.minecraft.' + type}, transformer:function(cls) {
            function method(id) {
                var name = /^[0-9]/.test(id) ? api.mapMethod('func_' + id) : id;
                var found = null;
                for (var i = 0; i < cls.methods.size(); i++) {
                    var m = cls.methods.get(i);
                    if (m.name != name || (m.access & O.ACC_BRIDGE) != 0) continue;
                    if (found) throw new Error('Epoch Nexus ambiguous ' + type + '.' + name);
                    found = m;
                }
                if (!found) throw new Error('Epoch Nexus missing ' + type + '.' + name);
                found.maxStack += 8;
                return found;
            }
            apply(method,cls);
            return cls;
        }};
    }
    function bound(method,owner) {
        method.visitAnnotation('L'+owner+'$Bound;',true).visitEnd();
        return method;
    }
    function named(m,owner,name,apply,count) {
        visit(m,function(i) { return i instanceof Call && i.owner==owner && i.name==name; },apply,count || 1);
    }
    function guard(m, check, rejectTrue, reject) {
        var resume = new Label();
        check.add(new Jump(rejectTrue ? O.IFEQ : O.IFNE,resume));
        check.add(reject || code(op(O.RETURN)));
        check.add(resume);
        check.add(new Frame(O.F_SAME,0,null,0,null));
        m.instructions.insert(check);
    }
    function no() { return code(op(O.ICONST_0),op(O.IRETURN)); }
    function visit(m, match, perform, expected) {
        var nodes = m.instructions.toArray(), hits = 0;
        for (var i = 0; i < nodes.length; i++) if (match(nodes[i])) {
            perform(nodes[i]);
            hits++;
        }
        if (!hits || (expected && hits != expected))
            throw new Error('Epoch Nexus hook count ' + m.name + ': ' + hits);
    }
    function returns(m, opcode, make) {
        visit(m,function(i) { return i.getOpcode() == opcode; },function(i) { m.instructions.insertBefore(i,make()); });
    }
    function calls(m, id, perform, count) {
        var name = api.mapMethod('func_' + id);
        visit(m,function(i) { return i instanceof Call && i.name == name; },perform,count);
    }
    function wrap(m, id, hook, count, receiver) {
        calls(m,id,function(i) {
            m.instructions.set(i,call(nativeHooks,hook,'(L' + (receiver || i.owner) + ';' + i.desc.substring(1)));
        },count);
    }
    function write(m, reject) {
        guard(m,code(arg(0),arg(1),call(nativeHooks,'write','(' + obj + pos + ')Z')),false,reject);
    }

    // The load lambda is the only read which can create a ChunkPrimer. Reads
    // for status checks and replacement guards must not allocate columns.
    var generation='com/nobodiiiii/nexus/LegacyGeneration';
    var managerType='Lnet/minecraft/world/server/ChunkManager;', chunkPosType='Lnet/minecraft/util/math/ChunkPos;';
    var nbtType='Lnet/minecraft/nbt/CompoundNBT;', accessType='Lnet/minecraft/world/chunk/IChunk;';
    patch('world.storage.SaveFormat',function(method) {
        var settings=bound(method('lambda$getReader$4'),generation);
        calls(settings,'244263_a',function(i) {
            settings.instructions.insert(i,code(arg(3),call(generation,'settings','('+nbtType+'Ljava/io/File;)'+nbtType)));
        },1);
    });
    patch('world.server.ChunkManager',function(method) {
        playerIndex(method);
        var init=method('<init>');
        returns(init,O.RETURN,function() {
            return code(arg(0),arg(1),call(generation,'open','('+managerType+'Lnet/minecraft/world/server/ServerWorld;)V'));
        });
        var load=bound(method('223170_j'),generation);
        calls(load,'219178_f',function(i) {
            load.instructions.insert(i,code(arg(0),arg(1),call(generation,'loading','('+nbtType+managerType+chunkPosType+')'+nbtType)));
        },1);
        calls(load,'222656_a',function(i) { load.instructions.set(i,call(generation,'decode',i.desc)); },1);
        // Both native catch blocks normally turn failures into generation.
        var handlers=[];
        for (var k=0;k<load.tryCatchBlocks.size();k++) {
            var block=load.tryCatchBlocks.get(k);
            if (block.type!='java/lang/Exception' && block.type!='net/minecraft/crash/ReportedException') continue;
            if (handlers.indexOf(block.handler)>=0) continue;
            handlers.push(block.handler);
            var store=block.handler.getNext();
            while (store.getOpcode()<0) store=store.getNext();
            if (store.getOpcode()!=O.ASTORE) throw new Error('Missing native chunk load failure');
            load.instructions.insertBefore(store,code(op(O.DUP),arg(0),arg(1),
                call(generation,'reject','(Ljava/lang/Throwable;'+managerType+chunkPosType+')V')));
        }
        if (handlers.length!=2) throw new Error('Missing native chunk load recovery paths');
        var save=method('219229_a');
        calls(save,'222645_a',function(i) { save.instructions.set(i,call(generation,'serialize',i.desc)); },1);
        var unload=bound(method('219185_a'),generation), dirty=unload.maxLocals++;
        calls(unload,'219229_a',function(i) {
            unload.instructions.insertBefore(i,code(op(O.DUP),call(generation,'dirty','('+accessType+')Z'),new Var(O.ISTORE,dirty)));
            unload.instructions.insert(i,code(op(O.DUP),arg(5),new Var(O.ILOAD,dirty),call(generation,'retired','(Z'+accessType+'Z)V')));
        },1);
    });
    patch('world.chunk.storage.IOWorker',function(method) {
        var store=bound(method('227093_a_'),generation);
        store.instructions.insert(code(arg(0),arg(1),call(generation,'storing',
            '(Lnet/minecraft/world/chunk/storage/IOWorker;'+chunkPosType+')V')));
    });
    patch('world.gen.WorldGenRegion',function(method) {
        var region='Lnet/minecraft/world/gen/WorldGenRegion;';
        guard(bound(method('241211_a_'),generation),code(arg(0),arg(1),call(generation,'block','('+region+pos+')Z')),false,no());
        guard(bound(method('217376_c'),generation),code(arg(0),arg(1),call(generation,'entity','('+region+entityType+')Z')),false,no());
    });

    function query(m, name, signature, loads, integer, owner) {
        var tmp = m.maxLocals++, resume = new Label();
        loads.add(call(owner || terrain,name,signature));
        loads.add(new Var(integer ? O.ISTORE : O.ASTORE,tmp));
        loads.add(new Var(integer ? O.ILOAD : O.ALOAD,tmp));
        loads.add(new Jump(integer ? O.IFLT : O.IFNULL,resume));
        loads.add(new Var(integer ? O.ILOAD : O.ALOAD,tmp));
        if (name=='chunk') loads.add(call(terrain,'previous','('+obj+')'+sectionState));
        if (integer && m.desc.endsWith(')F')) {
            loads.add(call('java/lang/Float','intBitsToFloat','(I)F'));
            loads.add(op(O.FRETURN));
        } else loads.add(op(integer ? O.IRETURN : O.ARETURN));
        loads.add(resume);
        loads.add(new Frame(O.F_SAME,0,null,0,null));
        m.instructions.insert(loads);
    }
    function tileLookup(m) {
        guard(m,code(arg(0),arg(1),call(terrain,'nativeCallback','('+obj+pos+')Z')),false,
            code(arg(0),arg(1),call(terrain,'tile','('+obj+pos+')Lnet/minecraft/tileentity/TileEntity;'),op(O.ARETURN)));
    }
    function reads(method) {
        query(method('180495_p'),'block','('+obj+pos+')Lnet/minecraft/block/BlockState;',code(arg(0),arg(1)),false);
        query(method('204610_c'),'fluid','('+obj+pos+')Lnet/minecraft/fluid/FluidState;',code(arg(0),arg(1)),false);
    }
    patch('world.Region',reads);
    var sectionState = 'Lnet/minecraft/block/BlockState;';
    var countConsumer = 'Lnet/minecraft/util/palette/PalettedContainer$ICountConsumer;';
    function xyz() {
        return code(arg(0),new Var(O.ILOAD,1),new Var(O.ILOAD,2),new Var(O.ILOAD,3));
    }
    patch('world.chunk.ChunkSection',function(method) {
        query(method('177485_a'),'sectionBlock','('+obj+'III)'+sectionState,xyz(),false);
        query(method('206914_b'),'sectionFluid','('+obj+'III)Lnet/minecraft/fluid/FluidState;',xyz(),false);
        var writing=xyz();
        writing.add(arg(4)); writing.add(new Var(O.ILOAD,5));
        query(method('177484_a'),'sectionWrite','('+obj+'III'+sectionState+'Z)'+sectionState,writing,false);
        query(method('76663_a'),'sectionEmpty','('+obj+')I',code(arg(0)),true);
        var recalc = method('76672_e');
        calls(recalc,'225497_a',function(i) {
            recalc.instructions.set(i,call(terrain,'rawCount','(L'+i.owner+';'+countConsumer+')V'));
        },1);
    });
    patch('util.palette.PalettedContainer',function(method) {
        query(method('186016_a'),'sectionBlock','('+obj+'III)'+sectionState,xyz(),false);
        ['222641_a','222639_b'].forEach(function(id,index) {
            var writing=xyz();
            writing.add(arg(4)); writing.add(op(index==0 ? O.ICONST_1 : O.ICONST_0));
            query(method(id),'paletteWrite','('+obj+'III'+obj+'Z)'+sectionState,writing,false);
        });
        query(method('235963_a_'),'paletteMatches','('+obj+'Ljava/util/function/Predicate;)I',code(arg(0),arg(1)),true);
        guard(method('225497_a'),code(arg(0),arg(1),call(terrain,'nativeCounts','('+obj+countConsumer+')Z')));
        guard(method('186014_b'),code(arg(0),new Var(O.ILOAD,1),
            call('com/nobodiiiii/nexus/LegacyMobTerrain','paletteWritable','('+obj+'I)Z')));
    });
    function lightProvider() {
        var Field = Java.type('org.objectweb.asm.tree.FieldInsnNode');
        return code(arg(0),new Field(O.GETFIELD,'net/minecraft/world/lighting/LightEngine',
            api.mapField('field_215625_a'),'Lnet/minecraft/world/chunk/IChunkLightProvider;'));
    }
    patch('world.lighting.LightEngine',function(method) {
        var args=lightProvider();
        args.add(new Var(O.LLOAD,2)); args.add(arg(4));
        query(method('223405_a'),'face','('+obj+'J'+direction+')Lnet/minecraft/util/math/shapes/VoxelShape;',args,false,optics);
    });
    patch('world.lighting.BlockLightEngine',function(method) {
        var emission=method('215635_d');
        calls(emission,'217298_h',function(i) {
            var args=lightProvider();
            args.add(new Var(O.LLOAD,1));
            args.add(call('net/minecraft/util/math/BlockPos',api.mapMethod('func_218283_e'),'(J)'+pos));
            args.add(call(optics,'emission','(I'+obj+pos+')I'));
            emission.instructions.insert(i,args);
        },1);
    });
    patch('world.server.ServerChunkProvider',function(method) {
        method('217201_a').instructions.insert(code(arg(0),arg(2),
            call(terrain,'lightChanged','('+obj+'Lnet/minecraft/util/math/SectionPos;)V')));
    });
    var actorPrefix = 'com/nobodiiiii/nexus/';
    // Keep the native player map and distance manager as the ticket owner.
    function playerIndex(method) {
        var index=actorPrefix+'ZonePlayerIndex';
        function mode(m) {
            calls(m,'175149_v',function(i) {
                m.instructions.set(i,call(index,'spectator','(Lnet/minecraft/entity/player/ServerPlayerEntity;)Z'));
            },1);
        }
        mode(method('219187_b'));
        mode(method('219201_a_'));
        var distance=method('219217_a');
        calls(distance,'226277_ct_',function(i) {
            distance.instructions.set(i,call(index,'x','('+entityType+')D'));
        },1);
        calls(distance,'226281_cx_',function(i) {
            distance.instructions.set(i,call(index,'z','('+entityType+')D'));
        },1);
    }
    patch('world.spawner.WorldEntitySpawner$EntityDensityManager',function(method,cls) {
        var Method=Java.type('org.objectweb.asm.tree.MethodNode'), Field=Java.type('org.objectweb.asm.tree.FieldInsnNode');
        var table='Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;', counts=actorPrefix+'ZoneSpawnCounts';
        var descriptor='(I'+table+'Lnet/minecraft/world/spawner/MobDensityTracker;)V', ctor=null, field=null;
        for (var j=0;j<cls.fields.size();j++) {
            var f=cls.fields.get(j);
            if (f.desc!==table || (f.access&O.ACC_STATIC)!==0) continue;
            if (field) throw new Error('Epoch Nexus: ambiguous native category table');
            field=f;
        }
        for (var k=0;k<cls.methods.size();k++) {
            var candidate=cls.methods.get(k);
            if (candidate.name==='<init>' && candidate.desc===descriptor) ctor=candidate;
        }
        if (!ctor || !field) throw new Error('Epoch Nexus: missing native category counts');
        named(ctor,'java/lang/Object','<init>',function(i) {
            ctor.instructions.insert(i,code(arg(2),arg(0),call(counts,'bind','('+table+'L'+cls.name+';)'+table),new Var(O.ASTORE,2)));
        },1);
        ctor.maxStack=Math.max(2,ctor.maxStack);
        var publish=new Method(O.ACC_PUBLIC,'nexus$publish','()V',null,null);
        publish.instructions.add(code(arg(0),new Field(O.GETFIELD,cls.name,field.name,table),
            call(counts,'register','(Ljava/lang/Object;)V'),op(O.RETURN)));
        publish.maxLocals=1; publish.maxStack=1;
        cls.methods.add(publish);
        var owns=new Method(O.ACC_PUBLIC,'nexus$owns','(Ljava/lang/Object;)Z',null,null), other=new Label();
        owns.instructions.add(code(arg(0),new Field(O.GETFIELD,cls.name,field.name,table),arg(1),
            new Jump(O.IF_ACMPNE,other),op(O.ICONST_1),op(O.IRETURN),other,new Frame(O.F_SAME,0,null,0,null),
            op(O.ICONST_0),op(O.IRETURN)));
        owns.maxLocals=2; owns.maxStack=2;
        cls.methods.add(owns);
        cls.interfaces.add(counts+'$Census');
    });

    function actorRoot(cls) {
        var guard = Java.type('org.objectweb.asm.tree.TypeInsnNode');
        var jump = Java.type('org.objectweb.asm.tree.JumpInsnNode');
        var label = Java.type('org.objectweb.asm.tree.LabelNode');
        var frame = Java.type('org.objectweb.asm.tree.FrameNode');
        var ids=0, sizes=0, events=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if (m.name !== '<init>') continue;
            var nodes=m.instructions.toArray();
            for(var j=0;j<nodes.length;j++) {
                var h=nodes[j];
                if(h.getOpcode()===O.INVOKEVIRTUAL && h.owner==='java/util/concurrent/atomic/AtomicInteger'
                        && h.name==='incrementAndGet' && h.desc==='()I') {
                    m.instructions.insertBefore(h,new Var(O.ALOAD,0));
                    m.instructions.set(h,new Call(O.INVOKESTATIC,actorPrefix+'ActorLink','allocate',
                        '(Ljava/util/concurrent/atomic/AtomicInteger;Ljava/lang/Object;)I',false));
                    ids++;
                } else if(h.getOpcode()===O.INVOKESTATIC && h.name==='getEntitySizeForge') {
                    h.owner=actorPrefix+'NativeActorEvents'; h.name='size'; sizes++;
                } else if(h.getOpcode()===O.GETSTATIC && h.name==='EVENT_BUS' &&
                          j+1<nodes.length && nodes[j+1].getOpcode()===O.NEW &&
                          nodes[j+1].desc.indexOf('EntityEvent$EntityConstructing')>=0) {
                    var normal=new label(), code=new List();
                    code.add(new Var(O.ALOAD,0));
                    code.add(new guard(O.INSTANCEOF,actorPrefix+'ActorReference'));
                    code.add(new jump(O.IFEQ,normal));
                    code.add(new Insn(O.RETURN));
                    code.add(normal);
                    code.add(new frame(O.F_FULL,1,[cls.name],0,null));
                    m.instructions.insertBefore(h,code);
                    events++;
                }
            }
            m.maxStack+=2;
        }
        if(ids!==1 || sizes!==1 || events!==1)
            throw new Error('Epoch Nexus: entity constructor guards '+ids+'/'+sizes+'/'+events);
        cls.interfaces.add(actorPrefix+'ActorLink$Guarded');
        return cls;
    }

    function actorLists(cls) {
        var hits=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if (m.desc !== '(Lnet/minecraft/entity/Entity;Lnet/minecraft/util/math/AxisAlignedBB;Ljava/util/function/Predicate;)Ljava/util/List;'
             && m.desc !== '(Ljava/lang/Class;Lnet/minecraft/util/math/AxisAlignedBB;Ljava/util/function/Predicate;)Ljava/util/List;') continue;
            m.instructions.insert(code(arg(0),arg(3),call(actorPrefix+'NativeActors','eligible',
                '('+obj+'Ljava/util/function/Predicate;)Ljava/util/function/Predicate;'),new Var(O.ASTORE,3)));
            var nodes=m.instructions.toArray();
            for(var j=0;j<nodes.length;j++) if(nodes[j].getOpcode()===O.ARETURN) {
                var args=new List();
                for(var slot=0;slot<4;slot++) args.add(new Var(O.ALOAD,slot));
                args.add(new Call(O.INVOKESTATIC,actorPrefix+'NativeActors','merge',
                    '(Ljava/util/List;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/List;',false));
                m.instructions.insertBefore(nodes[j],args); hits++;
            }
            m.maxStack+=4;
        }
        if(hits<2) throw new Error('Epoch Nexus: missing entity query hooks');
        return cls;
    }

    function actorPlayers(cls) {
        var hits=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if ((m.access & O.ACC_STATIC)!==0 || m.desc.indexOf('Ljava/util/UUID;')>=0) continue;
            var nodes=m.instructions.toArray();
            for(var j=0;j<nodes.length;j++) {
                var n=nodes[j];
                if(n.getOpcode()!==O.INVOKEINTERFACE || n.owner!==cls.name || n.desc!=='()Ljava/util/List;') continue;
                var code=new List();
                code.add(new Var(O.ALOAD,0));
                code.add(new Call(O.INVOKESTATIC,actorPrefix+'NativeActors','players',
                    '(Ljava/util/List;Ljava/lang/Object;)Ljava/util/List;',false));
                m.instructions.insert(n,code);m.maxStack++;hits++;
            }
        }
        if(!hits) throw new Error('Epoch Nexus: missing native player search');
        return cls;
    }
    patch('world.IEntityReader',function(method,cls) {
        actorPlayers(cls);
        var shapes=method('230318_c_'), actors=actorPrefix+'NativeActors';
        calls(shapes,'175674_a',function(i) {
            shapes.instructions.set(i,call(actors,'collisionCandidates','(L'+cls.name+';'+i.desc.substring(1)));
        },1);
        visit(shapes,function(i) {
            return i.getOpcode()===O.INVOKEDYNAMIC && i.desc==='()Ljava/util/function/Function;'
                && i.bsmArgs[1].getName()===api.mapMethod('func_174813_aQ');
        },function(i) { shapes.instructions.set(i,call(actors,'collisionBoxes',i.desc)); },1);
        var hits=0;
        for (var k=0;k<cls.methods.size();k++) {
            var m=cls.methods.get(k);
            if (m.desc!=='(Lnet/minecraft/util/math/AxisAlignedBB;'+entityType+entityType+')Z'
                || (m.access & O.ACC_SYNTHETIC)===0) continue;
            calls(m,'174813_aQ',function(i) {
                m.instructions.set(i,call(actors,'collisionBox','('+entityType+')Lnet/minecraft/util/math/AxisAlignedBB;'));
            },1);
            hits++;
        }
        if (hits!==1) throw new Error('Epoch Nexus collision shape predicate '+hits);
    });
    patch('entity.Entity',function(method,cls) {
        actorRoot(cls);
        var pick=method('213324_a');
        calls(pick,'217299_a',function(i) {
            pick.instructions.set(i,call(rays,'entityRay','('+worldType+i.desc.substring(1)));
        },1);
        var distance = method('70092_e');
        returns(distance,O.DRETURN,function() {
            return code(arg(0),new Var(O.DLOAD,1),new Var(O.DLOAD,3),new Var(O.DLOAD,5),op(O.DCONST_0),
                call(rays,'distance','(D'+entityType+'DDDD)D'));
        });
        var move = method('213315_a'), state = 'Lnet/minecraft/block/BlockState;';
        var vec='Lnet/minecraft/util/math/vector/Vector3d;';
        calls(move,'213306_e',function(i) {
            move.instructions.insertBefore(i,code(arg(0),call(terrain,'motion','('+vec+entityType+')'+vec),
                op(O.DUP),new Var(O.ASTORE,2)));
        },1);
        visit(move,function(i) {
            return i.getOpcode()==O.PUTFIELD && i.name==api.mapField('field_70122_E');
        },function(i) { move.instructions.insert(i,code(arg(0),call(terrain,'contact','('+entityType+')V'))); },1);
        visit(move,function(i) { return i.getOpcode() === O.INVOKEVIRTUAL && i.name === api.mapMethod('func_184231_a')
                && i.desc === '(DZ'+state+pos+')V'; },function(i) {
            var at = i.getPrevious(), surface = at.getPrevious();
            if (at.getOpcode() !== O.ALOAD || surface.getOpcode() !== O.ALOAD) throw new Error('Missing landing state');
            move.instructions.insert(surface,code(arg(0),arg(at['var']),
                call(terrain,'ground','('+state+'Lnet/minecraft/entity/Entity;'+pos+')'+state),op(O.DUP),
                new Var(O.ASTORE,surface['var'])));
        },1);
    });
    patch('world.IBlockReader',function(method) {
        var clip=method('217299_a');
        returns(clip,O.ARETURN,function() {
            return code(arg(0),arg(1),call(rays,'worldRay','('+hit+obj+'Lnet/minecraft/util/math/RayTraceContext;)'+hit));
        });
    });
    patch('world.IWorldReader',function(method) {
        query(method('175627_a'),'directSignal','('+obj+obj+obj+')I',code(arg(0),arg(1),arg(2)),true);
    });
    patch('world.IBlockDisplayReader',function(method) {
        query(method('226658_a_'),'light','('+obj+'Lnet/minecraft/world/LightType;'+pos+')I',code(arg(0),arg(1),arg(2)),true);
        query(method('226659_b_'),'combined','('+obj+pos+'I)I',code(arg(0),arg(1),new Var(O.ILOAD,2)),true);
    });
    patch('block.AbstractBlock$AbstractBlockState',function(method) {
        query(method('185888_a'),'analog','('+obj+obj+')I',code(arg(1),arg(2)),true);
        query(method('185887_b'),'hardness','('+obj+obj+')I',code(arg(1),arg(2)),true);
        [['200016_a','opacity'],['215703_d','shade'],['200015_d','solid'],['215696_m','blocking']].forEach(function(pair) {
            query(method(pair[0]),pair[1],'('+obj+pos+')I',code(arg(1),arg(2)),true,optics);
        });
        var shapes=method('241482_a_');
        calls(shapes,'196956_a',function(i) {
            shapes.instructions.insertBefore(i,code(new Var(O.ILOAD,3),new Var(O.ILOAD,4)));
            shapes.instructions.set(i,call(terrain,'neighborShape','('+sectionState+direction+sectionState+
                'Lnet/minecraft/world/IWorld;'+pos+pos+'II)'+sectionState));
        },1);
        query(method('215685_b'),'collision','('+obj+pos+')Lnet/minecraft/util/math/shapes/VoxelShape;',code(arg(1),arg(2)),false);
        query(method('196957_g'),'path','('+obj+pos+'Lnet/minecraft/pathfinding/PathType;)I',code(arg(1),arg(2),arg(3)),true);
        guard(method('196950_a'),code(arg(1),arg(2),call(terrain,'nativeCallback','('+obj+pos+')Z')));
    });

    patch('world.World',function(method,cls) {
        actorLists(cls);
        reads(method);
        method('175646_b').instructions.insert(code(arg(0),arg(1),call(terrain,'tileChanged','('+obj+pos+')V')));
        tileLookup(method('175625_s'));
        query(method('241212_a_'),'destroy','('+obj+obj+'Z'+entityType+'I)I',
            code(arg(0),arg(1),new Var(O.ILOAD,2),arg(3),new Var(O.ILOAD,4)),true);
        var set=method('241211_a_');
        named(set,'net/minecraftforge/common/util/BlockSnapshot','create',function(i) {
            set.instructions.set(i,call(terrain,'snapshot',i.desc));
        });
        calls(set,'180495_p',function(i) {
            set.instructions.set(i,call(terrain,'beforeWrite','('+reader+pos+')'+sectionState));
        },2);
        query(set,'placeBlock','('+obj+obj+obj+'II)I',code(arg(0),arg(1),arg(2),new Var(O.ILOAD,3),new Var(O.ILOAD,4)),true);
        query(method('175651_c'),'signal','('+obj+obj+obj+')I',code(arg(0),arg(1),arg(2)),true);
        guard(method('190524_a'),code(arg(0),arg(1),arg(2),arg(3),
            call(terrain,'neighborChanged','('+worldType+pos+block+pos+')Z')));
        var output=method('175666_e');
        named(output,'net/minecraft/block/BlockState','onNeighborChange',function(i) {
            output.instructions.set(i,call(terrain,'neighborOutput','('+sectionState+i.desc.substring(1)));
        });
        write(method('175690_a'));
        write(method('175713_t'));
        wrap(bound(method('217391_K'),nativeHooks),'73660_a','tile',1);
    });
    patch('world.chunk.Chunk',function(method) {
        reads(method);
        var height = method('201576_a');
        returns(height,O.IRETURN,function() {
            return code(arg(0),arg(1),new Var(O.ILOAD,2),new Var(O.ILOAD,3),
                call(terrain,'height','(I'+obj+'Lnet/minecraft/world/gen/Heightmap$Type;II)I'));
        });
        query(method('205751_b'),'chunkLiquid','('+obj+'III)Lnet/minecraft/fluid/FluidState;',
            code(arg(0),new Var(O.ILOAD,1),new Var(O.ILOAD,2),new Var(O.ILOAD,3)),false);
        tileLookup(method('177424_a'));
        guard(method('177426_a'),code(arg(0),arg(1),call(terrain,'nativeDevice','('+obj+pos+')Z')));
        guard(method('177425_e'),code(arg(0),arg(1),call(terrain,'nativeDevice','('+obj+pos+')Z')));
        var set = method('177436_a');
        calls(set,'215705_a',function(i) {
            set.instructions.set(i,call(terrain,'onPlace','('+sectionState+i.desc.substring(1)));
        },1);
        returns(set,O.ARETURN,function() {
            return code(op(O.DUP),arg(0),arg(1),call(nativeHooks,'changed',
                '(Lnet/minecraft/block/BlockState;Lnet/minecraft/world/chunk/Chunk;' + pos + ')V'));
        });
        query(set,'chunk','('+obj+obj+obj+'Z)'+obj,code(arg(0),arg(1),arg(2),new Var(O.ILOAD,3)),false);
    });
    patch('world.server.ServerTickList',function(method) {
        guard(method('205362_a'),code(arg(0),arg(1),call(nativeHooks,'schedule','(' + obj + pos + ')Z')));
        wrap(bound(method('205365_a'),nativeHooks),'222866_a','ticking',2,'net/minecraft/world/chunk/AbstractChunkProvider');
    });
    patch('world.server.ServerWorld',function(method) {
        var particles=method('195601_a');
        calls(particles,'218137_a',function(i) {
            particles.instructions.insertBefore(i,arg(1));
            particles.instructions.set(i,call(tracking,'particleRange','('+pos+
                'Lnet/minecraft/dispenser/IPosition;DLnet/minecraft/entity/player/ServerPlayerEntity;)Z'));
        },1);
        var event=method('147485_a');
        calls(event,'235728_a_',function(i) {
            event.instructions.set(i,call(terrain,'blockEvent','('+sectionState+i.desc.substring(1)));
        },1);
        var random = bound(method('217441_a'),nativeHooks);
        wrap(method('205339_a'),'206880_a','scheduledFluid',1);
        wrap(method('205338_b'),'227033_a_','scheduledBlock',1);
        wrap(random,'227034_b_','randomBlock',1);
        wrap(random,'206891_b','randomFluid',1);
        wrap(random,'176224_k','rain',1);
        function entity(id, slot, reject) {
            guard(method(id),code(arg(0),arg(slot),call(hooks,'entity','(' + obj + obj + ')Z')),false,reject);
        }
        entity('72838_d',1,no());
        entity('217479_a',1);
        entity('217459_a',2);
        function mobility(tick, id, name) {
            calls(method(tick),id,function(i) {
                method(tick).instructions.set(i,call('com/nobodiiiii/nexus/LegacyMobTerrain',name,'('+obj+')V'));
            },1);
        }
        mobility('217479_a','70071_h_','tickMob');
        var tick=method('217479_a');
        named(tick,mob,'tickMob',function(i) {
            tick.instructions.insert(i,code(arg(1),call(terrain,'spaceSupport','('+entityType+')V')));
        });
        mobility('217459_a','70098_U','tickPassenger');
        ['184148_a','217384_a','217378_a'].forEach(function(id) {
            method(id).instructions.insert(code(arg(1),call(nativeHooks,'feedback','(' + player + ')' + player),new Var(O.ASTORE,1)));
        });
        var cracks = method('175715_c');
        visit(cracks,function(i) { return i.getOpcode() == O.IF_ICMPEQ; },function(i) {
            cracks.instructions.insertBefore(i,code(arg(2),call(nativeHooks,'crack','(II' + pos + ')Z')));
            cracks.instructions.set(i,new Jump(O.IFNE,i.label));
        },1);
    });
    patch('entity.LivingEntity',function(method) {
        var hurt=method('70097_a');
        visit(hurt,function(i) {
            return i.getOpcode()===O.PUTFIELD && i.name===api.mapField('field_189751_bG') && i.desc==='J';
        },function(i) {
            hurt.instructions.insert(i,code(arg(0),arg(1),new Var(O.FLOAD,2),
                call(nativeHooks,'afterEffectHurt','(Lnet/minecraft/entity/LivingEntity;Lnet/minecraft/util/DamageSource;F)V')));
        },1);
        returns(method('curePotionEffects'),O.IRETURN,function() {
            return code(arg(0),arg(1),call(nativeHooks,'afterCureItem','('+obj+obj+')V'));
        });
        returns(method('70679_bo'),O.RETURN,function() { return code(arg(0),call(mob,'afterTickEffects','('+obj+')V')); });
        returns(method('195061_cb'),O.IRETURN,function() { return code(arg(0),call(mob,'afterClearEffects','('+obj+')V')); });
    });
    patch('entity.player.ServerPlayerEntity',function(method) {
        var hurt=method('70097_a');
        guard(hurt,code(arg(0),call(hooks,'playerActive','('+obj+')Z')),false,no());
        query(hurt,'companionHurt','('+obj+obj+'F)I',code(arg(0),arg(1),new Var(O.FLOAD,2)),true,nativeHooks);
        guard(method('70645_a'),code(arg(0),call(hooks,'playerActive','('+obj+')Z')));
        // Frozen players still own the native tracker removal queue. Reuse the
        // original batch loop so that retracking can cancel pending removals.
        var tick=method('70071_h_');
        visit(tick,function(i) {
            return i instanceof Call && i.name=='isEmpty' && i.owner=='java/util/List' &&
                i.getPrevious().name==api.mapField('field_71130_g');
        },function(i) {
            var exit=i.getNext(), back=exit.label.getPrevious();
            while (back.getOpcode()<0) back=back.getPrevious();
            var send=back.getPrevious();
            while (send.getOpcode()<0) send=send.getPrevious();
            if (exit.getOpcode()!=O.IFNE || back.getOpcode()!=O.GOTO || send.name!=api.mapMethod('func_147359_a'))
                throw new Error('Unexpected entity removal loop '+exit.getOpcode()+'/'+back.getOpcode()+'/'+send.name);
            var resume=exit.label.getNext();
            while (resume.getOpcode()<0) resume=resume.getNext();
            var active=new Label();
            tick.instructions.insert(send,code(arg(0),call(hooks,'sentRemovals','('+obj+')V')));
            tick.instructions.insertBefore(resume,code(arg(0),call(hooks,'playerActive','('+obj+')Z'),
                new Jump(O.IFNE,active),op(O.RETURN),active,new Frame(O.F_SAME,0,null,0,null)));
            tick.instructions.insert(code(arg(0),call(hooks,'playerTick','('+obj+')Z'),new Jump(O.IFEQ,back.label)));
        },1);
        guard(method('71127_g'),code(arg(0),call(hooks,'playerActive','(' + obj + ')Z')));
    });
    patch('network.play.ServerPlayNetHandler',function(method) {
        wrap(method('147347_a'),'213315_a','movePlayer',1);
        function packet(id) {
            guard(method(id),code(arg(0),arg(1),call(nativeHooks,'packet','(' + obj + obj + ')Z')));
        }
        var tick=method('73660_a');
        calls(tick,'71127_g',function(i) { tick.instructions.set(i,call(mob,'tickPlayer','('+obj+')V')); },1);
        var useOn=bound(method('184337_a'),use);
        wrap(useOn,'219441_a','useOn',1);
        wrap(method('147346_a'),'187250_a','useAir',1);
        guard(method('147347_a'),code(arg(0),call(hooks,'movementPacket','(' + obj + ')Z')));
        guard(method('147348_a'),code(arg(0),call(hooks,'movementPacket','(' + obj + ')Z')));
        guard(method('147357_a'),code(arg(0),arg(1),call(hooks,'playerCommand','(' + obj + obj + ')Z')));
        ['184338_a','147358_a','147340_a','175087_a','210152_a'].forEach(function(id) {
            guard(method(id),code(arg(0),op(O.ICONST_0),call(hooks,'packet','(' + obj + 'Z)Z')));
        });
        ['147351_a','147356_a','147338_a','147344_a','194308_a','147339_a',
            '147345_a','147346_a','184337_a','147355_a','147349_a'].forEach(packet);
    });
    patch('server.management.PlayerList',function(method) {
        var login=method('72355_a');
        calls(login,'72380_a',function(i) {
            var Cast = Java.type('org.objectweb.asm.tree.TypeInsnNode');
            login.instructions.insert(i,code(arg(2),call(hooks,'loginData','('+obj+obj+')'+obj),
                new Cast(O.CHECKCAST,'net/minecraft/nbt/CompoundNBT')));
        },1);
    });
    patch('server.management.PlayerInteractionManager',function(method) {
        var on=bound(method('219441_a'),use);
        calls(on,'196084_a',function(i) {
            on.instructions.insertBefore(i,code(arg(1),arg(3),arg(4),arg(5),
                call(use,'beforeItem','('+obj+obj+obj+obj+')V')));
        },2);
    });
    patch('network.NetworkManager',function(method) {
        var send=method('150732_b');
        // One task switches the channel protocol. Only wrap the packet writer.
        visit(send,function(i) {
            return i instanceof Call && i.owner=='io/netty/channel/EventLoop' && i.name=='execute'
                && i.getPrevious().getOpcode()==O.INVOKEDYNAMIC && i.getPrevious().desc.indexOf('Lnet/minecraft/network/IPacket;')>=0;
        },function(i) {
            send.instructions.insertBefore(i,code(arg(0),call(nativeHooks,'useSend','('+runnable+obj+')'+runnable)));
        },1);
    });
    patch('network.PacketThreadUtil',function(method) {
        var dispatch=method('218797_a');
        named(dispatch,'net/minecraft/util/concurrent/ThreadTaskExecutor','execute',function(i) {
            dispatch.instructions.insertBefore(i,code(arg(1),call(nativeHooks,'useTask','('+runnable+obj+')'+runnable)));
        });
    });
    patch('network.PacketBuffer',function(method) {
        var packet=method('218668_a');
        calls(packet,'216347_e',function(i) {
            packet.instructions.set(i,call(rays,'blockPoint','('+hit+')Lnet/minecraft/util/math/vector/Vector3d;'));
        },1);
    });
    patch('network.play.server.SChangeBlockPacket',function(method,cls) {
        var hits=0;
        for (var i=0;i<cls.methods.size();i++) {
            var ctor=cls.methods.get(i);
            if (ctor.name!='<init>' || ctor.desc!='('+reader+pos+')V') continue;
            calls(ctor,'180495_p',function(node) {
                ctor.instructions.set(node,call(terrain,'packetBlock','('+reader+pos+')'+sectionState));
                hits++;
            },1);
        }
        if (hits!=1) throw new Error('Missing block packet storage read');
    });
    patch('util.concurrent.ThreadTaskExecutor',function(method) {
        var run=method('213166_h');
        named(run,'java/lang/Runnable','run',function(i) {
            run.instructions.set(i,call(terrain,'runTask','('+runnable+')V'));
        });
    });
    patch('server.MinecraftServer',function(method) {
        var children=method('71190_q'), worlds='[Lnet/minecraft/world/server/ServerWorld;';
        named(children,'net/minecraft/server/MinecraftServer','getWorldArray',function(i) {
            children.instructions.insert(i,code(arg(0),call(nativeHooks,'tickingWorlds','('+worlds+obj+')'+worlds)));
        });
        var wait = method('213202_o');
        calls(wait,'213161_c',function(i) {
            wait.instructions.insertBefore(i,call(hooks,'inputCondition',
                '(Ljava/util/function/BooleanSupplier;)Ljava/util/function/BooleanSupplier;'));
        },1);
    });
    patch('server.integrated.IntegratedServer',function(method) {
        guard(method('195565_a'),code(call(hooks,'allowLan','()Z')),false,no());
        var tick = method('71217_p');
        calls(tick,'147113_T',function(i) { tick.instructions.insert(i,call(hooks,'paused','(Z)Z')); },1);
    });
    patch('client.MainWindow',function(method) {
        guard(method('198077_g'),code(call(hooks,'fullscreen','()Z')),true);
        guard(method('198113_j'),code(call('com/nobodiiiii/nexus/LegacyControls','borderless','()Z')),
            true,code(op(O.ICONST_1),op(O.IRETURN)));
    });
    // Only the local GLFW entrypoints. Forwarded menu events call Screen directly.
    function keyEvents(m,count) {
        calls(m,'197980_a',function(i) {
            m.instructions.set(i,call(nativeHooks,'useKey','('+obj+'Z)V'));
        },count);
    }
    patch('client.KeyboardListener',function(method) {
        keyEvents(method('197961_a'),3);
        ['197961_a','197963_a'].forEach(function(id) {
            guard(method(id),code(call(hooks,'blocksInput','()Z')),true);
        });
    });
    patch('client.MouseHelper',function(method) {
        keyEvents(method('198023_a'),1);
        var turn=method('198028_a'), scroll=method('198020_a');
        calls(turn,'195049_a',function(i) { turn.instructions.set(i,call(nativeHooks,'turn','('+obj+'DD)V')); },1);
        calls(scroll,'195409_a',function(i) { scroll.instructions.insertBefore(i,call(nativeHooks,'wheel','(D)D')); },1);
        ['198023_a','198022_b','198020_a','198034_i','198028_a'].forEach(function(id) {
            guard(method(id),code(call(hooks,'blocksInput','()Z')),true);
        });
    });
    patch('client.Minecraft',function(method) {
        guard(method('184117_aA'),code(call(hooks,'blocksInput','()Z')),true);
        guard(method('238191_a_'),code(arg(1),call(hooks,'canOpenWorld','(Ljava/lang/String;)Z')),false);
        var loop = method('195542_b');
        wrap(loop,'227802_e_','updateDisplay',1);
        visit(loop,function(i) {
            return i instanceof Call && i.owner == 'com/mojang/blaze3d/systems/RenderSystem'
                && i.name == 'limitDisplayFPS' && i.desc == '(I)V';
        },function(i) { loop.instructions.set(i,call(hooks,'limit',i.desc)); },1);
        guard(method('147116_af'),code(op(O.ICONST_1),call(hooks,'click','(Z)Z')),true);
        var right=method('147121_ag');
        named(right,'net/minecraft/util/Hand','values',function(i) {
            right.instructions.insert(i,code(call(hooks,'hands','(['+obj+')['+obj),
                new (Java.type('org.objectweb.asm.tree.TypeInsnNode'))(O.CHECKCAST,'[Lnet/minecraft/util/Hand;')));
        });
        calls(right,'187101_a',function(i) {
            right.instructions.insertBefore(i,code(op(O.DUP),call(hooks,'airFallback','(Ljava/lang/Enum;)V')));
            right.instructions.insert(i,code(op(O.ACONST_NULL),call(hooks,'airFallback','(Ljava/lang/Enum;)V')));
        },1);
        guard(right,code(op(O.ICONST_0),call(hooks,'click','(Z)Z')),true);
        var keys=method('184117_aA');
        // Keep the first held-key read used to release an existing use.
        visit(keys,function(i) {
            if (!(i instanceof Call) || i.getPrevious()==null || i.getPrevious().getOpcode()!=O.GETFIELD ||
                    i.getPrevious().name!=api.mapField('field_74313_G')) return false;
            return i.name==api.mapMethod('func_151468_f') ||
                i.name==api.mapMethod('func_151470_d') && i.getNext().getOpcode()==O.IFEQ;
        },function(i) {
            keys.instructions.set(i,call(hooks,i.name==api.mapMethod('func_151468_f') ? 'consumeUse' : 'repeatUse','('+obj+')Z'));
        },3);
        guard(method('147115_a'),code(new Var(O.ILOAD,1),call(hooks,'hold','(Z)Z')),true);
        method('213231_b').instructions.insert(call(hooks,'cleanup','()V'));
    });
    patch('net.minecraftforge.common.ForgeHooks',function(method) {
        var pick=method('onPickBlock');
        named(pick,'net/minecraft/block/BlockState','getPickBlock',function(i) {
            pick.instructions.set(i,call(nativeHooks,'pickItem','('+sectionState+i.desc.substring(1)));
        });
    });
    patch('client.multiplayer.PlayerController',function(method) {
        function prediction(m,blockTarget) {
            calls(m,'185141_a',function(i) {
                var branch=i.getNext();
                if (branch.getOpcode()!=(blockTarget ? O.IFNE : O.IFEQ)) throw new Error('Unexpected prediction branch '+m.name);
                var args=code(arg(1),arg(3),blockTarget ? arg(4) : op(O.ACONST_NULL),
                    call('com/nobodiiiii/nexus/ZoneHeldUse','deferPrediction','('+obj+'Ljava/lang/Enum;'+obj+')Z'));
                if (blockTarget) {
                    args.add(new Jump(O.IFNE,branch.label));
                    var start=branch.getNext();
                    while (start.getOpcode()<0) start=start.getNext();
                    m.instructions.insertBefore(start,args);
                } else {
                    args.add(op(O.IOR));
                    m.instructions.insertBefore(branch,args);
                }
            },1);
            bound(m,use);
        }
        prediction(method('217292_a'),true);
        prediction(method('187101_a'),false);
    });
    patch('client.entity.player.ClientPlayerEntity',function(method) {
        guard(method('175161_p'),code(call(hooks,'clientActive','()Z')));
        guard(method('70636_d'),code(call(hooks,'clientActive','()Z')));
    });
    patch('client.renderer.GameRenderer',function(method) {
        guard(method('228378_a_'),code(call(hooks,'drawWorld','()Z')),false);
        var render = method('195458_a');
        visit(render,function(i) {
            return i instanceof Call && i.owner == 'net/minecraftforge/client/ForgeHooksClient' && i.name == 'drawScreen';
        },function(i) { render.instructions.set(i,call(nativeHooks,'drawScreen',i.desc)); },1);
    });
    patch('client.gui.screen.Screen',function(method) {
        ['231173_s_','231172_r_','231174_t_'].forEach(function(id,index) {
            returns(method(id),O.IRETURN,function() {
                return code(op(O.ICONST_1 + (1 << index) - 1),call(nativeHooks,'modifier','(ZI)Z'));
            });
        });
    });
    patch('client.renderer.chunk.ChunkRenderDispatcher$ChunkRender$RebuildTask',function(method) {
        var compile = method('228940_a_');
        for (var i = compile.instructions.getFirst(); i !== null; i = i.getNext()) {
            if (i.getOpcode() != O.INVOKEVIRTUAL || i.owner != 'net/minecraft/client/renderer/BlockRendererDispatcher') continue;
            var model = i.name == 'renderModel' && i.desc.endsWith('Lnet/minecraftforge/client/model/data/IModelData;)Z');
            var fluid = i.name == api.mapMethod('func_228794_a_') && i.desc.endsWith('Lnet/minecraft/fluid/FluidState;)Z');
            if (!model && !fluid) continue;
            i.setOpcode(O.INVOKESTATIC);
            i.desc = '(L' + i.owner + ';' + i.desc.substring(1);
            i.owner = nativeHooks;
            i.name = model ? 'emitBlock' : 'emitFluid';
        }
    });
    patch('world.server.ChunkHolder',function(method) {
        var send=method('219293_a'), stream='Ljava/util/stream/Stream;';
        calls(send,'219097_a',function(i) {
            send.instructions.insert(i,code(arg(0),call(tracking,'viewers','('+stream+'Lnet/minecraft/world/server/ChunkHolder;)'+stream)));
        },1);
    });
    patch('client.multiplayer.ClientChunkProvider',function(method) {
        var cache='Lnet/minecraft/client/multiplayer/ClientChunkProvider;', chunk='Lnet/minecraft/world/chunk/Chunk;';
        function coords() { return code(arg(0),new Var(O.ILOAD,1),new Var(O.ILOAD,2)); }
        query(method('212849_a_'),'get','('+cache+'II)'+chunk,coords(),false,spaceClient);
        var replace=method('228313_a_'), loads=coords();
        loads.add(code(arg(3),arg(4),arg(5),new Var(O.ILOAD,6),new Var(O.ILOAD,7)));
        query(replace,'replace','('+cache+replace.desc.substring(1),loads,false,spaceClient);
        var drop=coords();
        drop.add(call(spaceClient,'drop','('+cache+'II)V'));
        method('73234_b').instructions.insert(drop);
    });
    patch('client.world.ClientWorld',function(method) {
        returns(method('73029_E'),O.RETURN,function() {
            return code(arg(0),new Var(O.ILOAD,1),new Var(O.ILOAD,2),new Var(O.ILOAD,3),arg(5),new Var(O.ILOAD,6),
                call(spaceClient,'animate','(Lnet/minecraft/client/world/ClientWorld;IIILjava/util/Random;Z)V'));
        });
        var tick=method('217418_a');
        calls(tick,'70071_h_',function(i) {
            tick.instructions.insert(i,code(arg(1),call(terrain,'spaceSupport','('+entityType+')V')));
        },1);
    });
    patch('client.renderer.WorldRenderer',function(method) {
        var world = bound(method('228426_a_'),nativeHooks);
        var particle=method('195469_b');
        calls(particle,'186679_c',function(i) {
            particle.instructions.set(i,call(spaceClient,'particleDistance','(Lnet/minecraft/util/math/vector/Vector3d;DDD)D'));
        },1);
        visit(world,function(i) { return i.getOpcode()===O.LDC && i.cst==='blockentities'; },function(i) {
            world.instructions.insert(i.getNext(),code(arg(1),new Var(O.FLOAD,2),arg(6),arg(20),
                call(spaceClient,'render','(Lcom/mojang/blaze3d/matrix/MatrixStack;FLnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/client/renderer/culling/ClippingHelper;)V')));
        },1);
        named(world,'net/minecraft/client/particle/ParticleManager','renderParticles',function(i) {
            world.instructions.set(i,call(nativeHooks,'particles','(L'+i.owner+';'+i.desc.substring(1)));
        },2);
        ['228424_a_','228425_a_','228438_a_','228447_c_','228429_a_'].forEach(function(id) {
            guard(method(id),code(call(hooks,'drawEnvironment','()Z')));
        });
        query(method('228420_a_'),'lightColor','(Lnet/minecraft/world/IBlockDisplayReader;'+sectionState+pos+')I',
            code(arg(0),arg(1),arg(2)),true,optics);
        world.instructions.insert(code(arg(1),arg(6),arg(9),call(nativeHooks,'camera',
            '(Lcom/mojang/blaze3d/matrix/MatrixStack;Lnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/util/math/vector/Matrix4f;)V')));
        var layer = method('228441_a_'), renderType = 'Lnet/minecraft/client/renderer/RenderType;', desc = '(' + renderType + ')V';
        // Snapshot from the caller; replacing the native draw method must not erase this optional hook.
        var nodes = world.instructions.toArray();
        for (var index = 0; index < nodes.length; index++) {
            var draw = nodes[index];
            if (!(draw instanceof Call) || draw.owner != 'net/minecraft/client/renderer/WorldRenderer'
                    || draw.name != layer.name || draw.desc != layer.desc) continue;
            var type = draw.getPrevious();
            while (type !== null && (type.getOpcode() < 0 || type.getOpcode() == O.DLOAD || type.getOpcode() == O.ALOAD))
                type = type.getPrevious();
            if (!(type instanceof Call) || type.getOpcode() != O.INVOKESTATIC
                    || type.owner != 'net/minecraft/client/renderer/RenderType' || type.desc != '()' + renderType) continue;
            world.instructions.insert(type,code(op(O.DUP),call(nativeHooks,'markSolidLayer',desc)));
            world.instructions.insert(draw,call(nativeHooks,'afterNativeTerrainLayer','()V'));
        }
        // Both iterator directions share the same visible list. Only the reverse path calls size().
        named(layer,'it/unimi/dsi/fastutil/objects/ObjectList','listIterator',function(i) {
            layer.instructions.insertBefore(i,code(op(O.DUP2),op(O.POP),arg(1),
                call(nativeHooks,'meshPass','(Ljava/util/List;'+renderType+')V')));
        });
        var section='Lnet/minecraft/client/renderer/chunk/ChunkRenderDispatcher$';
        calls(layer,'178571_g',function(i) {
            layer.instructions.insertBefore(i,op(O.DUP));
            layer.instructions.insert(i,code(op(O.DUP_X1),arg(1),
                call(nativeHooks,'mesh','('+section+'ChunkRender;'+section+'CompiledChunk;'+renderType+')V')));
        },1);
        calls(layer,'178568_j',function(i) {
            layer.instructions.insert(i,code(op(O.DUP),arg(1),call(nativeHooks,'transparentSection','('+pos+renderType+')V')));
        },1);
        layer.instructions.insert(code(arg(1),call(nativeHooks,'beforeLayer',desc)));
        returns(layer,O.RETURN,function() { return code(arg(1),call(nativeHooks,'afterLayer',desc)); });
        guard(method('228418_a_'),code(arg(1),call(hooks,'drawActor','(' + obj + ')Z')));
    });
    patch('client.renderer.tileentity.TileEntityRendererDispatcher',function(method) {
        guard(method('228850_a_'),code(arg(1),call(hooks,'drawActor','(' + obj + ')Z')));
    });
    patch('client.particle.ParticleManager',function(method) {
        method('78873_a').instructions.insert(code(arg(1),call(spaceClient,'born','(Lnet/minecraft/client/particle/Particle;)V'),
            arg(1),call(hooks,'particleBorn','(' + obj + ')V')));
        // Forge moves particle dispatch into its frustum-aware overload.
        var particles=method('renderParticles');
        particles.instructions.insert(call(hooks,'beginParticles','()V'));
        wrap(particles,'225606_a_','particle',1);
        returns(particles,O.RETURN,function() { return code(call(hooks,'endParticles','()V')); });
    });
    return result;
}
