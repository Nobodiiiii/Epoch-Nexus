import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.util.*;
import java.util.jar.JarFile;

/**
 * Read the actual Mixin declarations and the Forge SRG caller. Does not load any mods.
 * The two replacement terrain renderers are independent fixtures, never a combined classpath.
 */
public final class RenderAnchorAudit {
    private static final String TERRAIN = "net/minecraft/client/renderer/RenderGlobal";
    private static final String CAMERA = "net/minecraft/client/renderer/EntityRenderer";
    private static final String LAYER = "(Lnet/minecraft/util/BlockRenderLayer;DILnet/minecraft/entity/Entity;)I";
    private static final Set<String> LAYERS = Set.of("renderBlockLayer","func_174977_a");
    private static final Set<String> ANCHORS = Set.of("func_175068_a","renderWorldPass","func_78479_a","setupCameraTransform");

    private static ClassNode node(byte[] code, boolean annotationsOnly) {
        var type = new ClassNode();
        new ClassReader(code).accept(type, annotationsOnly ? ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES : 0);
        return type;
    }

    private static List<AnnotationNode> all(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        var result = new ArrayList<AnnotationNode>();
        if (visible != null) result.addAll(visible);
        if (invisible != null) result.addAll(invisible);
        return result;
    }

    private static String text(Object value) {
        if (value instanceof AnnotationNode a) return a.desc + text(a.values);
        if (value instanceof List<?> list) return list.stream().map(RenderAnchorAudit::text).reduce("", (a,b) -> a+" "+b);
        if (value instanceof Type type) return type.getInternalName();
        return String.valueOf(value).replace('.','/');
    }

    private static boolean mentions(String value, Set<String> names) {
        for (var name : names) if (value.contains(name)) return true;
        return false;
    }

    private static void caller(String path) throws Exception {
        boolean found = false;
        try (var jar = new JarFile(path)) {
            var type = node(jar.getInputStream(jar.getJarEntry(CAMERA + ".class")).readAllBytes(),false);
            for (var method : type.methods) if (method.name.equals("func_175068_a")) {
                boolean translucent = false;
                for (var op : method.instructions) {
                    if (op instanceof org.objectweb.asm.tree.FieldInsnNode field &&
                            field.owner.endsWith("/BlockRenderLayer")) translucent = field.name.equals("TRANSLUCENT");
                    if (op instanceof org.objectweb.asm.tree.MethodInsnNode call && translucent && call.owner.equals(TERRAIN)
                            && LAYERS.contains(call.name) && call.desc.equals(LAYER)) found = true;
                }
            }
        }
        if (!found) throw new AssertionError("Missing Forge SRG translucent layer caller");
    }

    public static void main(String[] args) throws Exception {
        caller(args[0]);
        for (int i = 1; i < args.length; i++) {
            int mixins = 0, references = 0;
            var changed = new TreeSet<String>();
            try (var jar = new JarFile(args[i])) {
                for (var file : Collections.list(jar.entries())) {
                    if (!file.getName().endsWith(".class") || file.getName().startsWith("META-INF/")) continue;
                    byte[] code;
                    try (var in = jar.getInputStream(file)) { code = in.readAllBytes(); }
                    String pool = new String(code, java.nio.charset.StandardCharsets.ISO_8859_1).replace('.','/');
                    if (!pool.contains(CAMERA) && !pool.contains(TERRAIN)) continue;
                    if (mentions(pool, ANCHORS)) references++;
                    var type = node(code,true);
                    for (var annotation : all(type.visibleAnnotations,type.invisibleAnnotations)) {
                        if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")) continue;
                        var targets = text(annotation.values);
                        boolean renderer = targets.contains(TERRAIN), camera = targets.contains(CAMERA);
                        if (!renderer && !camera) continue;
                        mixins++;
                        for (var method : type.methods) for (var hook : all(method.visibleAnnotations,method.invisibleAnnotations)) {
                            boolean overwrite = hook.desc.endsWith("/Overwrite;");
                            String selectors = text(hook.values);
                            if (renderer && (overwrite && LAYERS.contains(method.name) && method.desc.equals(LAYER)
                                    || hook.desc.endsWith("/Inject;") && mentions(selectors,LAYERS)))
                                changed.add(overwrite ? "overwrite" : "inject");
                            if (camera && (overwrite && ANCHORS.contains(method.name)
                                    || (hook.desc.endsWith("/Redirect;") || hook.desc.endsWith("/WrapOperation;"))
                                        && mentions(selectors,LAYERS) && mentions(selectors,ANCHORS)))
                                throw new AssertionError("Check the new camera or terrain call replacement in " + type.name);
                        }
                    }
                }
            }
            String name = java.nio.file.Path.of(args[i]).getFileName().toString();
            if (name.startsWith("Nothirium-") && !changed.contains("inject") ||
                name.contains("celeritas-forge") && !changed.contains("overwrite"))
                throw new AssertionError("Missing intended terrain hook in " + name);
            System.out.println("PASS " + name + " direct caller conflict scan, render mixins=" + mixins
                + ", camera references=" + references + ", terrain changes=" + changed);
        }
    }
}
