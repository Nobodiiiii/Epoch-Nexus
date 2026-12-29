package com.nobodiiiii.nexus;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

final class ClassicGl extends RenderGl {
    @Override com.nobodiiiii.nexus.gpu.FrameWorker.Fence fence() {
        return com.nobodiiiii.nexus.gpu.Lwjgl2Worker.insertFence();
    }
    @Override void clear(int target, FloatBuffer values) { GL30.glClearBuffer(target,0,values); }
    @Override void clear(int target, IntBuffer values) { GL30.glClearBuffer(target,0,values); }
    @Override void getMatrix(int name, FloatBuffer data) { GL11.glGetFloat(name,data); }
    @Override void loadMatrix(FloatBuffer data) { GL11.glLoadMatrix(data); }
    @Override boolean prepareLinks() { return false; } // LWJGL 2 has no parallel shader compile binding.
    @Override boolean samplers() {
        return GLContext.getCapabilities().OpenGL33 || GLContext.getCapabilities().GL_ARB_sampler_objects;
    }
    @Override boolean timers() {
        return GLContext.getCapabilities().OpenGL33 || GLContext.getCapabilities().GL_ARB_timer_query;
    }
    @Override void integers(int name, IntBuffer data) { GL11.glGetInteger(name, data); }
    @Override void mask(int name, int index, ByteBuffer data) { GL30.glGetBoolean(name, index, data); }
    @Override void vec2(int uniform, FloatBuffer data) { GL20.glUniform2(uniform, data); }
    @Override void vec3(int uniform, FloatBuffer data) { GL20.glUniform3(uniform, data); }
    @Override void matrix4(int uniform, FloatBuffer data) { GL20.glUniformMatrix4(uniform, false, data); }
    @Override void matrix3(int uniform, FloatBuffer data) { GL20.glUniformMatrix3(uniform, false, data); }
}
