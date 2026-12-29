package nexus.tooling;

import java.util.List;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.GeneratorAdapter;
import org.objectweb.asm.commons.Method;
import org.objectweb.asm.tree.*;

import static org.objectweb.asm.Opcodes.*;

/** Materialize only javac's ObjectMethods bootstrap. User-written record methods are left intact. */
final class RecordMethods {
    private static final Type OBJECT = Type.getType(Object.class), OBJECTS = Type.getType(java.util.Objects.class);
    private static final Type STRING = Type.getType(String.class), BUILDER = Type.getType(StringBuilder.class);
    private final Type owner;
    private final List<RecordComponentNode> fields;

    RecordMethods(ClassNode node) {
        owner = Type.getObjectType(node.name);
        fields = node.recordComponents == null ? List.of() : node.recordComponents;
        for (int i = 0; i < node.methods.size(); i++) {
            MethodNode original = node.methods.get(i);
            for (AbstractInsnNode insn : original.instructions) {
                if (insn instanceof InvokeDynamicInsnNode indy && indy.bsm.getOwner().equals("java/lang/runtime/ObjectMethods")) {
                    node.methods.set(i, generate(original));
                    break;
                }
            }
        }
        node.recordComponents = null;
        node.access &= ~ACC_RECORD;
    }

    private MethodNode generate(MethodNode method) {
        var out = new MethodNode(method.access, method.name, method.desc, null, null);
        var gen = new GeneratorAdapter(out, method.access, method.name, method.desc);
        switch (method.name) {
            case "equals" -> equality(gen);
            case "hashCode" -> hash(gen);
            case "toString" -> text(gen);
            default -> throw new IllegalArgumentException(method.name);
        }
        gen.returnValue();
        gen.endMethod();
        return out;
    }

    private void equality(GeneratorAdapter gen) {
        Label mismatch = gen.newLabel();
        gen.loadArg(0);
        gen.instanceOf(owner);
        gen.ifZCmp(GeneratorAdapter.EQ, mismatch);
        for (var field : fields) {
            Type type = Type.getType(field.descriptor);
            gen.loadThis();
            gen.getField(owner, field.name, type);
            gen.loadArg(0);
            gen.checkCast(owner);
            gen.getField(owner, field.name, type);
            if (type.getSort() >= Type.ARRAY) {
                gen.invokeStatic(OBJECTS, new Method("equals", Type.BOOLEAN_TYPE, new Type[]{OBJECT, OBJECT}));
                gen.ifZCmp(GeneratorAdapter.EQ, mismatch);
            } else if (type.equals(Type.FLOAT_TYPE) || type.equals(Type.DOUBLE_TYPE)) {
                gen.invokeStatic(box(type), new Method("compare", Type.INT_TYPE, new Type[]{type, type}));
                gen.ifZCmp(GeneratorAdapter.NE, mismatch);
            } else gen.ifCmp(type, GeneratorAdapter.NE, mismatch);
        }
        gen.push(true);
        gen.returnValue();
        gen.mark(mismatch);
        gen.visitFrame(F_NEW, 2, new Object[]{owner.getInternalName(), "java/lang/Object"}, 0, null);
        gen.push(false);
    }

    private static Type box(Type type) {
        return Type.getType(switch (type.getSort()) {
            case Type.INT -> Integer.class;
            case Type.LONG -> Long.class;
            case Type.DOUBLE -> Double.class;
            case Type.FLOAT -> Float.class;
            case Type.CHAR -> Character.class;
            case Type.SHORT -> Short.class;
            case Type.BYTE -> Byte.class;
            case Type.BOOLEAN -> Boolean.class;
            default -> throw new IllegalArgumentException(type.toString());
        });
    }

    private void hash(GeneratorAdapter gen) {
        gen.push(0);
        for (var field : fields) {
            Type type = Type.getType(field.descriptor);
            gen.push(31);
            gen.math(GeneratorAdapter.MUL, Type.INT_TYPE);
            gen.loadThis();
            gen.getField(owner, field.name, type);
            boolean object = type.getSort() >= Type.ARRAY;
            gen.invokeStatic(object ? OBJECTS : box(type), new Method("hashCode", Type.INT_TYPE, new Type[]{object ? OBJECT : type}));
            gen.math(GeneratorAdapter.ADD, Type.INT_TYPE);
        }
    }

    private static void append(GeneratorAdapter gen, Type type) {
        gen.invokeVirtual(BUILDER, new Method("append", BUILDER, new Type[]{type}));
    }

    private void text(GeneratorAdapter gen) {
        String name = owner.getClassName();
        gen.newInstance(BUILDER);
        gen.dup();
        gen.push(name.substring(Math.max(name.lastIndexOf('$'), name.lastIndexOf('.')) + 1) + "[");
        gen.invokeConstructor(BUILDER, new Method("<init>", Type.VOID_TYPE, new Type[]{STRING}));
        boolean first = true;
        for (var field : fields) {
            Type type = Type.getType(field.descriptor);
            gen.push((first ? "" : ", ") + field.name + "=");
            first = false;
            append(gen, STRING);
            gen.loadThis();
            gen.getField(owner, field.name, type);
            append(gen, switch (type.getSort()) {
                case Type.BYTE, Type.SHORT -> Type.INT_TYPE;
                case Type.ARRAY, Type.OBJECT -> OBJECT;
                default -> type;
            });
        }
        gen.push("]");
        append(gen, STRING);
        gen.invokeVirtual(BUILDER, new Method("toString", STRING, new Type[0]));
    }
}
