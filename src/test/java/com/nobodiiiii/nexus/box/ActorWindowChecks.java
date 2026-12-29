package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.box.CapabilitySessionTest.World;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.actor.ActorCall.Method.*;

/** Uses the same authenticated socket pair, reservation lane and server workers as capability tests. */
final class ActorWindowChecks {
    static final class Endpoint {
        final World site;
        ActorBody current;
        int pushes,velocities,hits,knocks,kills;
        ActorCall last;
        Endpoint(World site){this.site=site;}
        ActorBody move(double dx) {
            int n=site.guest?2:1;
            var key=new ActorBody.Key(10,new UUID(3,n),n,0);
            return current=new ActorBody(key,ActorBody.LIVING|ActorBody.PUSH,10,0,"","",
                n*.25,2,0,new ActorBody.Box(0,2,0,1,3,1),null,dx,0,0,0,0,0,20,20);
        }
        ActorCall.Reply perform(ActorCall call,boolean child) {
            check(site.ready() && call.addresses(site.manifest(),site.guest));
            if (!current.key().equals(call.receiver().key())) return ActorCall.Reply.DENIED;
            last=call;
            if (call.method()==HURT) {
                check(!child && call.damage().direct().body().id()==77 && call.damage().cause().body().equals(call.source()));
                hits++;
                if (call.x()==0) return new ActorCall.Reply(call.operation(),false,3,current);
                if (call.x()==2) {
                    var reply=site.session.affect(call.damage().cause().body(),current,KILLED,0,0,0);
                    check(reply.executed() && !reply.result());
                    return new ActorCall.Reply(call.operation(),true,3,null);
                }
            } else if (call.method()==KILLED) {
                check(child && call.parent()!=null);
                kills++;
                return new ActorCall.Reply(call.operation(),false,3,current);
            } else if (call.method()==KNOCKBACK) {
                check(!child && call.x()==.75 && call.y()==-1 && call.z()==1);
                knocks++;
            } else if (call.method()==PUSH) {
                check(!child && call.parent()==null);
                pushes++;
                move(current.dx()-.25);
                var response=site.session.affect(call.source(),current,VELOCITY,.125,0,0);
                check(response.executed() && response.result() && response.state().dx()==call.source().dx()+.125);
            } else {
                check(call.method()==VELOCITY && child && call.parent()!=null);
                check(!site.session.affect(call.source(),current,VELOCITY,1,0,0).executed());
                velocities++;
                move(current.dx()+call.x());
            }
            return new ActorCall.Reply(call.operation(),true,3,current);
        }
    }
    private static void check(boolean ok) { if(!ok)throw new AssertionError("Actor direction or receipt"); }

    private static void damage(World a,World b)throws Exception {
        var sender=a.actors.current;
        var target=b.actors.current;
        var arrow=new ActorBody(new ActorBody.Key(77,new UUID(4,4),5,0),ActorBody.PROJECTILE|ActorBody.ARROW,
            77,2,"","",.2,2,0,target.bounds(),null,1,0,0,0,0,0,0,0);
        var shot=new ActorDamage("minecraft:arrow","arrow",ActorDamage.PROJECTILE,new ActorDamage.Subject(arrow,false),
            new ActorDamage.Subject(sender,false),null);
        a.callback(()->{
            var cancelled=a.session.affect(target,sender,HURT,0,0,0,shot);
            check(cancelled.executed() && !cancelled.result() && cancelled.state().equals(target));
            check(a.session.affect(target,sender,HURT,1,0,0,shot).result());
            check(a.session.affect(target,sender,KNOCKBACK,.75,-1,1).result());
            var lethal=a.session.affect(target,sender,HURT,2,0,0,shot);
            check(lethal.executed() && lethal.result() && lethal.state()==null);
        });
        var root=b.actors.last;
        var child=a.actors.last;
        check(root.accepts(child) && !child.accepts(root));
        var wrong=ActorCall.create(b.manifest(),b.guest,root,arrow,target,KILLED,0,0,0,null);
        check(!root.accepts(wrong));
        check(ActorCall.read(root.encode()).equals(root));
        check(b.receipts.actors().execute(root,()->{throw new AssertionError("Replayed hit");}).state()==null);
        check(!a.receipts.actors().execute(child,()->{throw new AssertionError("Replayed kill");}).result());
        check(b.actors.hits==3 && b.actors.knocks==1 && a.actors.kills==1 && a.receipts.idle() && b.receipts.idle());
        var ref=new ActorDamage.Subject(sender,false);
        for (var hit:List.of(new ActorDamage("","mob",0,ref,ref,null),
                new ActorDamage("","mob",ActorDamage.PROJECTILE,shot.direct(),new ActorDamage.Subject(target,true),null),
                new ActorDamage("test:beam","beam",0,null,null,new ActorDamage.Point(-1,2,3)))) {
            var request=ActorCall.create(a.manifest(),a.guest,null,target,sender,HURT,4.25,0,0,hit);
            check(ActorCall.read(request.encode()).equals(request));
        }
        check(new ActorDamage("","mob",0,ref,ref,null).registryName().equals("minecraft:mob_attack"));
        check(new ActorDamage("","player",0,ref,ref,null).registryName().equals("minecraft:player_attack"));
        check(!new ActorDamage("test:beam","magic",0,null,null,null).classic());
        check(!new ActorDamage("minecraft:wind_charge","mob",ActorDamage.PROJECTILE,ref,ref,null).classic());
        check(!new ActorDamage("minecraft:mob_attack","mob",ActorDamage.REGISTRY_ONLY,ref,ref,null).classic());
        check(new ActorDamage("minecraft:mob_attack","mob",0,ref,ref,null).classic());
        byte[] bytes=root.encode();
        for(int i=0;i<bytes.length;i++) {
            try { ActorCall.read(Arrays.copyOf(bytes,i));throw new AssertionError("Truncated damage arguments"); }
            catch(IOException expected){}
        }
        System.out.println("PASS damage source ownership, native false, knockback, kill result, removed actor and deduplication");
    }

    private static void recovery(World a,World b)throws Exception {
        ActorBody target=b.actors.current,source=a.actors.current;
        var origin=a.receipts.actors();
        var owner=b.receipts.actors();
        var lost=ActorCall.create(a.manifest(),a.guest,null,target,source,VELOCITY,1,2,3,null);
        var applied=new ActorCall.Reply(lost.operation(),true,7,target);
        var recovered=origin.submit(lost,()->{
            try {
                check(owner.admitted(lost,()->applied)==applied);
                check(!a.receipts.idle() && !b.receipts.idle());
            } catch(IOException error) { throw new AssertionError(error); }
            return null; // Operation ran but its reply was lost.
        });
        check(applied.equals(recovered) && a.receipts.idle() && b.receipts.idle());
        check(owner.admitted(lost,()->{throw new AssertionError("Repeated result");}).equals(applied));
        var late=ActorCall.create(a.manifest(),a.guest,null,target,source,VELOCITY,4,5,6,null);
        check(!origin.submit(late,()->null).executed()); // Cancellation on the control lane arrives first.
        check(!owner.admitted(late,()->{throw new AssertionError("Executed cancelled command");}).executed());
        check(a.receipts.idle() && b.receipts.idle());
        var closing=ActorCall.create(a.manifest(),a.guest,null,target,source,VELOCITY,7,8,9,null);
        check(origin.submit(closing,()->{
            try { return owner.admitted(closing,()->new ActorCall.Reply(closing.operation(),true,8,target)); }
            catch(IOException error) { throw new AssertionError(error); }
        }).executed());
        check(!a.receipts.idle() && !b.receipts.idle());
        // Drop the window-close receipt. The save cut may confirm only this exact command.
        a.receipts.settle();
        check(a.receipts.idle() && b.receipts.idle());
        System.out.println("PASS entity receipt recovery, delayed delivery after cancellation and lost window close");
    }

    private static void capacity(World a,World b)throws Exception {
        a.actors.move(0);b.actors.move(0);
        int pushes=b.actors.pushes,impulses=a.actors.velocities;
        a.callback(()->{
            for(int i=0;i<257;i++) {
                var reply=a.session.affect(b.actors.current,a.actors.current,PUSH,0,0,0);
                check(reply.executed()==(i<256));
            }
            check(!a.receipts.idle() && !b.receipts.idle());
        });
        check(b.actors.pushes==pushes+256 && a.actors.velocities==impulses+256);
        check(a.receipts.idle() && b.receipts.idle());
        System.out.println("PASS full entity window with 256 callbacks, extra operation declined before dispatch");
    }

    private static Future<Boolean> compete(World from,World to,CyclicBarrier gate) {
        return from.worker.submit(()->{
            var source=from.actors.current;
            var target=to.actors.current;
            gate.await(3,TimeUnit.SECONDS);
            try { return from.session.affect(target,source,PUSH,0,0,0).executed(); }
            finally { from.session.exit(); }
        });
    }

    private static void competition(World a,World b)throws Exception {
        // The capacity fixture can spend the previous window's full budget.
        if (a.session.stats().overBudget()>0 || b.session.stats().overBudget()>0)
            java.util.concurrent.locks.LockSupport.parkNanos(55_000_000);
        var gate=new CyclicBarrier(2);
        int aPush=a.actors.pushes,bPush=b.actors.pushes,aVel=a.actors.velocities,bVel=b.actors.velocities;
        int host=0,guest=0;
        for (int i=0;i<400;i++) {
            var left=compete(a,b,gate);
            var right=compete(b,a,gate);
            boolean first=left.get(5,TimeUnit.SECONDS),second=right.get(5,TimeUnit.SECONDS);
            check(!(first && second) && a.receipts.idle() && b.receipts.idle());
            if (first) host++;
            if (second) guest++;
        }
        check(host>0 && guest>0 && a.actors.pushes-aPush==guest && b.actors.pushes-bPush==host
            && a.actors.velocities-aVel==host && b.actors.velocities-bVel==guest);
        System.out.println("PASS 400 competing actor roots, matching reverse impulses and no open receipts "+host+"/"+guest);
    }

    /** Optional offscreen latency probe. Time one real window containing a dense set of contacts. */
    private static void benchmark(World a,World b)throws Exception {
        a.actors.move(0);b.actors.move(0);
        long[] samples=new long[100];
        int count=8,done=0,refused=0;
        while(done<samples.length+10 && refused<100) {
            World from=(done&1)==0?a:b,to=from==a?b:a;
            int start=to.actors.pushes;
            long before=System.nanoTime();
            from.callback(()->{
                for(int i=0;i<count;i++) {
                    var reply=from.session.affect(to.actors.current,from.actors.current,PUSH,0,0,0);
                    if (i==0 && !reply.executed()) return;
                    check(reply.executed() && reply.result());
                }
            });
            long elapsed=System.nanoTime()-before;
            if (to.actors.pushes==start) {
                refused++;
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
                continue;
            }
            check(to.actors.pushes==start+count);
            if (done>=10) samples[done-10]=elapsed;
            done++;
        }
        check(done==samples.length+10 && a.receipts.idle() && b.receipts.idle());
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT,"actor loopback %d pushes + callbacks, %d samples, ms p50 %.3f p95 %.3f p99 %.3f refused %d%n",
            count,samples.length,samples[49]/1e6,samples[94]/1e6,samples[98]/1e6,refused);
    }

    static void exercise(World a,World b)throws Exception {
        a.actors.move(0); b.actors.move(0);
        for(int cycle=0;cycle<6;cycle++) {
            World from=cycle%2==0?a:b, to=from==a?b:a;
            from.callback(()->{
                for (int i=0;i<3;i++) {
                    var result=from.session.affect(to.actors.current,from.actors.current,PUSH,0,0,0);
                    check(result.executed() && result.state().equals(to.actors.current));
                }
            });
            var parent=to.actors.last;
            var child=from.actors.last;
            check(parent.accepts(child) && !child.accepts(parent));
            check(ActorCall.read(parent.encode()).equals(parent));
            check(ActorCall.read(child.encode()).equals(child));
            check(to.receipts.actors().execute(parent,()->{throw new AssertionError("Replayed push");}).executed());
            check(from.receipts.actors().execute(child,()->{throw new AssertionError("Replayed velocity");}).executed());
            check(a.receipts.idle() && b.receipts.idle());
        }
        check(a.actors.pushes==9 && b.actors.pushes==9 && a.actors.velocities==9 && b.actors.velocities==9);
        check(a.actors.current.dx()==-1.125 && b.actors.current.dx()==-1.125);
        damage(a,b);
        damage(b,a);
        var prior=b.actors.current;
        var key=prior.key();
        b.actors.current=new ActorBody(new ActorBody.Key(key.id(),key.uuid(),key.life()+1,0),prior.flags(),10,0,
            "","",0,2,0,prior.bounds(),null,0,0,0,0,0,0,20,20);
        a.callback(()->check(!a.session.affect(prior,a.actors.current,PUSH,0,0,0).executed()));
        check(b.actors.pushes==9 && a.receipts.idle() && b.receipts.idle());
        byte[] bytes=a.actors.last.encode();
        for(int i=0;i<bytes.length;i++) {
            try { ActorCall.read(Arrays.copyOf(bytes,i));throw new AssertionError("Truncated actor"); }
            catch(IOException expected){}
        }
        recovery(a,b);
        if (Boolean.getBoolean("nexus.actor.benchmark")) benchmark(a,b);
        capacity(a,b);
        competition(a,b);
        System.out.println("PASS actor callbacks share the capability arbiter, ordered same-tick writes, duplicate and stale actors");
    }
}
