package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.net.*;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class DirectionWindowTest {
    private static void check(boolean ok,String why) { if (!ok) throw new AssertionError(why); }

    private static final class Side implements DirectionWindow.Server,AutoCloseable {
        final ExecutorService thread=Executors.newSingleThreadExecutor();
        final DirectionWindow window;
        final AtomicInteger nativeCalls=new AtomicInteger();
        final AtomicBoolean busy=new AtomicBoolean();
        volatile boolean paused;
        volatile boolean nested;
        volatile boolean fault;
        volatile Thread owner;
        volatile Runnable ordinary;

        Side(ZoneBoxLink link) throws Exception {
            window=link.window();
            thread.submit(() -> { owner=Thread.currentThread(); window.bind(this); }).get();
        }
        public boolean wake(Runnable service) {
            if (paused) return false;
            thread.execute(service);
            return true;
        }
        public boolean available() { return !paused; }
        public byte[] execute(byte[] payload) {
            check(Thread.currentThread()==owner,"Provider ran on a socket worker");
            check(!busy.getAndSet(true),"Reentered capability callback");
            try {
                if (fault) throw new IllegalStateException("fixture");
                if (nested) check(!window.enter() && window.call(new byte[]{88},false)==null,"Reverse wait");
                nativeCalls.incrementAndGet();
                return new byte[]{(byte)(payload[0]+1)};
            } finally { busy.set(false); }
        }

        Future<Boolean> invoke(CyclicBarrier barrier,int calls,int delay,boolean fail) {
            return thread.submit(() -> {
                if (barrier!=null) barrier.await(2,TimeUnit.SECONDS);
                if (!window.enter()) return false;
                long id=0;
                try {
                    for (int i=0;i<calls;i++) {
                        byte[] reply=window.call(new byte[]{(byte)i},false);
                        if (reply==null && i==0) return false;
                        check(reply!=null && reply.length==1 && reply[0]==(byte)(i+1),"Lost admitted operation");
                        if (i==0) {
                            id=window.id();
                            if (ordinary!=null) ordinary.run();
                            if (delay!=0) Thread.sleep(delay);
                        }
                        check(window.id()==id && id!=0,"Direction lost mid-callback");
                    }
                    if (fail) throw new IllegalArgumentException("Machine failed");
                    return true;
                } finally { window.exit(); }
            });
        }
        public void close() { thread.shutdownNow(); }
    }

    private static void run(ZoneBoxLink hostLink,ZoneBoxLink peerLink) throws Exception {
        try (var a=new Side(hostLink); var b=new Side(peerLink)) {
            check(a.invoke(null,4,0,false).get(3,TimeUnit.SECONDS),"First-call denied");
            check(b.nativeCalls.get()==4,"Wrong number of provider invocations");
            b.nested=true;
            var ran=new AtomicInteger();
            a.ordinary=() -> b.thread.execute(() -> ran.set(b.nativeCalls.get()));
            check(a.invoke(null,4,70,false).get(3,TimeUnit.SECONDS),"Long callback");
            b.thread.submit(() -> {}).get(2,TimeUnit.SECONDS);
            check(ran.get()==8,"Ran ordinary simulation between calls");
            check(a.window.stats().overBudget()>=1,"Window budget was not observed");
            b.nested=false;
            a.ordinary=null;
            check(b.invoke(null,1,0,false).get(3,TimeUnit.SECONDS),"Denied competitor did not get next opportunity");
            Thread.sleep(55);
            var start=new CyclicBarrier(2);
            int host=0,guest=0;
            for (int i=0;i<120;i++) {
                var one=a.invoke(start,2,0,false);
                var two=b.invoke(start,2,0,false);
                boolean left=one.get(3,TimeUnit.SECONDS), right=two.get(3,TimeUnit.SECONDS);
                check(!(left && right),"Two directions won the same race");
                if (left) host++;
                if (right) guest++;
            }
            check(host>0 && guest>0 && host+guest>100,"Starvation "+host+" / "+guest);
            Thread.sleep(5);
            try {
                a.invoke(null,2,0,true).get(3,TimeUnit.SECONDS);
                throw new AssertionError("Machine error swallowed");
            } catch (ExecutionException expected) {
                check(expected.getCause() instanceof IllegalArgumentException,"Unexpected exception");
            }
            check(a.window.idle() && b.window.idle(),"Exception kept the window");
            b.paused=true;
            check(!a.invoke(null,1,0,false).get(2,TimeUnit.SECONDS),"Paused provider granted a call");
            b.paused=false;
            check(a.invoke(null,2,0,false).get(3,TimeUnit.SECONDS),"Lost provider after pause");
            b.fault=true;
            check(!a.invoke(null,1,0,false).get(3,TimeUnit.SECONDS),"Failed provider returned success");
            check(a.window.phase()==DirectionWindow.Phase.FENCED && b.window.phase()==DirectionWindow.Phase.FENCED,
                "Exception reopened the direction");
            check(!b.invoke(null,1,0,false).get(),"Fenced server granted a fresh call");
            System.out.println("PASS authenticated single-direction windows, callback continuity, pause and exception; race wins "
                +host+"/"+guest+" "+a.window.stats()+" "+b.window.stats());
        }
    }

    public static void main(String[] args) throws Exception {
        String previous=System.getProperty("nexus.hubPort");
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort",Integer.toString(socket.getLocalPort()));
        }
        try (var hub=new LoopbackHub("1.20.1",UUID.randomUUID().toString(),(lease,op,data,id) -> {
            throw new AssertionError("Window invoked RPC");
        })) {
            var guest=new LoopbackHub.Instance("other","1.12.2","Other",LoopbackHub.Status.MENU);
            var host=new CompletableFuture<ZoneBoxLink>();
            hub.capabilities((lease,link) -> host.complete(link));
            byte[] proof=LoopbackHub.secret();
            LoopbackHub.discover(guest,proof);
            hub.approve(guest.id(),AtomicFiles.objectOf("boxNative","fixture",
                "scope",ZoneProtocol.scope(UUID.randomUUID()),"boxWire",ZoneBoxLink.VERSION));
            var grant=LoopbackHub.discover(guest,proof);
            try (var right=LoopbackHub.openCapabilities(grant); var left=host.get(2,TimeUnit.SECONDS)) {
                run(left,right);
            }
        } finally {
            if (previous==null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort",previous);
        }
    }
}
