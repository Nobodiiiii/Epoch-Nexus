package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.box.PortCall.Reply;
import com.nobodiiiii.nexus.runtime.MountChannel;
import com.nobodiiiii.nexus.runtime.MountChannel.Op;
import java.io.IOException;
import java.util.function.Supplier;

/** The two type-specific journals share the mount's lifetime and a single save barrier. */
public final class OperationBook {
    private final MutationLedger<PortCall,Reply> ports;
    private final MutationLedger<ActorCall,ActorCall.Reply> actors;

    public OperationBook(ResourceScope scope, boolean guest) {
        ports=new MutationLedger<PortCall,Reply>(scope,guest,Reply.DENIED,Op.RESOLVE,Op.CONFIRM) {
            @Override PortCall decode(byte[] data) throws IOException { return PortCall.read(data); }
            @Override Reply response(byte[] data) throws IOException { return Reply.read(data); }
            @Override void check(PortCall call, Reply result) {
                if (result.provider()!=0 && result.provider()!=call.provider())
                    throw new IllegalArgumentException("Provider changed during operation");
                result.result().validate(call.query());
            }
        };
        actors=new MutationLedger<ActorCall,ActorCall.Reply>(scope,guest,ActorCall.Reply.DENIED,
                Op.ACTOR_RESOLVE,Op.ACTOR_CONFIRM) {
            @Override ActorCall decode(byte[] data) throws IOException { return ActorCall.read(data); }
            @Override ActorCall.Reply response(byte[] data) throws IOException { return ActorCall.Reply.read(data); }
            @Override void check(ActorCall call,ActorCall.Reply result) { result.validate(call); }
        };
    }

    public void geometry(ResourceScope value) { ports.geometry(value); actors.geometry(value); }
    public void connect(MountChannel channel) { ports.connect(channel); actors.connect(channel); }
    void report(java.util.Map<String,Object> log) {
        log.put("portPending",ports.pendingCount());
        log.put("portUncertain",ports.fenced());
        log.put("actorPending",actors.pendingCount());
        log.put("actorUncertain",actors.fenced());
    }

    public boolean idle() { return ports.idle() && actors.idle(); }
    public boolean fenced() { return ports.fenced() || actors.fenced(); }
    public String issue() {
        String issue=actors.issue();
        return issue!=null ? "entity "+issue : ports.issue();
    }
    public void settle() { ports.settle(); actors.settle(); }
    boolean reserve(PortCall call) throws IOException { return ports.reserve(call); }
    Reply cancelOrResult(PortCall call) throws IOException { return ports.cancelOrResult(call); }
    Reply execute(PortCall call,Supplier<Reply> nativeMethod) throws IOException { return ports.admitted(call,nativeMethod); }
    void delivered(PortCall call) { ports.delivered(call); }
    public Reply submit(PortCall call,Supplier<Reply> transmit) { return ports.submit(call,transmit); }
    public MutationLedger<ActorCall,ActorCall.Reply> actors() { return actors; }
}
