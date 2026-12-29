package com.nobodiiiii.nexus;

import com.gtnewhorizons.angelica.glsm.GLSMFramebuffer;
import com.gtnewhorizons.angelica.glsm.GLSMQueries;
import com.gtnewhorizons.angelica.glsm.GLSMVertexInput;
import com.gtnewhorizons.angelica.glsm.GLStateManager;
import com.gtnewhorizons.angelica.glsm.hooks.GLSMInitConfig;
import com.gtnewhorizons.angelica.glsm.redirect.GLSMRedirector;
import com.gtnewhorizons.retrofuturabootstrap.api.ClassNodeHandle;
import com.nobodiiiii.nexus.gpu.AngelicaWorker;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import me.eigenraven.lwjgl3ify.rfb.transformers.LwjglRedirectTransformer;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.jar.JarFile;

import static org.lwjgl.opengl.GL30.*;

/** Exercise the actual GTNH framebuffer cache without starting Minecraft or its launcher. */
public final class GtnhWorkerAudit {
    public static AngelicaWorker worker() throws Exception {
        GLStateManager.initialize(GLSMInitConfig.builder().displaySize(2, 2).enableDSA(true).build());
        RenderGl.api = new AngelicaGl();
        checkNativeVertexArray();
        return new AngelicaWorker();
    }

    private static void checkNativeVertexArray() {
        int saved = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int vao = glGenVertexArrays(), indices = glGenBuffers();
        float[] identity = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        try (var lines = new LegacyOutlines()) {
            // This class is outside the redirector. Simulate a terrain renderer that
            // binds directly, then invoke the actual Angelica-transformed outline pass.
            glBindVertexArray(vao);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indices);
            lines.draw(ZoneBounds.blockBox(0,64,0,0,64,0), null, 0,64,0, identity, identity);
            if (glGetInteger(GL_VERTEX_ARRAY_BINDING) != vao
                    || glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) != indices || glGetError() != GL_NO_ERROR)
                throw new AssertionError("Selection outline lost the terrain VAO or index buffer");
            System.out.println("PASS direct terrain VAO and index buffer preserved across a one-block outline");
        } finally {
            GLSMVertexInput.glBindVertexArray(saved);
            glDeleteBuffers(indices);
            GLSMVertexInput.glDeleteVertexArrays(vao);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            for (int i = 0; i < args.length; ++i) remap(args[i], i < 2);
            return;
        }
        AuditDisplay.openContext("core");
        try {
            int world = glGenFramebuffers();
            GLSMFramebuffer.glBindFramebuffer(GL_FRAMEBUFFER, world);
            int depth = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, depth);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, 4, 4);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, depth);
            checkWorld(world);
            exercise(world);
            exercise(world);
            GLSMFramebuffer.glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteRenderbuffers(depth);
            glDeleteFramebuffers(world);
            System.out.println("PASS Angelica worker isolation and release, game D24S8 preserved");
        } finally {
            AuditDisplay.close();
        }
    }

    private static void exercise(int world) throws Exception {
        var main = GLStateManager.ctx();
        var worker = new AngelicaWorker();
        try (var thread = Executors.newSingleThreadExecutor()) {
            thread.submit(() -> { worker.bind(); return null; }).get();
            try {
                // Leave a distinct transfer target bound until the client has queried its own depth.
                thread.submit(() -> {
                    int transfer = glGenFramebuffers();
                    if (transfer == world) transfer = glGenFramebuffers();
                    GLSMFramebuffer.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, transfer);
                    if (glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != transfer)
                        throw new AssertionError("Worker missed a framebuffer bind");
                }).get();
                checkWorld(world);
            } finally {
                thread.submit(() -> { worker.release(); return null; }).get();
            }
            if (!thread.submit(() -> GLStateManager.ctx() == main).get())
                throw new AssertionError("GLSM worker scope leaked after release");
        } finally {
            worker.destroy();
        }
    }

    private static void checkWorld(int world) {
        int cached = GLSMQueries.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        if (cached != world || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != world)
            throw new AssertionError("Game FBO " + world + " replaced by " + cached);
        GLSMFramebuffer.glBindFramebuffer(GL_READ_FRAMEBUFFER, cached);
        int bits = GLSMFramebuffer.glGetFramebufferAttachmentParameteri(
            GL_READ_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_DEPTH_SIZE);
        if (bits != 24 || glGetError() != GL_NO_ERROR) throw new AssertionError("Game depth bits: " + bits);
    }

    private static void remap(String source, boolean lwjgl3Aware) throws Exception {
        var redirect = new LwjglRedirectTransformer();
        var gl = new GLSMRedirector();
        var root = Path.of("").toAbsolutePath();
        try (var jar = new JarFile(new File(source), false, JarFile.OPEN_READ, Runtime.version())) {
            var manifest = jar.getManifest();
            for (var entry : jar.versionedStream().toList()) {
                String path = entry.getName();
                if (!path.endsWith(".class") || path.startsWith("META-INF/")) continue;
                String name = path.substring(0, path.length() - 6).replace('/', '.');
                ClassNodeHandle node;
                try (var in = jar.getInputStream(entry)) { node = new ClassNodeHandle(in.readAllBytes()); }
                if (lwjgl3Aware) {
                    if (!gl.shouldTransform(node.getOriginalBytes())
                            || !gl.transformClassNode(name, node.getNode(), true)) continue;
                } else if (!redirect.shouldTransformClass(null, null, manifest, name, node)
                        || !redirect.transformClassIfNeeded(null, null, manifest, name, node)) continue;
                node.markDirty();
                Path output = root.resolve(path).normalize();
                if (!output.startsWith(root)) throw new IllegalArgumentException(path);
                Files.createDirectories(output.getParent());
                Files.write(output, node.computeBytes());
            }
        }
    }
}
