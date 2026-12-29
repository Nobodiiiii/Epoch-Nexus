package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import net.minecraft.core.BlockPos;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opengl.GL32C.*;

/** Drive actual v3 capture, ROI packing, history, selection and composition with an independent color oracle. */
final class ZonePairedSceneTest {
    static final int SCENES = 13;
    static final int W = Integer.getInteger("nexus.audit.linkWidth",160), H = W == 160 ? 96 : W * 9 / 16;
    private static final Area FULL = new Area(0, 0, W, H);
    static final Area ROI = new Area(18, 10, W-14, H-12);
    static final ZoneBounds BOX = ZoneBounds.union(List.of(
        ZoneBounds.blockBox(-8, 52, 2, 7, 75, 3), ZoneBounds.blockBox(-8, 52, 6, 7, 75, 7)));
    private static final String VERTEX = """
        #version 150
        uniform vec2 windowZ;
        out vec2 st;
        void main() {
            st = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            gl_Position = vec4(st*2.0-1.0, 2.0*(windowZ.x+windowZ.y*(st.x-0.5))-1.0, 1.0);
            gl_Position.z = clamp(gl_Position.z, -1.0, 1.0);
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        in vec2 st;
        uniform vec4 tint;
        uniform float radius;
        out vec4 fragColor;
        void main() {
            if (max(abs(st.x-.5),abs(st.y-.5)) > radius) discard;
            fragColor = tint;
        }
        """;

    private static CameraFramePacket camera(int id, int epoch) {
        return new CameraFramePacket(id, new Vec3(.125*(id-1),64,0), (id-1)*7,0,0,70,.05f,128,
            W,H,0,epoch,1,1,BOX);
    }

    private static float ndc(float z) {
        return !Float.isFinite(z) ? 1 : 128*(1-.05f/z)/(128-.05f);
    }

    static void clear(TextureTarget target, float r, float g, float b, float z) {
        glBindFramebuffer(GL_FRAMEBUFFER,target.frameBufferId);
        glDisable(GL_SCISSOR_TEST);
        glColorMask(true,true,true,true);
        glDepthMask(true);
        glViewport(0,0,W,H);
        glClearBufferfv(GL_COLOR,0,new float[]{r,g,b,1});
        glClearBufferfv(GL_DEPTH,0,new float[]{ndc(z)});
    }

    private static ZoneFrameSync.Sample sample(CameraFramePacket v, long now) {
        return new ZoneFrameSync.Sample(v,ZoneCells.EMPTY,now,0,0,0,64,0,0);
    }

    static int program() {
        int vs = ZoneOpaquePass.shader(GL_VERTEX_SHADER,VERTEX), fs = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER,FRAGMENT);
        int program = glCreateProgram();
        glAttachShader(program,vs);
        glAttachShader(program,fs);
        glLinkProgram(program);
        ZoneOpaquePass.checkLink(program);
        glDeleteShader(vs);
        glDeleteShader(fs);
        return program;
    }

    static void verify() {
        var target = new TextureTarget(W,H,true,false);
        int program = program(), vao = glGenVertexArrays();
        glBindVertexArray(vao);
        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_DITHER);
        int texture = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,W,H);
        int atlas = ZoneOpaquePass.framebuffer(texture);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR,0,new float[4]);
        try (var compositor = new ZoneMainComposite(); var remote = new ZoneOpaquePass();
             var a = new ZoneTranslucentPass(); var b = new ZoneTranslucentPass()) {
            if (Boolean.getBoolean("nexus.audit.pairBench")) benchmark(program);
            history(target,remote,compositor,texture);
            if (ZoneFragmentAtlas.supported()) {
                for (int mode=0;mode<SCENES;mode++) layers(target,remote,compositor,a,b,program,atlas,texture,mode);
                System.out.println("PASS v3 fragment capture, five and sixteen layers over entire ROI, crossings, ties, opaque cutoff, ninth layer and overflow");
            } else throw new IllegalStateException("[SKIP] No image atomics. Full GPU validation incomplete.");
            require(glGetError()==GL_NO_ERROR,"v3 left a GL error");
        } finally {
            glUseProgram(0);
            glBindVertexArray(0);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            glDisable(GL_BLEND);
            glDeleteFramebuffers(atlas); glDeleteTextures(texture);
            glDeleteVertexArrays(vao); glDeleteProgram(program);
            target.destroyBuffers();
        }
    }

    private static void history(TextureTarget target, ZoneOpaquePass remote, ZoneMainComposite compositor, int atlas) {
        var time = new AtomicLong(1_000_000_000L);
        try (var queue = new ZoneFramePairs(time::get)) {
            var view = camera(1,1);
            clear(target,1,0,0,3);
            remote.capture(view,null,ZoneRenderCapture.source(target),null);
            var peer = new ZoneMainComposite.Peer(remote.colorTexture(),remote.depthTexture(),atlas);
            var firstPick = ZoneFramePairs.Pick.block(19, 3);
            var livePick = ZoneFramePairs.Pick.actor(19);
            for (int i=1;i<=12;i++) {
                var v = i == 1 ? view : camera(i,1);
                clear(target,0,i==1 ? 1 : 0,i==1 ? 0 : 1,Float.POSITIVE_INFINITY);
                var base = queue.begin(sample(v,time.getAndAdd(4_000_000)),1,ROI,ROI,1);
                queue.pick(i == 1 ? firstPick : livePick);
                base.capture(v,null,ZoneRenderCapture.source(target),null);
                queue.capture(target.frameBufferId);
            }
            var live = camera(12,1);
            require(!queue.compose(compositor,live,new Stamp(view),FULL,peer,target.frameBufferId,true,time.get()), "wrong crop");
            require(!queue.compose(compositor,live,new Stamp(camera(1,2)),ROI,peer,target.frameBufferId,true,time.get()),"wrong generation");
            require(queue.compose(compositor,live,new Stamp(view),ROI,peer,target.frameBufferId,true,time.get()),"pinned pair lost");
            require(!queue.outlineMatches() && !queue.permits(firstPick), "Unswapped pick became visible");
            require(queue.swapped(live)<0, "An uncommitted view was counted as a presentation");
            require(!queue.permits(livePick), "Current aim leaked into the previous visible frame");
            require(queue.swapped(view)==48_000_000L, "Presentation age must use the visible sample");
            require(queue.permits(firstPick) && !queue.permits(livePick) && !queue.permits(ZoneFramePairs.Pick.block(19,2))
                && !queue.permits(ZoneFramePairs.Pick.entity(19)), "Cross-world target or face changed");
            int[] rgb = read(target);
            float[] depth = new float[W*H];
            glReadPixels(0,0,W,H,GL_DEPTH_COMPONENT,GL_FLOAT,depth);
            for (int y=0;y<H;y++) for(int x=0;x<W;x++) {
                int i=y*W+x;
                boolean inside=x>=ROI.left() && x<ROI.right() && y>=H-ROI.bottom() && y<H-ROI.top();
                require((rgb[i]>>>8)==(inside?0xff0000:0x00ff00),"mixed current world at "+x+","+y);
                require(Math.abs(depth[i]-(inside?ndc(3):1))<.000001f,"wrong held depth");
            }
            clear(target,0,0,1,1);
            require(queue.repeat(live,target.frameBufferId,time.get()) && Arrays.equals(rgb,read(target)), "held world changed");
            require(!queue.compose(compositor,live,new Stamp(view),ROI,peer,target.frameBufferId,true,time.get()),"duplicate accepted");
            time.addAndGet(ZoneFramePairs.MAX_AGE);
            require(!queue.repeat(live,target.frameBufferId,time.get()) && !queue.permits(firstPick),"expired frame or pick");
            time.addAndGet(ZoneFramePairs.MAX_AGE);
            require(queue.stalled(),"missing peer must become visible as a stall");
            var next = camera(13,1);
            clear(target,1,0,0,3);
            remote.capture(next,null,ZoneRenderCapture.source(target),null);
            var layer=queue.begin(sample(next,time.get()),1,FULL,FULL,0);
            queue.pick(livePick);
            clear(target,0,0,1,Float.POSITIVE_INFINITY);
            layer.capture(next,null,ZoneRenderCapture.source(target),null);
            queue.capture(target.frameBufferId);
            require(queue.compose(compositor,next,new Stamp(next),FULL,peer,target.frameBufferId,true,time.get())
                && !queue.stalled() && queue.outlineMatches() && !queue.permits(livePick),"instant recovery must still await a swap");
            queue.swapped(next);
            require(queue.permits(livePick) && !queue.permits(firstPick),"recover the visible pick");
            queue.begin(sample(camera(14,1),time.get()),2,FULL,FULL,0);
            require(!queue.compose(compositor,live,new Stamp(live),ROI,peer,target.frameBufferId,true,time.get()),"retired layout");
            int retained=layer.colorTexture();
            queue.idle();
            require(glIsTexture(retained) && queue.permits(ZoneFramePairs.Pick.MISS),"short glance away lost native control");
            time.addAndGet(2_100_000_000L);
            queue.idle();
            require(!glIsTexture(retained),"idle pair textures still resident");
            require(!queue.showWait(null),"a missing viewport cannot have a notice");
            time.addAndGet(ZoneFramePairs.MAX_AGE);
            require(queue.stalled(),"failure before the first capture should report a stall");
            var restart=camera(15,1);
            layer=queue.begin(sample(restart,time.get()),2,ROI,ROI,0);
            clear(target,0,1,0,10);
            layer.capture(restart,null,ZoneRenderCapture.source(target),null);
            require(glIsTexture(layer.colorTexture()),"failed to reacquire after idle");
            System.out.println("PASS v3 twelve-sample motion, whole-world hold, exact ROI and depth, expiry, generation and revision fences");
        }
    }

    record Face(boolean other, float z, int rgb, float alpha, float slope) {
        Face(boolean remote, float z, int rgb) { this(remote,z,rgb,.5f,0); }
    }

    static Face[] faces(int mode) {
        if (mode==3) return new Face[]{new Face(false,3,0xff0000,.5f,.01f),new Face(true,3,0x0000ff,.5f,-.01f)};
        if (mode==4) return new Face[]{new Face(false,3,0xff0000),new Face(false,3,0x00ff00),new Face(true,3,0x0000ff)};
        if (mode==5 || mode==9) {
            Face[] many=new Face[16];
            for(int i=0;i<16;i++) many[i]=new Face((i&1)!=0,.5f+i*.5f,0xff<<(8*(i%3)),.125f,0);
            return many;
        }
        if (mode==6) return new Face[]{new Face(true,3,0x0000ff,.5f,.01f),new Face(true,3,0x0000ff,.5f,-.01f)};
        if (mode==7) return new Face[0];
        if (mode==8) {
            Face[] many=new Face[9];
            Arrays.fill(many,new Face(true,3,0x0000ff,.25f,0));
            return many;
        }
        Face[] layers={new Face(false,1,0xff0000),new Face(true,3,0x00ff00),
            new Face(false,5,0x0000ff),new Face(true,7,0xffff00),new Face(false,9,0xff00ff)};
        return Arrays.copyOf(layers,mode==0?4:5);
    }

    static void collect(ZoneTranslucentPass pass, ZoneOpaquePass base, CameraFramePacket v, int program,
                        Face[] layers, boolean other, int mode) {
        collect(pass,base,v,program,layers,other,mode,ROI,mode==6 || mode>=9?1:.035f);
    }

    private static void collect(ZoneTranslucentPass pass, ZoneOpaquePass base, CameraFramePacket v, int program,
                                Face[] layers, boolean other, int mode, Area area, float radius) {
        pass.begin(v,null,other,base,true,false);
        pass.collectFragments(area,base.colorFramebuffer());
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA);
        for(int i=layers.length-1;i>=0;i--) {
            var face=layers[i];
            if (face.other!=other) continue;
            glUseProgram(program);
            glUniform2f(glGetUniformLocation(program,"windowZ"),ndc(face.z),face.slope);
            glUniform4f(glGetUniformLocation(program,"tint"),(face.rgb>>16)/255f,(face.rgb>>8&255)/255f,
                (face.rgb&255)/255f,face.alpha);
            glUniform1f(glGetUniformLocation(program,"radius"),radius);
            pass.beginLayer();
            if (mode>=3) pass.drawParticle(() -> glDrawArrays(GL_TRIANGLES,0,3));
            else pass.draw(BlockPos.ZERO,() -> glDrawArrays(GL_TRIANGLES,0,3));
        }
        glDisable(GL_BLEND);
        require(glGetError()==GL_NO_ERROR,"fragment capture GL error, mode "+mode);
    }

    private static void layers(TextureTarget target, ZoneOpaquePass remote, ZoneMainComposite compositor,
                               ZoneTranslucentPass a, ZoneTranslucentPass b, int program, int atlas, int texture, int mode) {
        var v = camera(1,1);
        Face[] layers=faces(mode);
        var time = new AtomicLong(10_000);
        try (var queue=new ZoneFramePairs(time::get)) {
            capture(target,remote,v,mode,true);
            collect(b,remote,v,program,layers,true,mode);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,atlas);
            glDisable(GL_SCISSOR_TEST);
            ZoneGpuFrames.packTransparency(b.framebuffer(0),b.framebuffer(1),ROI,H);
            int fourth=b.fragmentFramebuffer();
            require(mode==7 ? fourth==0 : fourth!=0,"missing fragment list "+mode);
            int list=0;
            if (fourth!=0) {
                glBindFramebuffer(GL_READ_FRAMEBUFFER,fourth);
                list=glGetFramebufferAttachmentParameteri(GL_READ_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
                int[] flag=new int[1];
                glReadPixels(ROI.left(),H-ROI.bottom(),1,1,GL_RGBA,GL_UNSIGNED_BYTE,flag);
                require((flag[0]!=0)==(mode==6),"pool overflow flag "+mode);
            }
            var local = queue.begin(sample(v,time.get()),1,ROI,ROI,0);
            capture(target,local,v,mode,false);
            collect(a,local,v,program,layers,false,mode);
            queue.capture(target.frameBufferId,true,a.fragmentFramebuffer());
            // Invalidate the working planes and draw a different live sky before consuming the pair.
            a.begin(v,null,false,local.depthTexture(),0,null,true);
            clear(target,1,1,1,Float.POSITIVE_INFINITY);
            var peer = new ZoneMainComposite.Peer(remote.colorTexture(),remote.depthTexture(),texture,true,list);
            require(queue.compose(compositor,camera(3,1),new Stamp(v),ROI,peer,target.frameBufferId,true,time.get()),"pair rejected");
            verifyPixels(read(target),mode);
            if (mode==6) {
                var noLayers = new ZoneMainComposite.Local(local.colorTexture(),local.depthTexture());
                for (int step=0;step<160 && compositor.fallbackSamples()==0;step++) {
                    compositor.compose(v,ROI,noLayers,peer,target.frameBufferId,ROI,true);
                    if ((step&15)==15) {
                        glFinish(); // Audit only. Resolve past asynchronous coverage queries deterministically.
                        verifyPixels(read(target),mode);
                    }
                }
                require(compositor.fragmentSamples()>0 && compositor.fallbackSamples()>0
                    && compositor.fallbackSamples()<=compositor.fragmentSamples(),"capacity query did not count overflow "+compositor.fallbackSamples()+"/"+compositor.fragmentSamples()+" error="+glGetError());
            }
        }
    }

    // A transparent entity stream must also interleave with an opaque actor
    // extending beyond its home cells, and with a checkerboard of native walls.
    static void capture(TextureTarget target, ZoneOpaquePass base, CameraFramePacket v, int mode, boolean other) {
        float wall = other ? (mode==2?3.75f:Float.POSITIVE_INFINITY) : 10;
        clear(target,0,0,0,wall);
        if (mode!=(other?11:12)) {
            base.capture(v,null,ZoneRenderCapture.source(target),null);
            return;
        }
        try (var actors=new ZoneActorDepth()) {
            if (other) actors.begin(target.frameBufferId,v,ROI);
            int sx=W/16, sy=H/16;
            glEnable(GL_SCISSOR_TEST);
            for (int i=0;i<W;i+=sx) for (int j=0;j<H;j+=sy) {
                if (((i/sx+j/sy)&1)!=0) continue;
                glScissor(i,j,sx,sy);
                glClearBufferfv(GL_DEPTH,0,new float[]{ndc(other?4.5f:5.5f)});
            }
            glDisable(GL_SCISSOR_TEST);
            if (other) actors.end(target.frameBufferId,v);
            base.capture(v,null,ZoneRenderCapture.source(target),null,actors.range(target.frameBufferId,v,ROI));
        }
    }

    static void verifyPixels(int[] rgb, int mode) {
        float wall=mode==2?3.75f:Float.POSITIVE_INFINITY;
        Face[] layers=faces(mode);
        for (int x=0;x<W;x++) {
            int insideColor=oracle(layers,x,wall);
            int occluded=mode<11?insideColor:oracle(layers,x,mode==11?4.5f:5.5f);
            for(int y=0;y<H;y++) {
                boolean inside = Math.abs((x+.5)/W-.5)<.035 && Math.abs((y+.5)/H-.5)<.035;
                if (mode==6 || mode>=9) inside = x>=ROI.left() && x<ROI.right() && y>=H-ROI.bottom() && y<H-ROI.top();
                int expected = !inside ? 0 : ((x/(W/16)+y/(H/16))&1)==0 ? occluded : insideColor;
                int actual=rgb[y*W+x]>>>8;
                for(int shift=0;shift<=16;shift+=8)if(Math.abs((actual>>shift&255)-(expected>>shift&255))>2)
                    throw new AssertionError("transparent mode "+mode+" at "+x+","+y+" expected "
                        +Integer.toHexString(expected)+" got "+Integer.toHexString(actual));
            }
        }
    }

    // Optional offline timing only. Both synthetic renderers share one GL queue, without
    // Minecraft tick cost, OS scheduling, the native bridge, presentation or vsync.
    private static void benchmark(int program) {
        if (!ZoneFragmentAtlas.supported() || !org.lwjgl.opengl.GL.getCapabilities().GL_ARB_timer_query) return;
        int w = Integer.getInteger("nexus.audit.width",1920), h = w*9/16;
        var area = new Area(0,0,w,h);
        var target = new TextureTarget(w,h,true,false);
        int tex = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,w,h);
        int packed = ZoneOpaquePass.framebuffer(tex);
        int steps = 48, stamps = 3;
        int[] queries = new int[steps*stamps];
        glGenQueries(queries);
        try (var queue = new ZoneFramePairs(() -> 1L); var remote = new ZoneOpaquePass();
             var a = new ZoneTranslucentPass(); var b = new ZoneTranslucentPass();
             var compositor = new ZoneMainComposite()) {
            long id = 0;
            for (int scene=0;scene<5;scene++) {
                Face[] layers = faces(switch(scene) {case 0 -> 7; case 2 -> 6; default -> 1;});
                if (scene==3) layers = new Face[]{new Face(true,3,0x0000ff)};
                float radius = scene==1 ? .1f : .5f;
                for (int i=0;i<steps;i++) {
                    var v = new CameraFramePacket(++id,new Vec3(0,64,0),0,0,0,70,.05f,128,w,h,0,1,1,1,BOX);
                    glBindFramebuffer(GL_FRAMEBUFFER,target.frameBufferId);
                    glDisable(GL_SCISSOR_TEST);
                    glViewport(0,0,w,h);
                    glDepthMask(true);
                    glDisable(GL_DEPTH_TEST);
                    glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,1});
                    glClearBufferfv(GL_DEPTH,0,new float[]{1});
                    org.lwjgl.opengl.GL33C.glQueryCounter(queries[stamps*i],org.lwjgl.opengl.GL33C.GL_TIMESTAMP);
                    remote.capture(v,null,ZoneRenderCapture.source(target),null);
                    collect(b,remote,v,program,layers,true,9,area,radius);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER,packed);
                    glDisable(GL_SCISSOR_TEST);
                    ZoneGpuFrames.packTransparency(b.framebuffer(0),b.framebuffer(1),area,h);
                    int fourth = b.fragmentFramebuffer(), atlas=0;
                    if (fourth!=0) {
                        glBindFramebuffer(GL_READ_FRAMEBUFFER,fourth);
                        atlas=glGetFramebufferAttachmentParameteri(GL_READ_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
                    }
                    var base=queue.begin(sample(v,1),1,area,area,0);
                    base.capture(v,null,ZoneRenderCapture.source(target),null);
                    collect(a,base,v,program,layers,false,9,area,radius);
                    queue.capture(target.frameBufferId,true,a.fragmentFramebuffer());
                    var peer=new ZoneMainComposite.Peer(remote.colorTexture(),remote.depthTexture(),tex,true,atlas);
                    org.lwjgl.opengl.GL33C.glQueryCounter(queries[stamps*i+1],org.lwjgl.opengl.GL33C.GL_TIMESTAMP);
                    require(queue.compose(compositor,v,new Stamp(v),area,peer,target.frameBufferId,true,1),"benchmark lost a frame");
                    org.lwjgl.opengl.GL33C.glQueryCounter(queries[stamps*i+2],org.lwjgl.opengl.GL33C.GL_TIMESTAMP);
                }
                int count=steps-12;
                double[] capture=new double[count], compose=new double[count], total=new double[count];
                for (int j=0;j<count;j++) {
                    int k=stamps*(j+steps-count);
                    long first=org.lwjgl.opengl.GL33C.glGetQueryObjectui64(queries[k],GL_QUERY_RESULT);
                    long mid=org.lwjgl.opengl.GL33C.glGetQueryObjectui64(queries[k+1],GL_QUERY_RESULT);
                    long last=org.lwjgl.opengl.GL33C.glGetQueryObjectui64(queries[k+2],GL_QUERY_RESULT);
                    capture[j]=(mid-first)/1e6;
                    compose[j]=(last-mid)/1e6;
                    total[j]=(last-first)/1e6;
                }
                Arrays.sort(capture);
                Arrays.sort(compose);
                Arrays.sort(total);
                System.out.printf(java.util.Locale.ROOT,
                    "PAIR GPU %dx%d scene=%d samples=%d captureP50=%.3f composeP50=%.3f totalP50=%.3f totalP95=%.3f ms%n",
                    w,h,scene,count,capture[count/2],compose[count/2],total[count/2],total[(int)(count*.95)]);
            }
            require(glGetError()==GL_NO_ERROR,"pair timer GL error");
        } finally {
            glDeleteQueries(queries);
            glDeleteFramebuffers(packed);
            glDeleteTextures(tex);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            target.destroyBuffers();
        }
    }

    private static int oracle(Face[] layers,int x,float wall) {
        float[] rgb = new float[3];
        var input = layers.clone();
        java.util.Collections.reverse(Arrays.asList(input)); // tie order is native submission order
        double u=(x+.5)/W-.5;
        Arrays.sort(input,(a,b)->Double.compare(ndc(b.z)+u*b.slope,ndc(a.z)+u*a.slope));
        for (Face layer:input) {
            if(layer.z>=wall) continue;
            for(int i=0;i<3;i++)rgb[i]=rgb[i]*(1-layer.alpha)+(layer.rgb>>(8*i)&255)*layer.alpha;
        }
        return Math.round(rgb[0]) | Math.round(rgb[1])<<8 | Math.round(rgb[2])<<16;
    }

    static int[] read(TextureTarget target) {
        glBindFramebuffer(GL_FRAMEBUFFER,target.frameBufferId);
        int[] result=new int[W*H];
        glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_INT_8_8_8_8,result);
        return result;
    }

    private static void require(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }

    private ZonePairedSceneTest() {}
}
