package com.nobodiiiii.nexus.actor;

import java.io.IOException;
import java.util.*;

import static com.nobodiiiii.nexus.actor.ActorBody.*;

public final class ActorDirectoryTest {
    private static void check(boolean value) { if(!value)throw new AssertionError(); }
    static ActorBody body(ActorDirectory directory,Object actor,int id,long epoch,double x,double y,double z) {
        return new ActorBody(directory.identify(actor,id,new UUID(1,id),epoch),LIVING|PICK|PUSH|(epoch>0?PLAYER:0),
            id,0,epoch>0?"tester":"","",x,y,z,new Box(x-.3,y,z-.3,x+.3,y+1.8,z+.3),null,
            .2,0,0,90,20,.1f,16,20);
    }
    static List<byte[]> collect(ActorDirectory dir)throws Exception {
        dir.finish();
        List<byte[]> packets=new ArrayList<>();
        dir.publish(packets::add);
        return packets;
    }
    static void transmit(ActorDirectory from,ActorDirectory to)throws Exception {
        for(var packet:collect(from))check(to.receive(packet));
    }
    static void lifecycle()throws Exception {
        var a=new ActorDirectory();var b=new ActorDirectory();
        Object resident=new Object(), replacement=new Object();
        a.begin(1);b.begin(1);
        ActorBody first=body(a,resident,17,9,16,15.5,0);
        a.add(first);
        a.publish(packet -> false);
        transmit(a,b);
        check(first.equals(b.lookup(first.key()))&&a.owner(first.key())==resident);
        check(b.query(15,15,-1,17,20,1).equals(List.of(first)));
        check(b.query(1,0,0,15,50,20).isEmpty());
        a.begin(1);a.add(first=body(a,resident,17,9,16,15.5,0));
        check(collect(a).isEmpty());
        a.begin(1);
        ActorBody moved=body(a,resident,17,9,-300,7,0);
        a.add(moved);
        transmit(a,b);
        check(moved.key().equals(first.key())&&first.equals(b.previous(first.key())));
        check(b.query(15,15,-1,17,20,1).isEmpty() && b.query(-40,0,-4,-38,25,30).isEmpty());
        a.begin(1);
        ActorBody handoff=body(a,resident,17,10,-300,7,0);
        a.add(handoff);transmit(a,b);
        check(a.owner(first.key())==null&&b.lookup(first.key())==null&&b.lookup(handoff.key())!=null&&b.previous(handoff.key())==null);
        a.begin(1);
        ActorBody fresh=body(a,replacement,17,10,16,15.5,0);
        a.add(fresh);transmit(a,b);
        check(a.owner(handoff.key())==null&&b.lookup(handoff.key())==null&&b.lookup(fresh.key())!=null);
        for(int t=0;t<21;t++)b.begin(1);
        check(!b.current(1)&&b.count()==0);
        a.begin(1);transmit(a,b);
        check(b.current(1)&&b.count()==0&&a.owner(fresh.key())==null);
        a.begin(2);a.add(body(a,resident,17,10,0,1,2));transmit(a,b);
        b.begin(2);transmit(b,a);
        a.begin(2);a.add(body(a,resident,17,10,0,1,2));transmit(a,b);
        check(b.current(2)&&!b.current(1)&&b.count()==1);
        var prior=a.publishedBody(17).key();
        a.clear();b.clear();
        check(a.owner(prior)==null && a.publishedBody(17)==null && !b.current(2) && b.lookup(prior)==null);
        a.begin(2);b.begin(2);
        a.add(body(a,resident,17,10,0,1,2));transmit(a,b);
        check(!prior.equals(a.publishedBody(17).key()) && b.lookup(prior)==null && b.count()==1);
    }
    static void fragments()throws Exception {
        var a=new ActorDirectory();var b=new ActorDirectory();var random=new Random(31);
        a.begin(1);b.begin(1);
        var expected=new ArrayList<ActorBody>();
        for(int i=0;i<7900;i++){
            var body=body(a,new Object(),i,0,random.nextInt(512)-256,random.nextInt(128)-64,random.nextInt(256)-128);
            a.add(body);expected.add(body);
        }
        var first=collect(a);
        check(first.size()==2);
        check(b.receive(first.get(0))&&b.count()==0);
        var last=collect(a);
        check(last.size()==1);
        try{b.receive(last.get(0));throw new AssertionError("Accepted gap");}
        catch(IOException expectedError){}
        check(b.count()==0);
        check(b.receive(first.get(1))&&b.receive(last.get(0))&&b.count()==expected.size());
        check(b.receive(last.get(0))&&b.count()==expected.size());
        for(int i=0;i<256;i++){
            double x=random.nextInt(512)-256,y=random.nextInt(128)-64,z=random.nextInt(256)-128;
            var seen=b.query(x,y,z,x+18,y+36,z+19);
            var set=new HashSet<>(seen);
            check(seen.size()==set.size());
            for(var body:expected)check(body.bounds().intersects(x,y,z,x+18,y+36,z+19)==set.contains(body));
        }
        check(b.query(Double.NEGATIVE_INFINITY,-100,-1000,Double.POSITIVE_INFINITY,100,1000).size()==expected.size());
    }
    public static void main(String[] args)throws Exception {
        lifecycle();fragments();
        System.out.println("PASS entity lifetime, viewport-independent contacts, layout, backpressure and split spatial updates");
    }
}
