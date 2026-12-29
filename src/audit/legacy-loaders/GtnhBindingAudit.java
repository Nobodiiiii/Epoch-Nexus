import com.gtnewhorizons.angelica.glsm.redirect.GLSMRedirector;
import com.gtnewhorizons.retrofuturabootstrap.api.ClassNodeHandle;
import me.eigenraven.lwjgl3ify.rfb.transformers.LwjglRedirectTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.util.*;
import java.util.jar.JarFile;

/** Run the shipped redirectors against the release. No LaunchWrapper boot, game classes or graphics initialization. */
public final class GtnhBindingAudit {
    private static final Map<String, Set<String>> METHODS = new HashMap<>();

    private static Set<String> signatures(String owner) throws IOException {
        if (METHODS.containsKey(owner)) return METHODS.get(owner);
        var result = new HashSet<String>();
        try (var bytes = GtnhBindingAudit.class.getResourceAsStream("/" + owner + ".class")) {
            if (bytes == null) throw new IOException("Missing Angelica owner " + owner);
            var klass = new org.objectweb.asm.tree.ClassNode();
            new ClassReader(bytes).accept(klass, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (var m : klass.methods) {
                if ((m.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))
                    result.add(m.name + m.desc);
            }
        }
        METHODS.put(owner, result);
        return result;
    }

    public static void main(String[] args) throws Exception {
        var gl = new GLSMRedirector();
        var rfb = new LwjglRedirectTransformer();
        Set<String> symbols = new HashSet<>(), converted = new TreeSet<>();
        int direct = 0;
        try (var jar = new JarFile(args[0])) {
            var manifest = jar.getManifest();
            for (var entry : Collections.list(jar.entries())) {
                if (!entry.getName().endsWith(".class")) continue;
                byte[] code;
                try (var in = jar.getInputStream(entry)) { code = in.readAllBytes(); }
                var handle = new ClassNodeHandle(code);
                String name = entry.getName().replace('/', '.').replace(".class", "");
                if (rfb.shouldTransformClass(null, null, null, name, handle)) direct++;
                if (rfb.shouldTransformClass(null, null, manifest, name, handle))
                    throw new AssertionError("LWJGL3ify would replace native bindings in " + name);
                if (!gl.shouldTransform(code)) continue;
                var type = handle.getNode();
                if (!gl.transformClassNode(name, type, true)) continue; // Lwjgl3ify-Aware manifest
                for (var m : type.methods) for (var insn : m.instructions) {
                    if (!(insn instanceof MethodInsnNode call) || !call.owner.startsWith("com/gtnewhorizons/angelica/glsm/")) continue;
                    String id = call.owner + "." + call.name + call.desc;
                    if (!signatures(call.owner).contains(call.name + call.desc)) throw new AssertionError("Unresolved GL redirect " + id);
                    symbols.add(id);
                    converted.add(call.name);
                }
            }
        }
        if (direct < 5 || !converted.containsAll(List.of("glLoadMatrix", "glGetFloat", "glBindFramebuffer", "glUseProgram")))
            throw new AssertionError("Missing native camera or compositing redirects " + converted);
        System.out.println("PASS GTNH actual LWJGL3ify and Angelica ASM transformers, " + direct
            + " classes preserve LWJGL 3, " + symbols.size() + " redirected methods verified");
    }
}
