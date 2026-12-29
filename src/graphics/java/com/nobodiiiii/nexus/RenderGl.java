package com.nobodiiiii.nexus;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/** Only the GL entry points with different Java signatures need a binding. */
class RenderGl {
    static RenderGl api = new RenderGl();

    com.nobodiiiii.nexus.gpu.FrameWorker.Fence fence() {
        return com.nobodiiiii.nexus.gpu.Lwjgl3Worker.insertFence();
    }

    void clear(int target, FloatBuffer values) { GL30C.glClearBufferfv(target,0,values); }
    void clear(int target, IntBuffer values) { GL30C.glClearBufferiv(target,0,values); }
    void getMatrix(int name, FloatBuffer data) { org.lwjgl.opengl.GL11.glGetFloatv(name,data); }
    void loadMatrix(FloatBuffer data) { org.lwjgl.opengl.GL11.glLoadMatrixf(data); }
    int vertexArray() {
        return org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_VERTEX_ARRAY_BINDING);
    }
    // Some drivers enable their asynchronous linker only after an explicit
    // hint. Preserve the game's chosen limit, including an explicit zero.
    boolean prepareLinks() {
        var caps = GL.getCapabilities();
        if (caps.GL_ARB_parallel_shader_compile) {
            int threads = GL11C.glGetInteger(org.lwjgl.opengl.ARBParallelShaderCompile.GL_MAX_SHADER_COMPILER_THREADS_ARB);
            if (threads != 0) org.lwjgl.opengl.ARBParallelShaderCompile.glMaxShaderCompilerThreadsARB(threads);
            return threads != 0;
        } else if (caps.GL_KHR_parallel_shader_compile) {
            int threads = GL11C.glGetInteger(org.lwjgl.opengl.KHRParallelShaderCompile.GL_MAX_SHADER_COMPILER_THREADS_KHR);
            if (threads != 0) org.lwjgl.opengl.KHRParallelShaderCompile.glMaxShaderCompilerThreadsKHR(threads);
            return threads != 0;
        }
        return false;
    }
    boolean samplers() {
        var caps = GL.getCapabilities();
        return caps.OpenGL33 || caps.GL_ARB_sampler_objects;
    }
    boolean timers() {
        var caps = GL.getCapabilities();
        return caps.OpenGL33 || caps.GL_ARB_timer_query;
    }
    void integers(int name, IntBuffer data) { GL11C.glGetIntegerv(name, data); }
    void mask(int name, int index, ByteBuffer data) { GL30C.glGetBooleani_v(name, index, data); }
    void vec2(int uniform, FloatBuffer data) { GL20C.glUniform2fv(uniform, data); }
    void vec3(int uniform, FloatBuffer data) { GL20C.glUniform3fv(uniform, data); }
    void matrix4(int uniform, FloatBuffer data) { GL20C.glUniformMatrix4fv(uniform, false, data); }
    void matrix3(int uniform, FloatBuffer data) { GL20C.glUniformMatrix3fv(uniform, false, data); }
}
