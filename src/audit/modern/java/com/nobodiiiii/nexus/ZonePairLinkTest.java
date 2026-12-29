package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.gpu.GlfwWorker;
import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneRenderPacer;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import org.lwjgl.opengl.GL;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.nobodiiiii.nexus.ZonePairedSceneTest.*;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL32C.*;

/** Two independent, invisible Forge/NeoForge audit processes, no game launch or input. */
public final class ZonePairLinkTest implements AutoCloseable {
    private static final long TIMEOUT = 30_000_000_000L;
    private static final int[] RATE = {60,120,165};
    private static final int[] SUPPLY = {60,120,30};
    private static final int FINISH = SCENES + RATE.length;
    private static final int LOAD = Integer.getInteger("nexus.audit.workPercent",90);
    private static final boolean TRACE = Boolean.getBoolean("nexus.audit.trace");
    private final Thread renderer = Thread.currentThread();
    private final ZoneRenderPacer pacer = new ZoneRenderPacer(System::nanoTime, () -> LockSupport.unpark(renderer));
    private final ZoneFrameWire.UiGeometry geometry = new ZoneFrameWire.UiGeometry(W,H,W,H,W,H,W,H,W,H,1,1,1,W,H);
    private final ZoneFrameWire.RenderLayout layout = new ZoneFrameWire.RenderLayout(1,1,W,H);
    private final ZoneFramePairs pairs = new ZoneFramePairs();
    private final ZoneMainComposite compositor = new ZoneMainComposite();
    private final ZoneTranslucentPass transparency = new ZoneTranslucentPass();
    private final ZoneOpaquePass opaque = new ZoneOpaquePass();
    private OffscreenContext worker;
    private LoopbackHub hub;
    private ZoneSessionState session;
    private ZoneFrameSync sync;
    private ScheduledExecutorService keepalive;
    private volatile Throwable renewalFailure;
    private ZoneGpuFrames gpu;
    private TextureTarget target;
    private int shader, vao;
    private long last, submitted;

    private static void trace(String step) {
        if (TRACE) System.out.println("INFO "+step);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createDirectories(Path.of(args[0]));
        var files = new BridgeFiles(root.resolve("audit"),args[2]);
        ZoneLocalSession.install((SessionPlatform)Proxy.newProxyInstance(ZonePairLinkTest.class.getClassLoader(),
            new Class<?>[]{SessionPlatform.class},(proxy,method,params) -> {
                if (method.getName().equals("bridge")) return files;
                throw new AssertionError("Unexpected native client dependency " + method);
            }));
        var lib = GpuBridgeLoader.load(root,true);
        check(lib.available(),lib.detail());
        check(glfwInit(),"GLFW unavailable");
        long window=0;
        try {
            glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,3);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,2);
            glfwWindowHint(GLFW_OPENGL_PROFILE,GLFW_OPENGL_CORE_PROFILE);
            window=glfwCreateWindow(8,8,"Nexus paired view GPU audit",0,0);
            check(window!=0,"Cannot create hidden context");
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
            if (!ZoneFragmentAtlas.supported()) {
                System.out.println("SKIP paired image atomics unavailable");
                return;
            }
            try (var test=new ZonePairLinkTest()) {
                boolean guest=args[1].equals("guest");
                test.open(window,guest,args[2]);
                try {
                    if (guest) test.supply();
                    else test.present();
                    if (TRACE) System.out.println("INFO deferred GPU captures="+files.diagnostics.get("zonePairGpuBusy"));
                    if (TRACE) System.out.println("INFO releasing offscreen targets");
                } catch (Throwable error) {
                    // Emit the fault before releasing any outstanding GL resources.
                    System.err.println("FAIL last="+test.last+" submitted="+test.submitted+" "
                        +test.gpu.diagnostics()+" "+error);
                    throw error;
                }
            }
        } finally {
            trace("destroy main context");
            if (window!=0) glfwDestroyWindow(window);
            trace("terminate GLFW");
            glfwTerminate();
            trace("released GLFW");
        }
    }

    private static void check(boolean ok,String why) {
        if (!ok) throw new AssertionError(why);
    }

    private void open(long window,boolean guest,String version) throws Exception {
        // Use the same event wake path as a parked renderer. There are no GLFW
        // window events or physical inputs to drive an offscreen fixture.
        ZoneRenderSession.install((RenderPlatform)Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{RenderPlatform.class}, (proxy,method,params) -> {
                if (method.getName().equals("wake")) { pacer.wake(); return null; }
                return method.invoke(RenderPlatform.NONE,params);
            }));
        worker=new OffscreenContext(new GlfwWorker(window));
        worker.started().get(10,TimeUnit.SECONDS);
        target=new TextureTarget(W,H,true,false);
        vao=glGenVertexArrays();
        glBindVertexArray(vao);
        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_DITHER);
        shader=program();
        long end=System.nanoTime()+TIMEOUT;
        while (!compositor.prepareBox()) {
            check(System.nanoTime()<end,"Shader timeout");
            Thread.sleep(1);
        }
        if (!guest) {
            session=new ZoneSessionState(null);
            sync=new ZoneFrameSync(null);
            String id=UUID.randomUUID().toString();
            session.bindTimeline(id,"host");
            hub=new LoopbackHub(version,id,(lease,op,fields,req) -> new JsonObject());
            hub.sessionControl((lease,link) -> session.connect(link,() -> hub.active(lease)));
            hub.frameControl((lease,link) -> sync.connect(link,() -> hub.active(lease)));
            while (hub.instances().isEmpty() && System.nanoTime()<end) Thread.sleep(10);
            check(!hub.instances().isEmpty(),"No peer");
            hub.approve("guest",new JsonObject());
            session.configure(BOX,1,false,1,1);
        } else {
            var me=new LoopbackHub.Instance("guest",version,"Offscreen",LoopbackHub.Status.MENU);
            var proof=LoopbackHub.secret();
            LoopbackHub.Lease lease=null;
            while (lease==null && System.nanoTime()<end) {
                try { lease=LoopbackHub.discover(me,proof); }
                catch (java.net.ConnectException | java.net.SocketTimeoutException | java.nio.file.NoSuchFileException starting) {}
                if (lease==null) Thread.sleep(15);
            }
            check(lease!=null,"No lease");
            keepPresent(me,proof,lease);
            session=new ZoneSessionState(lease);
            sync=new ZoneFrameSync(lease);
        }
        sync.attachTimeline(session.timeline());
        while ((sync.connectedLease()==null || session.connectedLease()==null) && System.nanoTime()<end) Thread.sleep(10);
        check(sync.connectedLease()!=null && session.connectedLease()!=null,"Missing control links");
        gpu=new ZoneGpuFrames(guest?1:0,worker,pacer::wake,sync::signal);
        sync.attachGpu(gpu);
        do {
            if (!guest) sync.configure(layout,BOX,1,false,geometry,1,gpu.backend(W,H));
            gpu.configure(W,H,1,1,1,1,1<<ZoneGpuFrames.Lane.SCENE.ordinal(),true,0,!guest);
            if (sync.config()!=null && sync.config().gpu() && gpu.backend(W,H)!=0) return;
            Thread.sleep(2);
        } while (System.nanoTime()<end);
        throw new AssertionError("No scene lane "+gpu.diagnostics());
    }

    // The offscreen guest does not run ZoneLocalSession's discovery loop.
    // Renew the same presence independently of the timed render thread.
    private void keepPresent(LoopbackHub.Instance me,byte[] proof,LoopbackHub.Lease lease) {
        var hidden=new LoopbackHub.Instance(me.id(),me.version(),me.label(),LoopbackHub.Status.HIDDEN,me.loader());
        keepalive=Executors.newSingleThreadScheduledExecutor();
        keepalive.scheduleWithFixedDelay(() -> {
            try {
                var grant=LoopbackHub.discover(hidden,proof);
                check(grant!=null && lease.session().equals(grant.session()) && lease.peer().equals(grant.peer())
                    && java.security.MessageDigest.isEqual(lease.token(),grant.token()),"Guest lease changed");
            } catch (Exception | AssertionError failure) {
                renewalFailure=failure;
                keepalive.shutdown();
            }
        },0,450,TimeUnit.MILLISECONDS);
    }

    // Simulate the endpoint's own work, never a wait for the other renderer.
    // Windows can round a 150 us Java park to over 15 ms. Use a bounded busy
    // workload only in the opt-in timing fixture, outside production code.
    private static void workUntil(long until) {
        while (System.nanoTime()<until) Thread.onSpinWait();
    }

    private static int mode(CameraFramePacket v) { return Math.round(v.partialTick*16); }

    private void supply() throws Exception {
        long end=System.nanoTime()+TIMEOUT, nextStart=0;
        int previous=-1;
        while (System.nanoTime()<end) {
            var v=sync.camera(sync.config());
            int phase=v==null?-1:mode(v);
            if (phase==FINISH) {
                // The host may close its hub as soon as markRendering acknowledges FINISH.
                keepalive.shutdown();
                check(keepalive.awaitTermination(4,TimeUnit.SECONDS),"Guest presence renewal stalled");
            }
            if (renewalFailure!=null) throw new AssertionError("Guest presence renewal failed",renewalFailure);
            if (v==null || v.cameraSampleId<=last) {
                pacer.waitFrame(20, seconds -> LockSupport.parkNanos((long)(seconds*1e9)));
                continue;
            }
            int scene=phase>=SCENES?1:phase;
            if (phase!=previous && TRACE) System.out.println("INFO supply scene="+phase+" id="+v.cameraSampleId+" "+gpu.diagnostics());
            previous=phase;
            long start=System.nanoTime();
            if (phase>=SCENES && start<nextStart) {
                workUntil(nextStart);
                continue; // sample the newest request at the start of the actual supply period
            }
            if (!sync.markRendering(v.cameraSampleId,v.activeOwnerEpoch)) {
                pacer.waitFrame(20, seconds -> LockSupport.parkNanos((long)(seconds*1e9)));
                continue;
            }
            if (phase==FINISH) {
                // Keep the acknowledged sample and the shared handles alive until
                // the receiver has seen the acknowledgment and closed its link.
                gpu.finishScene();
                check(submitted>0,"No submitted views");
                long deadline=System.nanoTime()+TIMEOUT;
                while (sync.connectedLease()!=null && System.nanoTime()<deadline) Thread.sleep(5);
                check(sync.connectedLease()==null,"Receiver did not close its control link");
                System.out.println("PASS supplier frames="+submitted);
                return;
            }
            if (phase>=SCENES) {
                long period=1_000_000_000L/SUPPLY[phase-SCENES];
                nextStart=start+period;
                workUntil(start+period*LOAD/100);
            }
            capture(target,opaque,v,scene,true);
            collect(transparency,opaque,v,shader,faces(scene),true,scene);
            int fragments=transparency.fragmentFramebuffer();
            check((fragments==0)==(scene==7),"Unexpected sparse format "+scene);
            if (gpu.submit(ZoneGpuFrames.Lane.SCENE,new ZoneFrameWire.Stamp(v),ROI,
                    fragments==0?ColorSpace.LINEAR_OWNED_DEPTH:ColorSpace.LINEAR_FRAGMENTS,
                    new int[]{opaque.colorFramebuffer(),opaque.depthFramebuffer(),transparency.framebuffer(0),
                        transparency.framebuffer(1),fragments},W,H)) {
                last=v.cameraSampleId;
                submitted++;
                end=System.nanoTime()+TIMEOUT;
            }
            glFlush();
            check(glGetError()==GL_NO_ERROR,"Supplier GL state");
        }
        throw new AssertionError("Supply timeout "+gpu.diagnostics());
    }

    private CameraFramePacket request(int phase) {
        float zoom=(float)(1/Math.tan(Math.toRadians(35)));
        var transform=new ZoneViewTransform(
            new float[]{zoom*H/W,0,0,0, 0,zoom,0,0, 0,0,-128.05f/127.95f,-1, 0,0,-12.8f/127.95f,0},
            new float[]{-1,0,0,0, 0,1,0,0, 0,0,-1,0, 0,0,0,1},new float[]{-1,0,0,0,1,0,0,0,-1});
        double x=phase<SCENES?0:Math.sin(submitted*.085);
        var camera=new CameraFramePacket(0,new Vec3(x,64,0),0,0,0,70,.05f,128,W,H,phase/16f,1,1,1,BOX,transform);
        var v=sync.publish(camera,x,64,0,0);
        submitted++;
        return v;
    }

    private CameraFramePacket frame(int phase) {
        int scene=phase>=SCENES?1:phase;
        var v=request(phase);
        var config=sync.config();
        if (!sync.deferred(v)) {
            var base=pairs.begin(sync.sample(v.cameraSampleId),config.layoutRevision(),ROI,ROI,sync.peerInFlightSample(1));
            capture(target,base,v,scene,false);
            collect(transparency,base,v,shader,faces(scene),false,scene);
            pairs.capture(target.frameBufferId,true,transparency.fragmentFramebuffer());
        }
        var shown=pairs.present(compositor,gpu,sync,config,v,target.frameBufferId,true);
        glFlush();
        check(glGetError()==GL_NO_ERROR,"Receiver GL state");
        if (shown!=null) {
            check(shown.cameraSampleId>=last && shown.cameraSampleId<=v.cameraSampleId,"Non-monotonic presentation");
            last=shown.cameraSampleId;
        }
        return shown;
    }

    private void present() throws Exception {
        for (int scene=0;scene<SCENES;scene++) {
            if (TRACE) System.out.println("INFO request scene="+scene+" id="+(submitted+1)+" "+gpu.diagnostics());
            long start=System.nanoTime(), attempts=submitted;
            while (true) {
                var shown=frame(scene);
                if (shown!=null && mode(shown)==scene) {
                    verifyPixels(read(target),scene);
                    if (TRACE) System.out.println("INFO done scene="+scene+" id="+shown.cameraSampleId+" lag="+(submitted-last)
                        +" attempts="+(submitted-attempts)+" tookMs="+(System.nanoTime()-start)/1_000_000);
                    break;
                }
                // A saturated offscreen run has no normal swap interval. Fail
                // with the scene ID instead of indefinitely submitting more work.
                check(System.nanoTime()-start<TIMEOUT && submitted-attempts<96,
                    "No matched view "+scene+" after "+(submitted-attempts)+" attempts "+gpu.diagnostics());
                Thread.sleep(4);
            }
        }
        System.out.println("PASS cross-JVM paired translucent scenes="+SCENES+" pixels="+SCENES*W*H);
        if (Boolean.getBoolean("nexus.audit.pace")) for (int i=0;i<RATE.length;i++) pace(i);
        // A distinct final camera handshake is independent of the audio stream,
        // local scheduling and arbitrary post-test sleeps.
        long deadline=System.nanoTime()+TIMEOUT;
        CameraFramePacket stop=request(FINISH);
        while (sync.deferred(stop) && System.nanoTime()<deadline) {
            Thread.sleep(1);
            stop=request(FINISH);
        }
        gpu.finishScene();
        while (sync.peerInFlightSample(1)!=stop.cameraSampleId && System.nanoTime()<deadline) Thread.sleep(1);
        check(sync.peerInFlightSample(1)==stop.cameraSampleId,"Missing final sample acknowledgment");
        trace("final sample acknowledged");
    }

    private void pace(int test) {
        int fps=RATE[test], fresh=0, held=0, missing=0, n=0;
        int samples=fps*Integer.getInteger("nexus.audit.seconds",1);
        long[] ages=new long[samples];
        long[] lag=new long[samples];
        long tick=1_000_000_000L/fps, start=System.nanoTime();
        for (int i=-fps/2;i<samples;i++) {
            if (i==0) start=System.nanoTime();
            long before=System.nanoTime();
            var shown=frame(SCENES+test);
            if (i>=0) {
                if (shown==null || mode(shown)!=SCENES+test) missing++;
                else {
                    if (pairs.fresh()) fresh++; else held++;
                    var sample=sync.sample(shown.cameraSampleId);
                    check(sample!=null,"Aged out");
                    lag[n]=submitted-shown.cameraSampleId;
                    ages[n++]=System.nanoTime()-sample.receivedAt();
                }
            }
            workUntil(i<0?before+tick:start+(i+1)*tick);
        }
        check(n>0 && fresh>0,"Starved during motion");
        Arrays.sort(ages,0,n);
        Arrays.sort(lag,0,n);
        System.out.printf(Locale.ROOT,"PACE %d/%d load=%d%% samples=%d fresh=%d held=%d missing=%d elapsed=%.3fs "
                +"lagP50=%d lagP95=%d ageP50=%.2f ageP95=%.2f ms%n",
            fps,SUPPLY[test],LOAD,samples,fresh,held,missing,(System.nanoTime()-start)/1e9,lag[n/2],lag[(int)(n*.95)],
            ages[n/2]/1e6,ages[(int)(n*.95)]/1e6);
    }

    @Override public void close() throws Exception {
        if (keepalive!=null) keepalive.shutdownNow();
        glUseProgram(0);
        glBindVertexArray(0);
        glBindFramebuffer(GL_FRAMEBUFFER,0);
        trace("release local frames");
        pairs.close();
        trace("release compositor");
        compositor.close();
        trace("release layers");
        transparency.close();
        opaque.close();
        if (target!=null) target.destroyBuffers();
        glDeleteProgram(shader);
        glDeleteVertexArrays(vao);
        trace("close controls");
        if (sync!=null) sync.close();
        if (session!=null) session.close();
        if (hub!=null) hub.close();
        if (gpu!=null) {
            trace("close transport");
            gpu.releaseRenderObjects();
            gpu.close();
            gpu.closed().get(12,TimeUnit.SECONDS);
        }
        if (worker!=null) {
            trace("release worker");
            worker.release().get(5,TimeUnit.SECONDS);
            trace("destroy worker context");
            worker.destroyWindow();
        }
        trace("worker released");
    }
}
