package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorCall.Method;
import com.nobodiiiii.nexus.actor.ActorDamage;
import java.util.concurrent.atomic.AtomicInteger;

/** One handle for all local paths to the same remote incarnation. No independent clock. */
public final class ActorLink {
    /** Installed on the native base class together with the constructor guards. */
    public interface Guarded {}
    private static final AtomicInteger ALIAS=new AtomicInteger(Integer.MIN_VALUE);
    private final ZoneWorld world;
    private MovementActors movement;
    private ActorBody state;
    private ActorReference handle;
    private long stored;
    private boolean restored;
    private boolean live=true;
    private boolean terminated;
    private long confirmed;

    ActorLink(ZoneWorld world,ActorBody body) {
        this(world,body,null);
    }
    ActorLink(ZoneWorld world,ActorBody body,MovementActors movement) {
        this.world=world;
        state=body;
        this.movement=movement;
    }
    private Object playerGeneration;
    void bind(ActorReference ref) {
        handle=ref;
        if (state.has(ActorBody.PLAYER)) playerGeneration=world.playerGeneration(state);
    }
    boolean samePlayerGeneration() {
        return handle==null || !state.has(ActorBody.PLAYER)
            || playerGeneration!=null && playerGeneration==world.playerGeneration(state);
    }
    /** Only ZoneWorld.reference binds a persistent handle. Motion and item queries have their own unbound links. */
    boolean boundTo(ActorReference ref) { return handle==ref && valid(); }
    String storageKey(long token) {
        return state.has(ActorBody.PLAYER) ? PlayerCompanion.key(state.key().uuid(),token)
            : world.companionScope()+"/"+state.key().uuid()+"/"+token;
    }
    void promoted() {
        stored=0;
        invalidate();
    }
    ActorCall.Reply probeEffect(String id) {
        if (id==null) return ActorCall.Reply.DENIED;
        return world.actorReply(this,null,Method.EFFECT_SYNC,0,0,0,null,
            new ActorCall.Payload(id,"",0,0,ActorCall.EFFECT_PROBE));
    }
    boolean hasEffect(String id) {
        return id!=null && effectCall(Method.EFFECT_HAS,new ActorCall.Payload(id,"",0,0,0)).result();
    }
    // Kept outside the native ticking container. Only the bound instance can accept an update.
    interface EffectView { void refreshEffect(ActorCall.Payload value); }
    private java.util.Map<String,Effect> views;
    final class Effect {
        private ActorCall.Payload value;
        private EffectView view;
        private long sampled;
        private Effect(ActorCall.Payload initial) { refresh(initial); }
        private void refresh(ActorCall.Payload next) {
            if (view!=null && !next.equals(value)) view.refreshEffect(next);
            value=next;
            sampled=world.actors.peerTick();
        }
        ActorCall.Payload value() {
            if (sampled!=world.actors.peerTick() && activeReference() && views.get(value.primary())==this)
                readEffect(value.primary(),null);
            return value;
        }
        boolean update(String id,int duration,int amplifier,boolean ambient,boolean particles,boolean icon) {
            if (views.get(value.primary())!=this) {
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_EFFECT_STALE.hit();
                return false;
            }
            if (id==null || id.isEmpty()) {
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_EFFECT_UNAVAILABLE.hit();
                return false;
            }
            var p=new ActorCall.Payload(value.primary(),value.secondary(),duration,amplifier,
                (ambient?2:0) | (particles?4:0) | (icon?8:0),id);
            var reply=effectCall(Method.EFFECT_UPDATE,p);
            if (reply.effect()!=null) refresh(reply.effect());
            return reply.result();
        }
    }
    EffectView readEffect(String id,java.util.function.Function<Effect,EffectView> create) {
        if (id==null) return null;
        var reply=effectCall(Method.EFFECT_GET,new ActorCall.Payload(id,"",0,0,0));
        if (!reply.executed()) return null;
        var next=reply.effect();
        if (next==null) {
            if (views!=null) views.remove(id);
            return null;
        }
        if (views==null) views=new java.util.HashMap<>();
        var prior=views.get(id);
        if (prior!=null && prior.value.secondary().equals(next.secondary())) {
            prior.refresh(next);
            return prior.view;
        }
        if (create==null) {
            views.remove(id);
            return null;
        }
        var effect=new Effect(next);
        effect.view=create.apply(effect);
        effect.view.refreshEffect(next);
        views.put(id,effect);
        return effect.view;
    }
    ActorCall.Reply effectCall(Method method,ActorCall.Payload payload) {
        var reply=world.actorReply(this,null,method,0,0,0,null,payload);
        if (!reply.executed()) com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_EFFECT_UNAVAILABLE.hit();
        return reply;
    }
    boolean clearEffects(ActorCall.Payload cure) {
        var reply=effectCall(Method.EFFECT_CLEAR,cure);
        if (reply.executed() && views!=null) for (var view:views.values()) view.sampled=-1;
        return reply.result();
    }
    boolean activeReference() { return handle!=null && valid(); }
    void restore() {
        if (stored==0 && state.companion()!=0 && handle!=null) {
            stored=state.companion();
            restored=handle.nexusRestore(storageKey(stored));
        }
    }
    boolean takeRestored() {
        boolean value=restored;
        restored=false;
        return value;
    }
    void terminated() {
        terminated=true;
        if (stored!=0) handle.nexusStore(storageKey(stored),false,true);
        stored=0;
    }
    void checkpoint(boolean closing) {
        if (terminated || handle==null || !state.has(ActorBody.LIVING)) return;
        boolean present=handle.nexusHasState() && (!state.has(ActorBody.DEAD) || world.awaitingRemoval());
        if (present && state.companion()==0 && valid() && !closing) markAttachment(true);
        if (stored!=0) {
            handle.nexusStore(storageKey(stored),present,closing);
            if (!present) stored=0;
        }
    }
    public ActorBody body() { return state; }
    public boolean valid() {
        if (movement!=null) return live && world.predicting(movement);
        return live && world.referencesLive() && (handle==null || !world.actors.local(state.key().uuid()))
            && samePlayerGeneration();
    }
    void prediction(ActorReference ref,MovementActors frame,ActorBody body) {
        if (movement==null) throw new IllegalStateException("Server handle used for prediction");
        if (movement==frame) return;
        movement=frame;
        install(ref,body);
    }
    public boolean pushable() { return Features.ENTITY_PUSH && valid() && state.has(ActorBody.PUSH); }
    void invalidate() {
        if (!live) return;
        checkpoint(true);
        live=false;
        playerGeneration=null;
        var ref=handle;
        if (ref!=null) ref.nexusRemoved();
    }
    public void push(Object source) {
        world.affect(this,source,Method.PUSH,0,0,0,null,null);
    }
    public void velocity(double x,double y,double z) {
        world.affect(this,null,Method.VELOCITY,x,y,z,null,null);
    }
    public void setVelocity(double x,double y,double z,boolean markSync) {
        var payload=markSync ? new ActorCall.Payload("","",0,0,ActorCall.VEL_SYNC_MARK) : null;
        world.affect(this,null,Method.SET_VELOCITY,x,y,z,null,payload);
    }
    void setHealth(float value) {
        world.affect(this,null,Method.SET_HEALTH,value,0,0,null,null);
    }
    void setAbsorption(float value) {
        world.affect(this,null,Method.SET_ABSORPTION,value,0,0,null,null);
    }
    public void heal(float amount) {
        if (Float.isFinite(amount) && amount>=0)
            world.affect(this,null,Method.HEAL,amount,0,0,null,null);
    }
    public void ignite(int value,int mode) {
        world.affect(this,null,Method.IGNITE,value,mode,0,null,null);
    }
    public boolean markAttachment(boolean attached) {
        return world.affect(this,null,Method.EFFECT_SYNC,0,0,0,null,
            new ActorCall.Payload("","",0,0,attached ? 1 : 0));
    }
    public ActorCall.Reply syncEffect(String effectId,int duration,int amplifier,
                                      boolean ambient,boolean particles,boolean icon,boolean add,Object source) {
        if (effectId==null || effectId.isEmpty()) return ActorCall.Reply.DENIED;
        int flags=(add?1:0) | (ambient?2:0) | (particles?4:0) | (icon?8:0);
        if (source==handle) {
            flags|=ActorCall.EFFECT_SELF;
            source=null;
        } else if (source instanceof ActorReference) {
            var link=((ActorReference)source).nexusLink();
            if (link==null || link.world!=world || !link.boundTo((ActorReference)source)) return ActorCall.Reply.DENIED;
            flags|=ActorCall.EFFECT_OWNER_SOURCE;
        }
        var reply=world.actorReply(this,source,Method.EFFECT_SYNC,0,0,0,null,
            new ActorCall.Payload(effectId,"",duration,amplifier,flags));
        if (views!=null && reply.executed()) {
            var view=views.get(effectId);
            if (view!=null) view.sampled=-1;
        }
        return reply;
    }
    public boolean syncAttribute(String attrName,String modId,double amount,int op,boolean permanent,boolean add) {
        if (attrName==null || attrName.isEmpty() || modId==null || modId.isEmpty() || !Double.isFinite(amount))
            return false;
        int flags=(add?1:0) | (permanent?2:0);
        return world.affect(this,null,Method.ATTRIBUTE_MOD,amount,0,0,null,
            new ActorCall.Payload(attrName,modId,op,0,flags));
    }
    public void knockback(Object source,double strength,double x,double z) {
        world.affect(this,source,Method.KNOCKBACK,strength,x,z,null,null);
    }
    public boolean killed(Object victim) {
        return world.affect(this,victim,Method.KILLED,0,0,0,null,null);
    }
    public boolean hurt(Object direct,Object cause,float amount,String type,String message,int flags,ActorDamage.Point point) {
        if (!Features.ENTITY_DAMAGE || !valid() || !Float.isFinite(amount) || message==null || message.isEmpty()
                || type.length()>256 || message.length()>256 || !world.canAttack()) return false;
        var immediate=subject(world,direct);
        var responsible=direct==cause ? immediate : subject(world,cause);
        if (direct!=null && immediate==null || cause!=null && responsible==null) return false;
        var damage=new ActorDamage(type,message,flags,immediate,responsible,point);
        return world.affect(this,null,Method.HURT,amount,0,0,damage,null);
    }
    static ActorDamage.Subject subject(ZoneWorld world,Object actor) {
        if (actor==null) return null;
        if (actor instanceof ActorReference ref) {
            var link=ref.nexusLink();
            return link!=null && link.world==world && link.boundTo(ref) ? new ActorDamage.Subject(link.body(),true) : null;
        }
        var state=world.owned(actor);
        return state==null ? null : new ActorDamage.Subject(state,false);
    }
    void argument(ActorReference ref,ActorBody body) {
        argument(ref,body,world.actors.peerTick());
    }
    void argument(ActorReference ref,ActorBody body,long observed) {
        confirmed=Math.max(confirmed,observed);
        install(ref,body);
    }
    void refresh(ActorReference ref,ActorBody body) {
        if (world.actors.peerTick()>confirmed) install(ref,body);
    }
    void confirm(ActorReference ref,ActorBody update,long observed) {
        if (observed<confirmed) throw new IllegalArgumentException("Stale actor reply");
        if (!live || !world.actors.observe(state.key(),update,observed)) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_STALE.hit();
            return;
        }
        confirmed=observed;
        if (update==null) invalidate();
        else {
            install(ref,update);
            if (update.companion()!=0) stored=update.companion();
        }
    }
    private void install(ActorReference ref,ActorBody body) {
        if (!state.equals(body)) {
            if (!state.key().equals(body.key())) throw new IllegalStateException("Actor identity changed");
            state=body;
            ref.nexusRefresh();
        }
    }

    /** Hooks in the base constructor keep view creation out of the native entity counter. */
    public static int allocate(AtomicInteger nativeIds,Object entity) {
        return entity instanceof ActorReference ? alias() : nativeIds.incrementAndGet();
    }
    public static int advance(int counter,int step,Object entity) {
        return entity instanceof ActorReference ? counter : counter+step;
    }
    static int alias() {
        int value=ALIAS.getAndIncrement();
        if (value>=-1) throw new IllegalStateException("Actor alias space exhausted");
        return value;
    }
}
