package nexus.tooling;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;

/** Link every JDK and Gson reference against the actual minimum runtime, including lambda targets. */
final class Java8Api extends Remapper implements AutoCloseable {
    private final List<ZipFile> jars = new ArrayList<>();
    private final Map<String, ClassNode> types = new HashMap<>();
    private final Map<String, String> failures = new TreeMap<>();
    private String source;

    Java8Api(Path home, Path gson) throws IOException {
        for (String file : List.of("rt.jar", "jce.jar", "jsse.jar")) {
            jars.add(new ZipFile(home.resolve("jre/lib/" + file).toFile()));
        }
        jars.add(new ZipFile(gson.toFile()));
    }

    private boolean checked(String name) {
        return name.startsWith("java/") || name.startsWith("javax/") ||
            name.startsWith("com/google/gson/") || name.startsWith("com/sun/");
    }

    private ClassNode type(String name) {
        if (types.containsKey(name)) return types.get(name);
        for (var jar : jars) {
            var entry = jar.getEntry(name + ".class");
            if (entry == null) continue;
            try (var in = jar.getInputStream(entry)) {
                var node = new ClassNode();
                new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                types.put(name, node);
                return node;
            } catch (IOException failed) { throw new IllegalStateException(failed); }
        }
        types.put(name, null);
        return null;
    }

    private boolean has(String owner, String name, String desc, boolean method) {
        ClassNode node = type(owner);
        if (node == null) return false;
        if (method) {
            for (var m : node.methods) {
                if (m.name.equals(name) && m.desc.equals(desc) && (m.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) return true;
            }
            if ("<init>".equals(name)) return false;
        } else {
            for (var f : node.fields) if (f.name.equals(name) && f.desc.equals(desc)) return true;
        }
        if (node.superName != null && has(node.superName, name, desc, method)) return true;
        for (var parent : node.interfaces) if (has(parent, name, desc, method)) return true;
        return false;
    }

    @Override public String map(String name) {
        if (checked(name) && type(name) == null) failures.putIfAbsent(name, source);
        return name;
    }

    @Override public String mapMethodName(String owner, String name, String desc) {
        if (checked(owner) && !has(owner, name, desc, true)) failures.putIfAbsent(owner + "." + name + desc, source);
        return name;
    }

    @Override public String mapFieldName(String owner, String name, String desc) {
        if (checked(owner) && !has(owner, name, desc, false)) failures.putIfAbsent(owner + "." + name + desc, source);
        return name;
    }

    void verify(byte[] code) {
        var reader = new ClassReader(code);
        source = reader.getClassName();
        reader.accept(new ClassRemapper(new ClassNode(), this), ClassReader.SKIP_DEBUG);
    }

    @Override public void close() throws IOException {
        for (var file : jars) file.close();
        if (!failures.isEmpty()) {
            failures.forEach((api, first) -> System.err.println(api + " in " + first));
            throw new IllegalStateException(failures.size() + " unresolved Java 8 or base Gson references");
        }
    }

    public static void main(String[] args) throws IOException {
        try (var api = new Java8Api(Path.of(args[0]), Path.of(args[1]))) {
            for (int i = 2; i < args.length; i++) {
                try (var files = Files.walk(Path.of(args[i]))) {
                    for (var path : files.filter(p -> p.toString().endsWith(".class")).toList()) api.verify(Files.readAllBytes(path));
                }
            }
        }
    }
}
