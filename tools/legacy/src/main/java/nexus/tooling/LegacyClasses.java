package nexus.tooling;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;

import static org.objectweb.asm.Opcodes.*;

/**
 * Build-only pass over the Minecraft-independent code. No runtime agent, bundled JDK or ASM.
 * javac 17 supplies type checking, flow analysis and ordinary stack maps. Unsupported references
 * stop the build instead of appearing as missing methods when an old world is opened.
 */
public final class LegacyClasses {
    private static final String COMPAT = "com/nobodiiiii/nexus/compat/Java8";
    private static final Map<String,String> TYPES = Map.of(
        "java/lang/Record", "java/lang/Object",
        "java/util/HexFormat", COMPAT + "$Hex",
        "java/util/zip/CRC32C", COMPAT + "$Crc32c"
    );
    private final Map<String,ClassNode> classes = new TreeMap<>();
    private final Set<String> shims = new HashSet<>();

    public static void main(String[] args) throws IOException {
        var compiler = new LegacyClasses();
        for (int i = 3; i < args.length; i++) compiler.read(Path.of(args[i]));
        try (var api = new Java8Api(Path.of(args[0]), Path.of(args[1]))) {
            compiler.emit(Path.of(args[2]), api);
        }
    }

    private void read(Path input) throws IOException {
        try (var files = Files.walk(input)) {
            for (var file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                var node = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(node, 0);
                if (classes.put(node.name, node) != null) throw new IllegalArgumentException("Duplicate " + node.name);
            }
        }
    }

    private void emit(Path output, Java8Api api) throws IOException {
        ClassNode compat = Objects.requireNonNull(classes.get(COMPAT), COMPAT);
        for (var m : compat.methods) if ((m.access & ACC_STATIC) != 0) shims.add(m.name + m.desc);
        for (ClassNode node : classes.values()) {
            if ((node.access & ACC_RECORD) != 0) new RecordMethods(node);
            node.version = V1_8;
            node.nestHostClass = null;
            node.nestMembers = null;
            node.permittedSubclasses = null;
            for (MethodNode method : node.methods) {
                for (var insn : method.instructions.toArray()) {
                    if (insn instanceof MethodInsnNode call) {
                        expose(node, call.owner, call.name, call.desc, call.getOpcode() == INVOKEVIRTUAL);
                        adapt(method.instructions, call);
                    } else if (insn instanceof FieldInsnNode field) {
                        expose(node, field.owner, field.name, field.desc, false);
                    } else if (insn instanceof InvokeDynamicInsnNode indy) {
                        if (!indy.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory"))
                            throw new IllegalArgumentException("Unsupported bootstrap in " + node.name + ": " + indy.bsm);
                        for (Object arg : indy.bsmArgs) if (arg instanceof Handle h)
                            expose(node, h.getOwner(), h.getName(), h.getDesc(), h.getTag() == H_INVOKEVIRTUAL);
                    }
                }
            }
        }
        var types = new SimpleRemapper(TYPES);
        for (ClassNode node : classes.values()) {
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(new ClassRemapper(writer, types));
            byte[] code = writer.toByteArray();
            api.verify(code);
            Path file = output.resolve(node.name + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, code);
        }
        System.out.println("Linked " + classes.size() + " shared classes for Java 8");
    }

    // Java 8 lacks nestmate access. Relax just the private members referenced from siblings,
    // plus javac 17 private invokevirtual targets. No class or member becomes public.
    private void expose(ClassNode from, String owner, String name, String descriptor, boolean virtual) {
        if (!virtual && from.name.equals(owner)) return;
        ClassNode node = classes.get(owner);
        if (node == null) return;
        if (descriptor.startsWith("(")) {
            for (var m : node.methods) {
                if (name.equals(m.name) && descriptor.equals(m.desc) && (m.access & ACC_PRIVATE) != 0) {
                    if ((node.access & ACC_INTERFACE) != 0) throw new IllegalStateException("Private interface method " + name);
                    m.access &= ~ACC_PRIVATE;
                }
            }
        } else for (var field : node.fields) {
            if (name.equals(field.name) && descriptor.equals(field.desc)) field.access &= ~ACC_PRIVATE;
        }
    }

    private void adapt(InsnList code, MethodInsnNode call) {
        String owner = call.owner;
        String method = call.name;
        String descriptor = call.desc;
        if (!owner.startsWith("java/") && !owner.startsWith("com/google/gson/")) return;
        if (owner.equals("com/google/gson/JsonArray") && method.equals("<init>") && descriptor.equals("(I)V")) {
            code.insertBefore(call, new InsnNode(POP));
            call.desc = "()V";
            return;
        }
        if (owner.startsWith("java/nio/") && owner.endsWith("Buffer") && descriptor.endsWith(")L" + owner + ";")
                && Set.of("clear","flip","limit","position","mark","reset","rewind").contains(method)) {
            call.desc = descriptor.substring(0, descriptor.indexOf(')') + 1) + "Ljava/nio/Buffer;";
            code.insert(call, new TypeInsnNode(CHECKCAST, owner));
            return;
        }
        if (method.equals("of") && Set.of("java/util/List","java/util/Set","java/util/Map").contains(owner)
                && !descriptor.startsWith("([")) {
            int arity = Type.getArgumentTypes(descriptor).length;
            code.insertBefore(call, new IntInsnNode(BIPUSH, arity));
            code.insertBefore(call, new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
            for (int i = arity - 1; i >= 0; i--) {
                code.insertBefore(call, new InsnNode(DUP_X1));
                code.insertBefore(call, new InsnNode(SWAP));
                code.insertBefore(call, new IntInsnNode(BIPUSH, i));
                code.insertBefore(call, new InsnNode(SWAP));
                code.insertBefore(call, new InsnNode(AASTORE));
            }
            descriptor = "([Ljava/lang/Object;)" + Type.getReturnType(descriptor);
        }
        if ((method.equals("readNBytes") || method.equals("readAllBytes")) && owner.endsWith("InputStream"))
            owner = "java/io/InputStream";
        if (method.equals("toArray") && Set.of("java/util/List","java/util/Set").contains(owner)) owner = "java/util/Collection";
        String shim = owner.substring(owner.lastIndexOf('/') + 1) + "_" + method;
        if (call.getOpcode() != INVOKESTATIC) descriptor = "(L" + owner + ";" + descriptor.substring(1);
        if (shims.contains(shim + descriptor))
            code.set(call, new MethodInsnNode(INVOKESTATIC, COMPAT, shim, descriptor, false));
    }
}
