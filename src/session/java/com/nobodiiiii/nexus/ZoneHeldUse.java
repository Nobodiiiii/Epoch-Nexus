package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.zone.ZoneUse;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * One native use edge on an already claimed inventory. The control channel carries
 * device input, never a mod packet. Both ends close with the original loan.
 */
public abstract class ZoneHeldUse {
    private static final long TIMEOUT = 1_500_000_000L;
    private final long pressSequence;
    volatile View view;
    private static volatile Front front;
    private static volatile ZoneHeldUse client;
    private static final ThreadLocal<ZoneHeldUse> TASK=new ThreadLocal<>();
    // A nested task on the same thread does not inherit its caller's inventory authority.
    static ZoneHeldUse taskScope(ZoneHeldUse next) {
        var prior=TASK.get();
        if (prior!=next) {
            if (next==null) TASK.remove(); else TASK.set(next);
        }
        return prior;
    }
    final boolean taskOwner() { return TASK.get()==this; }
    private final String session = AutoRuntime.activeSessionId();
    final UUID id;
    final long epoch;
    private long through;
    private long deadline = System.nanoTime() + TIMEOUT;
    private Executor serverIo, clientIo;
    private volatile boolean closed, done;
    private boolean draining, released, sawReleaseTick;
    private long lastRepeat;
    private final java.util.concurrent.atomic.AtomicBoolean repeatQueued=new java.util.concurrent.atomic.AtomicBoolean();
    private boolean firstOff;
    private ZoneItemUse.Dispatch dispatch;
    private volatile boolean screen;
    private volatile boolean started;
    private boolean seenClientScreen;
    private long turning;
    private int blockHands, airHands;
    private int deniedHands;
    private Enum<?> deniedItem;
    private Thread predicting;
    private Object predictionPlayer, predictionHit;
    private Enum<?> airHand;
    private java.util.List<Sound> played, admittedSounds;

    // Both play protocols encode positional sounds in eighths of a block.
    // Store values only, never a live client sound on the server thread.
    private record Sound(Object category, String name, int x, int y, int z) {
        Sound(Object category, Object name, double x, double y, double z) {
            this(category,name.toString(),(int)(x*8),(int)(y*8),(int)(z*8));
        }
    }
    private volatile int scrolledSlot=-1;

    private static boolean current(String session, long epoch, boolean controlling) {
        var sync = ZoneLocalSession.state();
        var view = sync == null ? null : sync.current();
        return view != null && view.epoch() == epoch && sync.ownsAuthority(view) == controlling
            && !session.isEmpty() && session.equals(AutoRuntime.activeSessionId()) && ZoneLocalSession.handoffAvailable();
    }

    /** Keep the original deltas locally. An acknowledgement can only return the
     * exact turn that reached the native player, never an arbitrary rotation. */
    private record Turn(long sent,Runnable original) {}
    private static final class Front {
        final String session = AutoRuntime.activeSessionId();
        final UUID id;
        final long epoch;
        final LinkedHashMap<Long,Turn> turns = new LinkedHashMap<>();
        long sequence;
        long sentRepeats; // lending server thread only
        final long pressSequence;
        volatile boolean ready, released, sent, screen, menu;
        volatile Keys keys;
        final java.util.concurrent.atomic.AtomicBoolean repeat=new java.util.concurrent.atomic.AtomicBoolean();
        Front(UUID id,long epoch,long pressSequence,boolean down,Keys keys) {
            this.pressSequence=pressSequence;
            this.keys=keys;
            this.id=id;
            this.epoch=epoch;
            released=!down;
        }
        boolean send(String event,double x,double y) {
            if (!ready || !current(session,epoch,true)) return false;
            var data=AtomicFiles.objectOf("kind","useInput","epoch",epoch,"sequence",sequence+1,
                "event",event,"x",x,"y",y);
            if (!ZoneLocalSession.sendInteraction(id,data)) return false;
            sequence++;
            return true;
        }
        void release() {
            released=true;
            repeat.set(false);
            if (!sent) sent=send("release",0,0);
        }
    }

    record Keys(int movement,int modifiers) {
        void write(JsonObject data) {
            data.addProperty("keys",movement);
            data.addProperty("mods",modifiers);
        }
    }

    static boolean tracking() { return front!=null; }
    static void begin(UUID id,long epoch,long pressSequence,boolean down,Keys keys) {
        front=new Front(id,epoch,pressSequence,down,keys);
    }

    static void request(UUID id,JsonObject data,ZonePlayerMotion state) {
        var f=front;
        if (f==null || !f.id.equals(id)) throw new IllegalStateException("Use input expired before offer");
        data.addProperty("nativeUse",true);
        data.addProperty("down",!f.released);
        f.keys.write(data);
        state.write(data);
    }

    static void returned(UUID id) {
        var source=front;
        if (source!=null && source.id.equals(id)) front=null;
    }

    /** Input for an already admitted client goes straight to its client queue.
     * The native play connection still admits every world operation on the server. */
    static boolean route(ZoneHandoffControl.Message message) {
        var data=message.body();
        if (!data.has("kind")) return false;
        String kind=data.get("kind").getAsString();
        if ("useInput".equals(kind)) {
            var receiver=client;
            if (receiver!=null && receiver.id.equals(message.crossing()) && receiver.epoch==data.get("epoch").getAsLong()) {
                long received=System.nanoTime();
                ZoneLocalSession.clientInput(()->{
                    if (receiver!=client || !receiver.valid()) return;
                    TerrainMetrics.record("useInputQueue",System.nanoTime()-received);
                    try { receiver.accept(data); }
                    catch (RuntimeException | LinkageError failure) { receiver.fail(failure); }
                });
            }
            return true;
        }
        if (!"useReply".equals(kind)) return false;
        var source=front;
        if (source!=null && source.id.equals(message.crossing()) && source.epoch==data.get("epoch").getAsLong()) {
            long seq=data.get("sequence").getAsLong();
            long received=System.nanoTime();
            ZoneLocalSession.clientInput(()->{
                if (source!=front || !current(source.session,source.epoch,true)) return;
                if (seq==0) {
                    source.ready=true;
                    if (source.released) source.release();
                } else {
                    var turn=source.turns.remove(seq);
                    if (turn==null) return;
                    long now=System.nanoTime();
                    TerrainMetrics.record("useReplyQueue",now-received);
                    TerrainMetrics.record("useTurnRoundTrip",now-turn.sent);
                    if (data.get("passed").getAsBoolean()) turn.original.run();
                }
            });
        }
        return true;
    }

    /** A turn accepted before a screen/focus transition must not move the next camera. */
    static void clearTurns() {
        var f=front;
        if (f!=null) f.turns.clear();
    }

    static boolean routing() {
        var f=front;
        return f!=null && f.ready && !f.released && !f.screen && current(f.session,f.epoch,true);
    }

    /** Read-only identity of the native press. Neither endpoint waits for a frame. */
    static long activePress(boolean controlling) {
        if (controlling) {
            var source=front;
            return source!=null && routing() ? source.pressSequence : 0;
        }
        var input=client;
        return input!=null && input.started && !input.released && !input.draining && !input.screen && input.valid()
            ? input.pressSequence : 0;
    }

    // Only vanilla's foreground key dispatcher clocks repeats. While a loan
    // is opening/returning keep delay at zero until an invocation can run.
    static boolean canRepeat(boolean pending) { return !pending || routing() && ZoneLocalSession.interactions(); }

    static boolean repeatKey() {
        var f=front;
        if (f==null || !routing()) return false;
        f.repeat.set(true);
        return true;
    }

    static boolean needsPose(UUID id) {
        var f=front;
        return f!=null && f.ready && f.id.equals(id) && !f.menu && (!f.sent || f.screen)
            && current(f.session,f.epoch,true);
    }

    static boolean takeRepeat(UUID id) {
        var f=front;
        return f!=null && f.id.equals(id) && f.repeat.get() && !f.released && !f.screen
            && ZoneLocalSession.interactions() && f.repeat.getAndSet(false);
    }

    /** Only the lending server supplies position, reach and the nearest native obstruction. */
    static void pose(ZoneLoanSource<?> open,ZoneUse.Ray ray,boolean repeat,ZonePlayerMotion motion,ZoneUse.Point feet) {
        var f=front;
        if (f==null || !f.id.equals(open.id) || f.epoch!=open.epoch || !current(f.session,f.epoch,true)) return;
        var data=open.frame.heartbeat(ray,open.epoch,feet);
        data.addProperty("kind","usePose");
        repeat=repeat && !f.released && !f.screen;
        data.addProperty("repeat",repeat);
        if (repeat) data.addProperty("repeatId",f.sentRepeats+1);
        data.addProperty("revision",open.revision);
        f.keys.write(data);
        motion.write(data);
        boolean sent=ZoneLocalSession.sendInteraction(open.id,data);
        if (repeat && sent) f.sentRepeats++;
        if (repeat && !sent && !f.released) f.repeat.set(true);
    }

    final View renew(ZoneUse.Ray ray,JsonObject data) {
        view=View.read(ray,data);
        heartbeat();
        return view;
    }

    final boolean repeatReady(JsonObject data,long revision,boolean using) {
        if (!data.get("repeat").getAsBoolean() || data.get("revision").getAsLong()!=revision) return false;
        long sequence=data.get("repeatId").getAsLong();
        if (sequence<=lastRepeat) return false;
        lastRepeat=sequence;
        return !using && !screen && !done && !closed;
    }

    final long lastRepeat() { return lastRepeat; }

    // A repeat may have crossed the layout notification in flight. Re-clip
    // once under the applied revision. A plain heartbeat has no blocker proof.
    static void refreshed(UUID id,long through) {
        var f=front;
        if (f!=null && f.id.equals(id) && f.sentRepeats>through && !f.released && !f.screen)
            f.repeat.set(true);
    }

    static int modifiers() {
        var input=client;
        return input!=null && input.admitted() && !input.screen ? input.view.modifiers : -1;
    }

    record View(ZoneUse.Ray ray,ZonePlayerMotion motion,int movement,int modifiers,boolean down) {
        static View read(ZoneUse.Ray ray,JsonObject data) {
            return new View(ray,ZonePlayerMotion.read(data,false),data.get("keys").getAsInt()&31,
                data.get("mods").getAsInt()&63,data.get("down").getAsBoolean());
        }
        boolean secondary() { return motion.has(ZonePlayerMotion.SHIFT); }
    }

    static boolean turn(double x,double y,Runnable original) {
        var f=front;
        if (!routing() || x==0 && y==0 || !Double.isFinite(x+y)) return false;
        long sent=System.nanoTime();
        if (f.turns.size()>=128 || !f.send("turn",x,y)) {
            Count.BLOCK_INPUT_ERROR.hit();
            diagnostic("useInputError","Turn queue unavailable");
            return false;
        }
        f.turns.put(f.sequence,new Turn(sent,original));
        return true;
    }

    static boolean scroll(double x,double y) {
        return routing() && Double.isFinite(x+y) && front.send("scroll",x,y);
    }

    static void releaseKey() {
        var f=front;
        if (f!=null) f.release();
    }

    static void screenOpened(UUID id,int menu) {
        var f=front;
        if (f==null || !f.id.equals(id)) return;
        f.turns.clear();
        f.screen=true;
        f.menu=menu!=0;
        f.repeat.set(false);
    }

    /** A client-created Screen may require the release of its opening key.
     * The screen lane supplies its own generation and the final pointer location. */
    static boolean screenRelease(UUID id,int menu) {
        var f=front;
        if (f==null || f.released || !f.id.equals(id) || menu!=0 || !current(f.session,f.epoch,true)) return false;
        f.released=true;
        return true;
    }

    // A resize can invalidate an event before it enters the UI queue. Leave
    // the ordinary release pending until the screen channel actually accepted it.
    static void sentScreenRelease(UUID id) {
        var f=front;
        if (f!=null && f.id.equals(id)) f.sent=true;
    }

    static void poll(boolean down,boolean gameplay,boolean relayedScreen,Keys keys) {
        var f=front;
        if (f==null) return;
        if (!current(f.session,f.epoch,true)) { front=null; return; }
        f.keys=keys;
        if (!gameplay || relayedScreen) f.turns.clear();
        if (f.screen && !relayedScreen) f.screen=false;
        if (!f.menu && ((!relayedScreen && (!gameplay || !down)) || (f.released && !f.sent))) f.release();
    }

    static void detach() {
        front=null;
        if (client!=null) client.closeClient();
    }

    static void clientTick() {
        var input=client;
        if (input==null) return;
        if (!input.valid()) { input.closeClient(); return; }
        if (input.draining) return;
        try {
            if (!input.started) { input.activate(); return; }
            input.update();
            if (input.hasScreen()) input.seenClientScreen=true;
            else if (input.seenClientScreen || input.released && input.sawReleaseTick) input.drain();
            if (input.released) input.sawReleaseTick=true;
        } catch (RuntimeException | LinkageError failure) { input.fail(failure); }
    }

    static void diagnostic(String key,Object value) {
        ZoneLocalSession.platform().bridge().diagnostics.put(key,value);
    }

    ZoneHeldUse(UUID id,long epoch,long pressSequence) {
        this.id=id;
        this.epoch=epoch;
        this.pressSequence=pressSequence;
    }

    // Each native client invocation may try each hand against the verified
    // block, then fall through to that same hand's air use.
    final void plan(ZoneItemUse.Dispatch dispatch) {
        firstOff=dispatch.plan.offhand();
        this.dispatch=dispatch;
    }

    // Scope the native hand loop itself, before loader callbacks and client
    // prediction. A held repeat always starts a new main-hand invocation.
    static <H> H[] hands(H[] all) {
        var input=client;
        if (input==null || input.predicting!=Thread.currentThread()) return all;
        if (input.firstOff) return java.util.Arrays.copyOfRange(all,1,2);
        return input.dispatch.split(false) ? java.util.Arrays.copyOf(all,1) : all;
    }

    static boolean predictionBound(Class<?> controller) {
        return Hook.ITEM_PREDICTION.bound(java.util.Arrays.stream(controller.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(ZoneItemUse.Bound.class)).count()==2);
    }

    // Only the hand loop's own fallback is part of this input. A block callback
    // can independently invoke the same controller with the same player and hand.
    public static void airFallback(Enum<?> hand) {
        var use=client;
        if (use!=null && use.predicting==Thread.currentThread()) use.airHand=hand;
    }

    // Use the same hand decision as the server. The controller receives the
    // original hit (BlockPos on legacy) or the hand of the native air fallback.
    static boolean splitPrediction(Object player, Enum<?> hand, Object hit) {
        var use=client;
        return use!=null && use.predicting==Thread.currentThread() && use.predictionPlayer==player
            && (hit==null ? use.airHand==hand : use.predictionHit==hit) && use.dispatch.split(hand.ordinal()!=0);
    }

    public static boolean deferPrediction(Object player, Enum<?> hand, Object hit) {
        if (!splitPrediction(player,hand,hit)) return false;
        Hook.ITEM_PREDICTION.entered();
        return true;
    }

    final void issue(Object player, Object hit, Runnable click) {
        issued();
        predictionPlayer=player;
        predictionHit=hit;
        predicting=Thread.currentThread();
        try { click.run(); }
        finally { predicting=null; predictionPlayer=predictionHit=null; airHand=null; firstOff=false; }
    }

    private synchronized void issued() {
        if (Features.FEEDBACK_SOUND) played=new java.util.ArrayList<>();
        blockHands=firstOff ? 2 : dispatch.split(false) ? 1 : 3;
        airHands=0;
        deniedHands=0;
    }

    static void played(Object category, Object name, double x, double y, double z) {
        if (!Features.FEEDBACK_SOUND) return;
        var use=client;
        if (use!=null && use.predicting==Thread.currentThread()) {
            synchronized (use) { use.played.add(new Sound(category,name,x,y,z)); }
        }
    }

    final synchronized boolean predicted(Object category, Object name, double x, double y, double z) {
        return admittedSounds!=null && !admittedSounds.isEmpty() && admittedSounds.remove(new Sound(category,name,x,y,z));
    }

    final synchronized void deniedPrediction(int hand) {
        deniedHands |= 1<<hand;
    }
    final boolean deniedItem(Object hand) { return deniedItem == hand; }

    final synchronized boolean consumeHand(Enum<?> hand,boolean block) {
        int bit=1<<hand.ordinal();
        if (block) {
            if ((blockHands&bit)==0 || (blockHands&(bit-1))!=0) return false;
            admittedSounds=played;
            deniedItem=(deniedHands&bit)!=0 ? hand : null;
            blockHands&=~bit;
            // The ordered play channel cannot go back to the preceding hand.
            airHands=bit;
        } else {
            if ((airHands&bit)==0) return false;
            airHands&=~bit;
        }
        return true;
    }
    final synchronized void stopHands() { blockHands=airHands=0; }

    final boolean admitted() { return started && !closed && !done; }
    final boolean sameSession() { return !session.isEmpty() && session.equals(AutoRuntime.activeSessionId()); }
    boolean settleTasks() { return true; }
    boolean executingInput() { return false; }
    final void selected(int before,int after) {
        if (before!=after && after>=0 && after<9) scrolledSlot=after;
    }
    final boolean selected(int slot) { return slot>=0 && slot==scrolledSlot; }

    abstract boolean prepared();
    abstract boolean bound();
    abstract void press();
    abstract void repeat();
    abstract void release();
    abstract void update();
    abstract boolean hasScreen();
    abstract void move(double x,double y);
    abstract void wheel(double x,double y);
    abstract void clear();
    abstract boolean afterPackets(Runnable work);

    private boolean valid() { return !closed && !done && bound() && current(session,epoch,false); }

    // The local connection queues native mode, inventory and position packets
    // first. Do not call client code from a server or Netty thread.
    final void start(Executor server,java.util.function.Supplier<Executor> local) {
        serverIo=server;
        server.execute(()->ZoneLocalSession.clientInput(()->{
            if (!valid()) return;
            try {
                clientIo=local.get();
                clientIo.execute(()->ZoneLocalSession.clientInput(()->{
                    if (!valid()) return;
                    if (client!=null && client!=this) client.closeClient();
                    client=this;
                    activate();
                }));
            } catch (RuntimeException | LinkageError failure) { fail(failure); }
        }));
    }

    private void activate() {
        try {
            if (started || !prepared()) return;
            started=true;
            press();
            diagnostic("nativeUseStarted",id.toString());
            // A complete tap may already be present at the lending server's input boundary.
            if (!view.down) releaseOnce();
            answer(0,false);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    private void answer(long sequence,boolean passed) {
        var data=AtomicFiles.objectOf("kind","useReply","epoch",epoch,"sequence",sequence,"passed",passed);
        if (!ZoneLocalSession.sendInteraction(id,data)) {
            Count.BLOCK_INPUT_ERROR.hit();
            diagnostic("useInputError","Input acknowledgement unavailable");
        }
    }

    final boolean finished() {
        if (!done && System.nanoTime()-deadline>=0) {
            if (!settleTasks()) return false;
            Count.BLOCK_USE_EXPIRED.hit();
            diagnostic("useInputError","Native use expired "+id);
            done=true;
        }
        return done;
    }

    final void heartbeat() { deadline=System.nanoTime()+TIMEOUT; }

    private void accept(JsonObject data) {
        long next=data.get("sequence").getAsBigDecimal().longValueExact();
        if (next<=through || !valid()) return;
        String event=data.get("event").getAsString();
        double x=data.get("x").getAsDouble(),y=data.get("y").getAsDouble();
        if (next!=through+1 || !Double.isFinite(x+y)) { fail(new IllegalStateException("Invalid use input order")); return; }
        through=next;
        if (draining || released) return;
        if ("release".equals(event)) releaseOnce();
        else if ("turn".equals(event)) {
            turning=next;
            try {
                if (!hasScreen()) {
                    Count.BLOCK_USE_TURN.hit();
                    move(x,y);
                }
                if (turning!=0) answer(next,false);
            } finally { turning=0; }
        } else if ("scroll".equals(event) && !hasScreen()) {
            Count.BLOCK_USE_SCROLL.hit();
            wheel(x,y);
        }
    }

    final void dispatchRepeat() {
        if (!repeatQueued.compareAndSet(false,true)) return;
        ZoneLocalSession.clientInput(()->{
            repeatQueued.set(false);
            if (client!=this || !valid() || draining || released || hasScreen()) return;
            try { Count.BLOCK_USE_REPEAT.hit(); repeat(); } catch (RuntimeException | LinkageError failure) { fail(failure); }
        });
    }

    final void passedTurn() {
        if (turning==0) return;
        Count.BLOCK_USE_TURN_PASSED.hit();
        answer(turning,true);
        turning=0;
    }

    final void releaseOnce() {
        if (released || !valid() || draining) return;
        released=true;
        release();
        Count.BLOCK_USE_RELEASE.hit();
        diagnostic("nativeUseReleased",id.toString());
    }

    final boolean showing() { return screen; }
    final void shown() {
        if (!screen) Count.BLOCK_USE_SCREEN.hit();
        screen=seenClientScreen=true;
    }
    static void releaseScreen() {
        var input=client;
        if (input==null || !input.showing() || !input.hasScreen()) return;
        try { input.releaseOnce(); }
        catch (RuntimeException | LinkageError failure) { input.fail(failure); }
    }

    // Keep the loan until the release hook and any native PostTick callbacks
    // have submitted their own packets on the same in-memory play connection.
    private void drain() {
        if (draining) return;
        draining=true;
        clientIo.execute(()->serverIo.execute(()->{
            if (!afterPackets(()->done=true)) fail(new IllegalStateException("Release queue unavailable"));
        }));
    }

    private void fail(Throwable failure) {
        Count.BLOCK_INPUT_ERROR.hit();
        diagnostic("useInputError",failure.toString());
        done=true;
    }

    final void close() {
        closed=true;
        ZoneLocalSession.clientInput(()->{ if (client==this) closeClient(); });
    }

    private void closeClient() {
        if (client==this) client=null;
        if (started) {
            started=false;
            clear();
        }
    }
}
