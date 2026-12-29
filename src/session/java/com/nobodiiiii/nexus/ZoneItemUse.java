package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneUse;
import com.nobodiiiii.nexus.zone.ZoneUse.Route;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Split only our own dispatch at the native item invocation. A PASS returned by
 * game mode alone does not prove that it reached that invocation (events and
 * cooldowns can skip it). Never consume the stack on both servers.
 */
public final class ZoneItemUse extends RuntimeException implements AutoCloseable {
    public enum Outcome { CONSUMED, STOP, ITEM, AIR, PASS, REJECTED }
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Bound {}

    static ZoneUse.Start start(Outcome outcome,boolean owner) {
        if (outcome==Outcome.AIR) return ZoneUse.Start.AIR;
        if (outcome!=Outcome.ITEM) return null;
        return owner ? ZoneUse.Start.RETURN_ITEM : ZoneUse.Start.ITEM;
    }

    static Route route(boolean remote,boolean localWrite) {
        return remote ? Route.CAPTURE : localWrite ? Route.OWNER : Route.NATIVE;
    }

    /** Resolve against the actual projected stack for this hand. A sealed
     * item cannot execute here, regardless of which hand requested capture. */
    static final class Dispatch {
        final ZoneUse.Plan plan;
        private final boolean mainOwner,offOwner;
        long revision;
        ZoneUse.Resume resume;

        Dispatch(ZoneUse.Plan plan,boolean mainSealed,boolean offSealed) {
            this.plan=plan;
            revision=plan.target()==null ? -1 : plan.target().revision();
            mainOwner=mainSealed || plan.main()==Route.OWNER;
            offOwner=offSealed || plan.off()==Route.OWNER;
        }

        boolean split(boolean off) { return plan.block() && (off ? offOwner : mainOwner); }
        boolean capture(boolean off) { return !split(off) && plan.route(off)==Route.CAPTURE; }

        boolean returnItem(boolean sealed) {
            if (plan.start()!=ZoneUse.Start.RETURN_ITEM && !sealed) return false;
            resume=new ZoneUse.Resume(plan.start()==ZoneUse.Start.AIR ? ZoneUse.Stage.AIR : ZoneUse.Stage.USE_ON,plan.target());
            return true;
        }

        void completed(Outcome outcome) {
            if (outcome==Outcome.PASS && !plan.offhand())
                resume=new ZoneUse.Resume(ZoneUse.Stage.NEXT_HAND,plan.target());
        }

        ZoneUse.Resume receipt(boolean menu) { return menu ? null : resume; }

        boolean advance(ZoneHeldUse input,long applied) {
            if (applied==revision) return true;
            long base=revision;
            revision=applied;
            return applied>base && ZoneLocalSession.sendInteraction(input.id,
                com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf("kind","useLayout","epoch",input.epoch,
                    "base",base,"revision",applied,"repeatId",input.lastRepeat()));
        }
    }

    private static final ThreadLocal<ZoneItemUse> current = new ThreadLocal<>();
    private final Object player, stack, hand, hit;

    private final ZoneItemUse previous;
    private final boolean split, denied;
    private final ZoneHeldUse input;
    private boolean feedback;

    private ZoneItemUse(Object player, Object stack, Object hand, Object hit, boolean split, ZoneHeldUse input, boolean denied) {
        super(null, null, false, false);
        this.player = player;
        this.stack = stack;
        this.hand = hand;
        this.hit = hit;
        this.split = split;
        this.denied = denied;
        this.input = input;
        feedback = input == null;
        previous = current.get();
        current.set(this);
    }

    @Override public void close() {
        if (previous == null) current.remove();
        else current.set(previous);
    }

    /** An empty result means the owner must resume at the item, without replaying the block. */
    static <T> java.util.Optional<T> dispatch(Object player, Object stack, Object hand, Object hit,
            boolean split, boolean bound, ZoneHeldUse input, java.util.function.Supplier<T> nativeUse) {
        boolean denied = input != null && input.deniedItem(hand);
        if ((split || denied) && !bound) throw new IllegalStateException("Missing native item-use dispatch");
        try (var use = new ZoneItemUse(player,stack,hand,hit,split,input,denied)) {
            try {
                return java.util.Optional.of(nativeUse.get());
            } catch (ZoneItemUse item) {
                if (item != use) throw item;
                return java.util.Optional.empty();
            }
        }
    }

    /** A continuation has no predicting client. This scope does not grant gameplay permissions. */
    static ZoneItemUse continuation(Object player) {
        return new ZoneItemUse(player,null,null,null,false,null,false);
    }

    /** Only a successful grant for an actual foreign snapshot changes feedback. */
    static void acquired(java.util.UUID loan) {
        var use = current.get();
        if (use != null && use.input != null && use.input.id.equals(loan)) use.feedback = true;
    }

    /** A server-only action has no prediction. A borrowed client keeps the
     * native exclusion until its actual item invocation needs feedback. */
    static boolean needsFeedback(Object player, Object serverActor) {
        if (player == null) return false;
        var use = current.get();
        return player == serverActor || use != null && use.player == player && use.feedback;
    }

    // A secondary write may need a lease after the client already played the sound.
    static ZoneHeldUse prediction(Object player) {
        var use = current.get();
        return use != null && use.player == player ? use.input : null;
    }

    static boolean splitting(Object player,Object hand,Object hit) {
        var use=current.get();
        return use!=null && use.split && use.player==player && use.hand==hand && use.hit==hit;
    }

    /** Called immediately before ItemStack.useOn / onItemUse, never on first-use. */
    public static void beforeItem(Object player, Object stack, Object hand, Object hit) {
        var use = current.get();
        if (use == null || use.player != player || use.stack != stack || use.hand != hand || use.hit != hit) return;
        if (use.split) throw use;
        // Denying item prediction does not deny the client's support callback.
        if (use.denied) use.feedback = true;
    }
}
