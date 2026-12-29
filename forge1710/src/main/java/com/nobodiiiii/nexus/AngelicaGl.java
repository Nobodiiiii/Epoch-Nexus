package com.nobodiiiii.nexus;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;

final class AngelicaGl extends RenderGl {
    // Angelica 2.2.54 redirects glGetBooleani_v to a scalar query. GL_COLOR_WRITEMASK
    // returns four bytes per attachment, so read the same native state glColorMaski writes.
    private final MethodHandle getMask, getInteger;

    AngelicaGl() throws ReflectiveOperationException {
        getMask = MethodHandles.publicLookup().findStatic(Class.forName("org.lwjgl.opengl.GL30C"),
            "glGetBooleani_v", MethodType.methodType(void.class, int.class, int.class, ByteBuffer.class));
        getInteger = MethodHandles.publicLookup().findStatic(Class.forName("org.lwjgl.opengl.GL11C"),
            "glGetInteger", MethodType.methodType(int.class, int.class));
    }

    // A renderer can bind a VAO directly, outside GLSM. Restoring the cached name
    // then loses the element buffer that belongs to the actual incoming VAO.
    @Override int vertexArray() {
        try {
            return (int) getInteger.invokeExact(org.lwjgl.opengl.GL30.GL_VERTEX_ARRAY_BINDING);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read native vertex array binding", failure);
        }
    }

    @Override void mask(int name, int index, ByteBuffer data) {
        try {
            getMask.invokeExact(name, index, data);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read GL color mask", failure);
        }
    }
}
