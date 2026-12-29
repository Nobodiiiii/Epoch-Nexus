package com.nobodiiiii.nexus;

import java.io.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory;

/** Apply the release script against both actual vanilla namespaces, including the constructor frames. */
final class ActorHookChecks {
    private static ClassNode read(String name, String jar) throws Exception {
        var type=new ClassNode();
        try (var file=jar==null?null:new JarFile(jar);
             var in=jar==null ? ActorHookChecks.class.getClassLoader().getResourceAsStream(name+".class")
                : file.getInputStream(file.getJarEntry(name+".class"))) {
            new ClassReader(in).accept(type,0);
        }
        return type;
    }

    static void verify(String script) throws Exception {
        var js=new NashornScriptEngineFactory().getScriptEngine(name->name.startsWith("org.objectweb.asm."));
        js.eval(script.replace("var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');",
            "var ASMAPI={mapMethod:function(name){return name;},log:function(){}};"));
        js.eval("var hooks=initializeCoreMod();");
        for(boolean production:new boolean[]{false,true}) {
            String path=production?System.getProperty("nexus.audit.handoffSrg"):null;
            if (production && path==null) continue;
            for(String hook:new String[]{"entity_argument","entity_enumeration","entity_players","entity_brain"}) {
                String cls=js.eval("var patch=hooks."+hook+";patch.target.name").toString().replace('.','/');
                var type=read(cls,path);
                js.put("inputClass",type);
                js.eval("patch.transformer(inputClass)");
                int calls=0;
                for(var m:type.methods) {
                    boolean changed=false;
                    for(var ins:m.instructions) {
                        if (!(ins instanceof MethodInsnNode call) || !call.owner.startsWith("com/nobodiiiii/nexus/"))continue;
                        var host=read(call.owner,null);
                        if(host.methods.stream().noneMatch(t->t.name.equals(call.name)&&t.desc.equals(call.desc)
                            && (t.access&9)==9))throw new AssertionError("Missing actor hook "+call.owner+"."+call.name+call.desc);
                        changed=true;
                        calls++;
                    }
                    if (changed) new Analyzer<>(new BasicVerifier()).analyze(cls,m);
                }
                if (hook.equals("entity_argument") && (!type.interfaces.contains("com/nobodiiiii/nexus/ActorLink$Guarded")
                        || calls!=2)) throw new AssertionError("Unsafe view construction "+cls);
                if (calls==0 && !hook.equals("entity_brain")) throw new AssertionError("No call "+hook);
                var out=new ClassWriter(0);
                type.accept(out);
                new ClassReader(out.toByteArray()).accept(new ClassNode(),ClassReader.EXPAND_FRAMES);
            }
        }
        System.out.println("PASS native entity argument and spatial query hooks");
    }
}
