package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.BlockExchange;
import com.nobodiiiii.nexus.box.BlockCall;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.WorldResources;
import com.nobodiiiii.nexus.box.PortGenerations;
import com.nobodiiiii.nexus.box.CapabilitySession;
import com.nobodiiiii.nexus.box.PortCall;
import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.terrain.ColumnDemand;
import com.nobodiiiii.nexus.terrain.Presence;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainSection;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.util.*;
import java.util.function.Supplier;

/**
 * The projection is scoped to the integrated server's actual level, dimension and authenticated link.
 * Mob and machine callbacks borrow the read view. A local player can use pinned movement
 * sections on the client. Saves and terrain extraction keep seeing the real storage.
 */
public abstract class ZoneWorld implements TerrainView.Source, CapabilitySession.Host {
    static final String MOB_ORIGIN = "NexusMobOrigin";
    private static volatile ZoneWorld active;
    private final ResidentColumns columns;
    private final Thread server = Thread.currentThread();
    private final Object level;
    private java.lang.reflect.Field regionWorld;
    private boolean checkedRegion;
    private ZoneBoxLink link;
    private volatile ZoneBoxLink lane;
    private volatile SpaceContacts clientContacts=new SpaceContacts();
    private SpaceContacts serverContacts=new SpaceContacts();
    private volatile SpaceContacts.Envelopes moving=SpaceContacts.Envelopes.EMPTY;
    private volatile ActorBody.Key mobilePlayer, viewer;
    private ActorBody.Key sampledPlayer, movementOnly;
    private final java.util.concurrent.atomic.AtomicReference<Runnable> pending = new java.util.concurrent.atomic.AtomicReference<>();
    private CapabilitySession direct;
    private boolean portWindowReleased;
    @Override public final void windowReleased() { portWindowReleased=true; }
    private BlockExchange<?,?> exchange;
    private GameVersion.Height peerHeight;
    private int randomCallbacks;
    private WorldResources service;
    private boolean serving;
    private final Map<ActorBody.Key,ActorReference> references=new HashMap<>();
    private final Map<Object,ActorBody.Key> remoteAttached=new IdentityHashMap<>();
    // Only effects actually returned through a public getter acquire an incarnation.
    // A removed and re-applied effect with the same registry key is a different object.
    private record EffectSlot(ActorBody.Key actor,String id) {}
    private record EffectBinding(java.lang.ref.WeakReference<Object> instance,String generation) {}
    private final Map<EffectSlot,EffectBinding> effectBindings=new HashMap<>();
    private long effectGeneration;
    private Object acting;
    private int actorDepth;
    private ActorCall.Method activeMethod;
    private boolean peerEffectEvents;
    private boolean ownerReportsRemoval;
    final boolean awaitingRemoval() { return ownerReportsRemoval; }
    private long argumentTick;
    static final String COMPANION="NexusCompanion";
    final String companionScope() { return scope; }
    void bindCompanion(Object actor,long token) { throw new UnsupportedOperationException(); }
    private ActorLink companionPlayer;
    private Object companionResident;
    private Object demotedPlayer;
    private long demotedEpoch;
    private Object arrivalPlayer;
    private record Modifier(Object attribute,Object id) {}
    private final Map<Object,Map<Modifier,Runnable>> transientModifiers=new IdentityHashMap<>();
    private Set<String> unrepresented=Collections.emptySet();
    private String scope;
    final SectionBindings sections = new SectionBindings(this);
    final com.nobodiiiii.nexus.actor.ActorDirectory actors = new com.nobodiiiii.nexus.actor.ActorDirectory();
    final PortGenerations devices;
    int raw;
    private final List<Presence> bodies = new ArrayList<>();
    private final Set<Integer> outside = new HashSet<>();
    private final Set<Section> lighting = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long[] invalidated = new long[16];
    private int invalidCount;
    private boolean sortedInvalidations;
    private volatile boolean subscribed;
    private volatile Set<Integer> nativeActors = Set.of();
    private volatile List<Presence> peer = List.of(), projected = List.of();
    private final List<Presence> sampledSpaces = new ArrayList<>();
    private List<Presence> localSpaces = List.of();
    private Map<ChunkKey,ColumnDemand> collisionTickets=Map.of();
    private final Map<ChunkKey,ColumnDemand> nativeTickets=new HashMap<>();
    private boolean forwardRegionTickets;
    private Set<ChunkKey> lastWatches;
    private long watchLayout;
    private int depth, machines, blockCallbacks, collisionScans, report;
    private Map<Section,TerrainSection> collisionPages;
    private Section collisionKey;
    private TerrainSection collisionPage;
    private volatile PlayerTerrain playerTerrain;
    private volatile MovementActors movementActors;
    private int clientScans;
    private long nextGapReport;
    private volatile String movementGap;
    TerrainView view;

    ZoneWorld(Object level) { this(level,new PortGenerations()); }
    ZoneWorld(Object level,PortGenerations devices) {
        this.level = level;
        this.columns = new ResidentColumns(level);
        this.devices = devices;
    }

    @Override public final boolean online() { return link!=null && link.open(); }
    void bindSections(ChunkKey column,Object chunk,int first,int end) {}
    Object watchingPlayer(long epoch) { return null; }
    void collectRegionTickets(Map<ChunkKey,ColumnDemand> tickets) {}
    void updateCollisionTickets(Map<ChunkKey,ColumnDemand> previous,Map<ChunkKey,ColumnDemand> next) {
        throw new UnsupportedOperationException("Missing native collision ticket binding");
    }

    private void replaceCollisionTickets(Map<ChunkKey,ColumnDemand> next) {
        if (collisionTickets.equals(next)) return;
        updateCollisionTickets(collisionTickets,next);
        collisionTickets=next;
    }

    /** Replay existing peer light when native storage becomes resident or is replaced. */
    void reconcileChunkLight(Object chunk) {}

    private void connectCapabilities(String remote) {
        var current = ZoneLocalSession.capabilityLink();
        var site = resources();
        var channel=ZoneLocalSession.mountLink();
        if (site!=null) site.control(channel!=null && channel.open() && scope.equals(channel.scope()) ? channel.control() : null);
        if (current!=null && current.window().phase()==com.nobodiiiii.nexus.runtime.DirectionWindow.Phase.FENCED) {
            current.close();
            current=null;
        }
        if (lane==current && service==site) return;
        if (lane!=null) clearPortBindings();
        disconnectCapabilities();
        if (current==null || !current.open() || site==null || !site.discovery() || !scope.equals(current.scope())) return;
        if (view.bounds().isBlockBox()) current.motion().bind();
        lane=current;
        service=site;
        peerHeight=GameVersion.height(remote);
        peerEffectEvents=GameVersion.supports(remote,GameVersion.Feature.EFFECT_EVENTS);
        ownerReportsRemoval=GameVersion.supports(remote,GameVersion.Feature.REMOVAL_REASON)
            && GameVersion.supports(ZoneLocalSession.platform().version(),GameVersion.Feature.EFFECT_EVENTS);
        direct=site.bind(this,current.window(),ZoneLocalSession.platform().version(),remote);
        windowReleased();
    }

    // A paused or stopping server no longer runs the ordinary end-of-tick
    // reconnect path. Retire only its dead binding, never the mount's receipts.
    static void retireClosedCapabilities(Object level) {
        var state=of(level);
        if (state==null || state.lane==null || !state.lane.window().canRetire()) return;
        state.resetPorts();
        state.disconnectCapabilities();
    }

    private void disconnectCapabilities() {
        if (lane!=null) {
            lane.close();
            resetContacts();
        }
        pending.set(null);
        if (exchange!=null) exchange.bind(null,null);
        exchange=null;
        if (service!=null) service.unbind(direct);
        lane=null;
        direct=null;
        service=null;
    }

    @Override public final boolean wake(Runnable task) {
        if (active!=this || !pending.compareAndSet(null,task)) return false;
        java.util.concurrent.locks.LockSupport.unpark(server);
        return true;
    }

    /** Only the matching server at an outer boundary can start a service loop. */
    public static void safePoint() {
        safePoint(false);
    }

    private static void safePoint(boolean beforeDirectoryRefresh) {
        var state=active;
        if (state==null || state.server!=Thread.currentThread() || state.depth!=0 || state.raw!=0
                || state.blockCallbacks!=0 || state.serving || state.acting!=null) return;
        var next=state.pending.getAndSet(null);
        if (next!=null) {
            next.run();
            state.afterService();
        }
        // A pending service can transfer a cell and advance the view. Evaluate
        // readiness after its native callbacks, against the resulting layout.
        if (!beforeDirectoryRefresh || state.actors.current(state.view.layout())) state.serveMotion();
    }

    /** The provider is back at its outer server boundary. Native callbacks
     * may now open their own direction to read the other world's neighbours. */
    void afterService() {}

    @Override public final boolean serveMotion() {
        var link=lane;
        if (link==null || !link.motion().pending() || this!=active || server!=Thread.currentThread()
                || serving || !online()) return false;
        // A suspended outbound read is not storage access by the solver.
        // Never lift a nested raw guard, a write, or a publication scope.
        int prior=raw;
        if (prior!=0 && (prior!=1 || direct==null || !direct.waitingForBlockRead())) return false;
        if (prior!=0) Count.SPACE_MOTION_DURING_READ.hit();
        serving=true;
        raw=0;
        try { link.motion().serve(request -> request instanceof TargetItem.Query pick
            ? answerItem(pick) : solveMotion(request)); }
        finally { raw=prior; serving=false; }
        return true;
    }

    SpaceMotion.Answer solveMotion(SpaceMotion.Request query) { return null; }

    /** Same authenticated, owner-thread queue as exact clips. Never turn a query
     * into a speculative ray, a player interaction, or an inventory loan. */
    static TargetItem.Result pickItem(Object level,boolean client,long layout,TargetItem.Block block,
                                      Object player,java.util.function.Function<ActorBody.Key,ActorBody> sample,
                                      ActorReference entity,SpaceMotion.Vector point) {
        long start=SyncTiming.now();
        var world=client ? active : of(level);
        var session=ZoneLocalSession.state();
        var state=session==null ? null : session.current();
        if (world==null || state==null || !state.bounds().isBlockBox() || !world.online()
                || WorldAccess.closing() || ZoneLocalSession.saving()
                || !client && (world.serving || world.raw!=0 || !world.ready())) return null;
        var lane=world.lane;
        var viewer=world.viewer;
        if (lane==null || !lane.open() || layout!=state.layoutRevision()
                || client && (viewer==null || !session.ownsAuthority(state) || state.epoch()!=viewer.playerEpoch())) return null;
        var body=player==null ? null : client ? sample.apply(viewer) : world.owned(player);
        if (player!=null && (body==null || !body.has(ActorBody.PLAYER) || body.key().playerEpoch()!=state.epoch())) return null;
        var key=entity==null ? null : entity.nexusLink().body().key();
        if (key!=null && (client || !entity.nexusLink().valid() || world.actors.lookup(key)==null)) return null;
        Count.BLOCK_PICK_ITEM_REQUEST.hit();
        SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.prepare,start);
        var result=lane.motion().pickItem(new TargetItem.Query(layout,state.epoch(),body,block,key,point),
            client ? null : world::serveMotion);
        var after=session.current();
        if (result==null || active!=world || lane!=world.lane || !lane.open() || !world.online()
                || session!=ZoneLocalSession.state() || after==null || after.layoutRevision()!=layout
                || state.epoch()!=after.epoch() || state.owner()!=after.owner() || WorldAccess.closing()
                || client && !viewer.equals(world.viewer)) return null;
        return result;
    }

    private ActorReference itemPlayer;

    private TargetItem.Result answerItem(TargetItem.Query request) {
        long start=SyncTiming.now();
        var session=ZoneLocalSession.state();
        var state=session==null ? null : session.current();
        if (state==null || !ready() || state.epoch()!=request.epoch() || state.layoutRevision()!=request.layout()
                || request.layout()!=view.layout() || ZoneLocalSession.saving()) return null;
        try {
            var body=request.player();
            if (body!=null) {
                if (!acceptsMotion(request,body,body.key())) return null;
                // Separate from both live actors and persistent callback references.
                if (itemPlayer==null || !itemPlayer.nexusLink().body().key().equals(body.key())) {
                    itemPlayer=createReference(new ActorLink(this,body));
                    if (itemPlayer==null) throw new IllegalStateException("Missing item query player binding");
                }
                if (body.equals(itemPlayer.nexusLink().body())) itemPlayer.nexusRefresh();
                else itemPlayer.nexusLink().argument(itemPlayer,body);
            }
            Object target=null;
            if (request.entity()!=null) {
                var key=request.entity();
                target=actors.owner(key);
                if (!referencesLive() || target==null || target!=nativeActor(key.id())) return null;
                var current=owned(target);
                if (current==null || !current.key().equals(key) || current.has(ActorBody.DEAD)) return null;
            }
            SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.authorize,start);
            return nativeItem(request,target,body==null ? null : itemPlayer);
        } catch (Exception | LinkageError failure) {
            itemPlayer=null;
            itemError(failure);
            return null;
        }
    }

    TargetItem.Result nativeItem(TargetItem.Query request,Object entity,ActorReference player) throws Exception { return null; }

    static void itemError(Throwable error) {
        Count.BLOCK_PICK_ITEM_ERROR.hit();
        ZoneLocalSession.platform().bridge().diagnostics.put("pickItemError",error.toString());
    }

    private void updatePreviewGate() {
        if (lane==null || !view.bounds().isBlockBox()) return;
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        long revision=view.layout();
        lane.motion().previewReady(revision,current!=null && current.layoutRevision()==revision && actors.current(revision));
    }

    /** Layout handoff and actor publication happen at distinct server safe points.
     * An internally consistent directory for the previous layout cannot authorize this request. */
    final boolean acceptsMotion(SpaceMotion.Request request,ActorBody body,ActorBody.Key identity) {
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        if (current==null || current.layoutRevision()!=request.layout() || view.layout()!=request.layout()) {
            if (Features.DETAILS) {
                String mismatch=current==null ? "NO_SESSION" : current.layoutRevision()==request.layout() ? "VIEW"
                    : view.layout()==request.layout() ? "SESSION" : "SESSION_AND_VIEW";
                staleRequest(Count.SPACE_LAYOUT_STALE,request,mismatch,current==null ? -1 : current.layoutRevision());
            }
            updatePreviewGate();
        } else if (!actors.current(request.layout())) {
            if (Features.DETAILS) staleRequest(Count.SPACE_DIRECTORY_STALE,request,"DIRECTORY",current.layoutRevision());
            actors.recordStale(request.layout());
            updatePreviewGate();
        }
        else if (!actors.accepts(identity)) Count.SPACE_IDENTITY_STALE.hit();
        else if (request instanceof SpaceMotion.Query && body.has(ActorBody.GHOST|ActorBody.SPECTATOR|ActorBody.RIDER|ActorBody.DEAD))
            Count.SPACE_BODY_INELIGIBLE.hit();
        else if ((body==null || body.has(ActorBody.PLAYER))
                && (session.ownsAuthority(current) || current.epoch()!=identity.playerEpoch())) Count.SPACE_PLAYER_STALE.hit();
        else return true;
        return false;
    }

    private void staleRequest(Count counter,SpaceMotion.Request request,String reason,long sessionLayout) {
        var link=lane;
        String kind=SpaceMotion.kind(request);
        counter.event(kind+"."+reason,kind+" id="+(link==null ? 0 : link.motion().solvingId())
            +" layout="+request.layout()+" session="+sessionLayout+" view="+view.layout()
            +" directory="+actors.layout()+" peerDirectory="+actors.peerLayout());
    }

    /** A foreign cell or a moving envelope only selects a candidate.
     * The other server performs the actual native clip. */
    static SpaceMotion.Hit clipSpace(Object entity,Object level,boolean client,Point from,Point to,boolean fluids,
                                    boolean terrain,
                                    java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        return clipSpace(entity,level,client,from,to,fluids,terrain,false,sample);
    }

    static SpaceMotion.Hit clipSpace(Object entity,Object level,boolean client,Point from,Point to,boolean fluids,
                                    boolean terrain,boolean outline,
                                    java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        return clipSpace(entity,level,client,from,to,SpaceMotion.RayBlock.OUTLINE,
            fluids ? SpaceMotion.RayFluid.ANY : SpaceMotion.RayFluid.NONE,terrain,outline,entity==null,sample);
    }

    static SpaceMotion.Hit clipSpace(Object entity,Object level,boolean client,Point from,Point to,
                                    SpaceMotion.RayBlock shape,SpaceMotion.RayFluid fluid,boolean terrain,boolean outline,
                                    boolean independent,java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        var world=client ? active : of(level);
        if (world==null || !world.online() || !client && world.serving) return null;
        if (!terrain && !world.moving.intersects(from,to)) return null;
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        var lane=world.lane;
        if (current==null || lane==null || !lane.open() || WorldAccess.closing()) return null;
        var key=client ? world.viewer : null;
        if (client && (key==null || !session.ownsAuthority(current) || current.epoch()!=key.playerEpoch())) return null;
        boolean empty=client && entity==null;
        var body=empty ? null : client ? sample.apply(key) : world.owned(entity);
        if (!empty && body==null) return null;
        var ray=new SpaceMotion.Ray(current.layoutRevision(),body,empty ? key : null,
            new SpaceMotion.Vector(from.x(),from.y(),from.z()),new SpaceMotion.Vector(to.x(),to.y(),to.z()),
            shape,fluid,outline && Features.OUTLINE,independent);
        if (!client) Count.SPACE_RAY_QUERY.hit();
        var hit=client ? lane.motion().preview(ray,current.owner()) : lane.motion().clip(ray);
        if (client && hit==null) return null;
        var after=session.current();
        if (hit==null || world!=active || lane!=world.lane || !lane.open() || after==null ||
                after.layoutRevision()!=current.layoutRevision() || after.epoch()!=current.epoch() || after.owner()!=current.owner()
                || client && !key.equals(world.viewer)) {
            if (!client) Count.SPACE_RAY_REFUSED.hit();
            return null;
        }
        if (!client && hit.block()) Count.SPACE_RAY_HIT.hit();
        return hit;
    }

    static SpaceMotion.Vector physical(Object level,boolean client,UUID space,long cell,SpaceMotion.Vector local) {
        var point=transform(level,client,space,cell,local,null);
        return point==null ? null : point.physical();
    }

    static SpaceMotion.Point emission(Object level,UUID space,SpaceMotion.Vector local,SpaceMotion.Vector velocity) {
        var point=transform(level,false,space,null,local,velocity);
        if (point==null) Count.SPACE_DROP_DEFERRED.hit();
        return point;
    }

    private static SpaceMotion.Point transform(Object level,boolean client,UUID space,Long cell,
                                               SpaceMotion.Vector local,SpaceMotion.Vector velocity) {
        if (!Features.SPACE) return null;
        var world=client ? active : of(level);
        if (world==null || !world.online() || !client && world.serving) return null;
        var lane=world.lane;
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        if (current==null || lane==null || !lane.open() || WorldAccess.closing()) return null;
        if (velocity!=null && world.view.layout()!=current.layoutRevision()) return null;
        var point=lane.motion().transform(new SpaceMotion.Position(current.layoutRevision(),space,cell,local,velocity));
        var after=session.current();
        if (point==null || world!=active || lane!=world.lane || !lane.open() || after==null
                || after.layoutRevision()!=current.layoutRevision() || (point.velocity()==null)!=(velocity==null)) {
            Count.SPACE_POINT_REFUSED.hit();
            return null;
        }
        return point;
    }

    final BlockCall.Reply blockReceipt(BlockCall call,BlockCall.Reply reply) {
        if (call.method().writes() && reply.status()==BlockCall.Status.VALUE) {
            long pos=call.position();
            view.detailChanged(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
        }
        return reply;
    }

    @Override public final void remoteBlockChanged(long pos) {
        int x=ZoneCells.x(pos), y=ZoneCells.y(pos), z=ZoneCells.z(pos);
        view.remoteChanged(x,y,z);
        var old = playerTerrain;
        if (old == null) return;
        var updated = old.changed(view, x, y, z);
        if (updated != old) playerTerrain = updated;
    }

    // Publish the new ownership mask and surviving cells together.
    private void refreshPlayerTerrain() {
        var old = playerTerrain;
        if (old != null) playerTerrain = old.refresh(view);
    }

    static boolean landingReady(Object level,double x0,double y0,double z0,double x1,double y1,double z1) {
        var terrain=of(level);
        return terrain!=null && terrain.online() && terrain.view.ready(x0,y0,z0,x1,y1,z1);
    }

    final void publishPlayerTerrain(ZoneSessionState session,long epoch,int x,int y,int z,
                                    java.util.function.Predicate<Section> foreground) {
        playerTerrain = PlayerTerrain.capture(view, session, epoch, x, y, z, foreground);
        movementActors=Features.ENTITY_QUERY && mobilePlayer!=null && mobilePlayer.playerEpoch()==epoch
            && actors.current(view.layout()) ? MovementActors.capture(this,session,mobilePlayer,x,y,z,movementActors) : null;
    }

    final void clearPlayerTerrain() { playerTerrain=null; movementActors=null; }

    final boolean predicting(MovementActors projection) {
        return this==active && projection.sameGeneration(movementActors) && projection.player.equals(mobilePlayer)
            && online() && projection.authorized();
    }

    static MovementActors movementActors(Object level,long layout) {
        var world=active;
        if (world==null || world.level!=level) return null;
        var projection=world.movementActors;
        return projection!=null && projection.layout==layout && world.predicting(projection) ? projection : null;
    }

    // Movement packet validation also queries collision shapes outside Entity.move().
    // The ordinary Level hook has already merged candidates while inside an actor scope.
    static ZoneWorld movementValidation(Object level,Object mover) {
        var world=of(level);
        if (world==null || world.mobilePlayer==null || world.actors.owner(world.mobilePlayer)!=mover
                || world.raw!=0 || world.serving || !world.view.bounds().isBlockBox() || !world.referencesLive()
                || querying(level)!=null) return null;
        return world;
    }

    static boolean hasPlayerTerrain() {
        var world=active;
        return world!=null && world.playerTerrain!=null;
    }

    static void movementPending(int x,int y,int z) {
        Count.WORLD_MOVEMENT_PENDING.hit();
        if (!Features.DETAILS) return;
        var world=active;
        var terrain=world==null ? null : world.playerTerrain;
        if (terrain==null) return;
        long now=System.currentTimeMillis();
        if (now<world.nextGapReport) return;
        world.nextGapReport=now+1000;
        world.movementGap="time="+now+",cell="+x+","+y+","+z+",epoch="+terrain.epoch+",layout="+terrain.layout;
    }

    static TerrainCell movementCell(Object level,long layout,int x,int y,int z) {
        var world=active;
        if (world==null || world.level!=level) return null;
        var terrain=world.playerTerrain;
        if (terrain==null || terrain.layout!=layout) return null;
        var page = terrain.page(x, y, z);
        if (page == null || !world.online() || !terrain.authorized()) return null;
        var cell = page.get(com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(x,y,z));
        // A base palette certifies air, never the shape of an occupied cell.
        return cell==null || cell.detailed() || cell.has(TerrainCell.AIR) ? cell : TerrainCell.UNKNOWN;
    }

    private void resetContacts() {
        // Never clear the prediction thread's map from the integrated server.
        clientContacts=new SpaceContacts();
        serverContacts=new SpaceContacts();
    }

    final void sampled(ActorBody body) {
        actors.add(body);
        if (body.companion()!=0 && (!body.has(ActorBody.DEAD) || peerEffectEvents))
            remoteAttached.put(actors.owner(body.key()),body.key());
        if (body.has(ActorBody.PLAYER) && body.key().playerEpoch()>0) sampledPlayer=body.key();
    }

    // Ordinary block rays and moving-space contacts still need a lifetime, player epoch
    // and duplicate-UUID check. Keep those local without publishing an interaction target.
    final void sampledIdentity(ActorBody.Key key) {
        actors.localIdentity(key);
        if (key.playerEpoch()>0) sampledPlayer=key;
    }

    // Preserve the owner's real bounds and identity for a peer-hosted menu. This does not
    // register a viewer or change the owner's checks on actor calls during the loan.
    final void sampleMovement(Object player,int id,UUID uuid,long epoch,
                              java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        if (epoch<=0) return;
        movementOnly=actors.identify(player,id,uuid,epoch);
        if (Features.ENTITY_QUERY) actors.add(sample.apply(movementOnly));
    }

    static SpaceContacts contacts(Object level,boolean client) {
        if (!Features.SPACE) return null;
        var world=client ? active : of(level);
        if (world==null || world.moving.isEmpty()) return null;
        return client ? world.clientContacts : world.serverContacts;
    }

    static boolean needsSupport(Object entity,Object level,boolean client,int id,UUID uuid,int tick) {
        var contacts=contacts(level,client);
        if (contacts==null) return false;
        var key=contacts.supportedLastTick(entity,tick);
        if (key==null || key.id()!=id || !key.uuid().equals(uuid)) return false;
        var world=client ? active : of(level);
        var lane=world==null ? null : world.lane;
        if (lane==null || !lane.open() || !world.online() || WorldAccess.closing()
                || contacts!=(client ? world.clientContacts : world.serverContacts)) return false;
        return client ? key.equals(world.actors.predictionKey(id,uuid)) : world.actors.owner(key)==entity;
    }

    static SpaceContacts.Step motion(Object entity,Object level,boolean client,
            double x0,double y0,double z0,double x1,double y1,double z1,
            double x,double y,double z,boolean flying,java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        return motion(entity,level,client,0,null,0,x0,y0,z0,x1,y1,z1,x,y,z,flying,sample);
    }

    // Player prediction follows input authority. Every other client replica
    // must instead match a native lifetime on this instance's integrated server.
    static SpaceContacts.Step motion(Object entity,Object level,boolean client,int id,UUID replica,int tick,
            double x0,double y0,double z0,double x1,double y1,double z1,
            double x,double y,double z,boolean flying,java.util.function.Function<ActorBody.Key,ActorBody> sample) {
        if (!Features.SPACE) return null;
        var world=client ? active : of(level);
        if (world==null || world.moving.isEmpty() || !world.online()) return null;
        var contacts=client ? world.clientContacts : world.serverContacts;
        if (!contacts.near(entity,world.moving,x0,y0,z0,x1,y1,z1,x,y,z)) return null;
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        var lane=world.lane;
        if (current==null || lane==null || !lane.open() || WorldAccess.closing()) return null;
        boolean input=client && replica==null;
        var key=!client ? null : input ? world.mobilePlayer : world.actors.predictionKey(id,replica);
        if (client && (key==null || input && (!session.ownsAuthority(current) || current.epoch()!=key.playerEpoch()))) {
            contacts.clear(entity);
            return null;
        }
        var body=client ? sample.apply(key) : world.owned(entity);
        if (body==null || body.has(ActorBody.GHOST|ActorBody.SPECTATOR|ActorBody.RIDER|ActorBody.DEAD)) return null;
        if (input) {
            Count.SPACE_MOTION_PLAYER_QUERY.hit();
            if (world.viewer==null) Count.SPACE_MOTION_MOVEMENT_ONLY.hit();
        } else if (client) Count.SPACE_MOTION_CLIENT_ENTITY.hit();
        var step=contacts.query(lane,current.layoutRevision(),entity,body,x,y,z,flying,tick);
        var after=session.current();
        if (world!=active || lane!=world.lane || !lane.open() || after==null ||
                contacts!=(client ? world.clientContacts : world.serverContacts) ||
                client && !key.equals(input ? world.mobilePlayer : world.actors.predictionKey(id,replica)) ||
                after.layoutRevision()!=current.layoutRevision() || after.epoch()!=current.epoch() || after.owner()!=current.owner()) {
            contacts.clear(entity);
            return null;
        }
        if (client && !input && step!=null && step.result()!=null && step.result().has(SpaceMotion.BELOW))
            Count.SPACE_MOTION_CLIENT_CONTACT.hit();
        return step;
    }

    @Override public final boolean ready() { return blockDenial()==null; }
    @Override public final Count blockDenial() {
        if (active!=this || server!=Thread.currentThread() || !online() || lane==null || !lane.open()
                || service==null || service!=resources()) return Count.BLOCK_SESSION_OFFLINE;
        var denial=service.discoveryDenial();
        if (denial!=null || service.continuing()) return denial;
        if (WorldAccess.closing()) return Count.BLOCK_SESSION_CLOSING;
        return ZoneLocalSession.serverPaused(ZoneLocalSession.platform().paused()) ? Count.BLOCK_SESSION_PAUSED : null;
    }
    @Override public final boolean bound(long pos) {
        return bound(view.bounds(),ZoneCells.x(pos)>>4,ZoneCells.z(pos)>>4);
    }
    @Override public final PortGenerations generations() { return devices; }

    @Override public final void nativeScope(boolean entering) {
        if (entering) {
            if (depth!=0 || machines!=0 || serving) throw new IllegalStateException("Nested provider entry");
            serving=true;
            depth++;
        } else {
            depth--;
            serving=false;
        }
    }

    /** A local block entity or scheduled update may wait, never a serving provider or raw read. */
    public static boolean calling(Object level) {
        var state=of(level);
        return state!=null && state.machines>0 && !state.serving && state.raw==0;
    }

    /** One native provider or interface lookup. No ambient permission for mutations. */
    public static PortCall.Reply lookup(Object level,long pos,long device,Kind kind,int face,boolean presence) {
        if (!Features.PORTS || kind!=null && !Features.port(kind)) return PortCall.Reply.DENIED;
        var state=of(level);
        if (state==null || state.direct==null || !state.online() || state.raw!=0 || state.serving
                || state.collisionScans!=0 || state.collisionPages!=null) return null;
        boolean borrowed=state.direct.blockWindow()!=0;
        try {
            return kind==null ? state.direct.describe(pos) : state.direct.lookup(pos,device,kind,face,presence);
        } finally { if (!borrowed) state.endBlockCall(); }
    }
    public static PortCall.Result invoke(Object level,long position,long device,PortCall.Query query) {
        if (!Features.port(query.kind())) return PortCall.Result.ZERO;
        var state=of(level);
        if (state==null || state.direct==null || device==0 || state.serving || state.raw!=0) return PortCall.Result.ZERO;
        if (!state.view.bounds().isBlockBox()) return query.method().moves() ? PortCall.Result.ZERO : null;
        if (query.method().moves() && !calling(level)) return PortCall.Result.ZERO;
        boolean borrowed=state.direct.blockWindow()!=0;
        try { return state.direct.call(position,device,query); }
        finally { if (!borrowed) state.endBlockCall(); }
    }

    /** Inspect a remote cell from the owning integrated server's thread, even outside a tick
     * callback. Null delegates to the native world. UNKNOWN means retry after the next update.
     * The result has no world, block entity or write handle. This never waits for a socket. */
    public static TerrainCell inspect(Object level, int x, int y, int z) {
        var state = of(level);
        return state == null ? null : state.query(x,y,z);
    }

    public static TerrainView.Status status(Object level,int x,int y,int z) {
        var state = of(level);
        return state == null ? TerrainView.Status.LOCAL : state.view.status(x,y,z);
    }

    public static com.nobodiiiii.nexus.terrain.TerrainSection section(Object level,int cx,int sy,int cz) {
        var state = of(level);
        return state==null ? null : state.view.section(new Section(cx,sy,cz));
    }

    /** Public side masks use Forge's common direction numbering. -1 means unsided. */
    public static int ports(Object level, long position) {
        if (!Features.PORTS) return 0;
        var state = of(level);
        var cell = state == null ? null : state.view.portDetail(position);
        return cell == null ? 0 : cell.ports();
    }

    /** Terrain masks omit aligned grid cells. Inside a live mount the native
     * owner determines whether a capability must be requested from its peer. */
    final boolean remotePort(int x,int y,int z) {
        if (service==null || !service.movingCells()) return view.remote(x,y,z);
        return y>=ZoneBounds.MIN_BOX_Y && y<ZoneBounds.MAX_BOX_Y && x>=-30000000 && x<30000000
            && z>=-30000000 && z<30000000 && !service.owns(ZoneCells.pack(x,y,z));
    }

    public static boolean authorized(Object world,long position,long generation,Object provider,int face,Kind kind) {
        if (kind==null || !Features.port(kind)) return false;
        var state = of(world);
        return state!=null && state.online() && state.bound(state.view.bounds(),ZoneCells.x(position)>>4,ZoneCells.z(position)>>4)
            && !state.remotePort(ZoneCells.x(position),ZoneCells.y(position),ZoneCells.z(position))
            && state.devices.permits(position,generation,provider,face,kind);
    }

    private static boolean portPosition(int x,int y,int z) {
        return Features.PORTS && y>=ZoneBounds.MIN_BOX_Y && y<ZoneBounds.MAX_BOX_Y
            && x>=-30000000 && x<30000000 && z>=-30000000 && z<30000000;
    }

    static void replacing(Object world,int x,int y,int z) {
        var state = of(world);
        if (state==null || !portPosition(x,y,z)) return;
        state.devices.revoke(ZoneCells.pack(x,y,z));
        if (state.subscribed) state.view.tileChanged(x,y,z);
    }

    /** The loader invalidated a provider, independently of terrain or inventory dirtiness. */
    public static void capabilityInvalidated(Object world,long pos) {
        var state=of(world);
        if (state!=null) state.devices.revoke(pos);
    }

    /** A short-lived preview. Neither inspecting a block nor looking at a stock sample initiates a debit. */
    public static BoxWire.Stock stock(Object level, int x, int y, int z, Kind kind, int face) {
        if (kind==null || !Features.port(kind)) return null;
        var state = of(level);
        if (state == null || !portPosition(x,y,z)) return null;
        var cell = state.view.portDetail(ZoneCells.pack(x,y,z));
        if (cell == null || (cell.capabilities(face) & (1 << kind.ordinal()))==0) return null;
        var resources = state.resources();
        return resources == null ? null : resources.stock(ZoneCells.pack(x,y,z),kind,face);
    }

    /** Resolve an interface in this caller's Minecraft API. Never return a foreign native object. */
    public static Object blockEntity(Object level, int x, int y, int z) {
        var state = of(level);
        // Only native boxes can have a saved local balance. The adapter checks its actual storage.
        if (state == null || !Features.PORTS && !state.view.bounds().isBlockBox()
            || !state.online() || !state.bound(state.view.bounds(),x>>4,z>>4)
            || !state.remotePort(x,y,z)) return null;
        return state.portAt(ZoneCells.pack(x,y,z));
    }

    abstract WorldResources resources();
    abstract Object portAt(long pos);
    abstract void retirePort(long pos,long through);
    abstract void unloadPorts(int x, int z);
    abstract void resetPorts();
    void clearPortBindings() { resetPorts(); }
    void refreshPorts() {}

    ActorReference createReference(ActorLink link) { return null; }

    final boolean referencesLive() {
        return active==this && server==Thread.currentThread() && online() && actors.current(view.layout());
    }

    final ActorReference reference(ActorBody body) {
        if (!Features.ENTITY_QUERY) return null;
        ActorReference value=references.get(body.key());
        if (value==null) {
            var link=new ActorLink(this,body);
            value=createReference(link);
            if (value==null) return null;
            link.bind(value);
            value.nexusRefresh();
            references.put(body.key(),value);
            link.restore();
        } else value.nexusLink().refresh(value,body);
        return value;
    }

    private void markRemoteAttachment(Object actor,ActorBody body,boolean attached) {
        if (attached) {
            if (body.companion()==0) {
                long token;
                do { token=UUID.randomUUID().getLeastSignificantBits(); } while (token==0);
                bindCompanion(actor,token);
            }
            remoteAttached.put(actor,body.key());
        } else {
            remoteAttached.remove(actor);
            bindCompanion(actor,0);
        }
    }

    public final boolean hasRemoteAttachment(Object actor) {
        return remoteAttached.containsKey(actor);
    }

    /** Active companion redirect for resident frozen observers while P executes a bound companion step. */
    public static ActorLink companionLink(Object level,Object player) {
        var state=of(level);
        if (state==null || player==null || state.companionResident!=player) return null;
        var link=state.companionPlayer;
        return link!=null && link.valid() ? link : null;
    }

    static void trackModifier(Object level,Object player,Object attribute,Object id,Runnable remove) {
        ZoneWorld world=of(level);
        if (world==null) return;
        var key=new Modifier(attribute,id);
        if (remove!=null) world.transientModifiers.computeIfAbsent(player,ignored -> new HashMap<>()).put(key,remove);
        else {
            var current=world.transientModifiers.get(player);
            if (current!=null) current.remove(key);
        }
    }

    private void clearModifiers(Object player) {
        var current=transientModifiers.remove(player);
        if (current!=null) for (var remove:current.values()) remove.run();
    }

    /** Wait for the new player's actual publication before asking which registrations it lacks. */
    static void demoted(Object level,Object player,long epoch) {
        if (!Features.ENTITY_QUERY) return;
        ZoneWorld world=of(level);
        if (world!=null) {
            world.clearModifiers(player);
            world.arrivalPlayer=null;
            world.unrepresented=Collections.emptySet();
            world.demotedPlayer=player;
            world.demotedEpoch=epoch;
        }
    }

    static void promoted(Object level,Object player,PlayerCompanion transfer,Set<String> missing) {
        if (!Features.ENTITY_QUERY) return;
        ZoneWorld world=of(level);
        if (world==null) return;
        world.demotedPlayer=null;
        world.arrivalPlayer=player;
        world.unrepresented=missing;
        if (transfer==null) return;
        world.references.entrySet().removeIf(entry -> {
            var link=entry.getValue().nexusLink();
            if (!link.body().has(ActorBody.PLAYER) || !entry.getKey().uuid().equals(transfer.actor())
                    || link.body().companion()!=transfer.token()) return false;
            link.promoted();
            return true;
        });
    }

    private void resumeObserverEffects() {
        if (demotedPlayer==null || direct==null || !referencesLive()) return;
        for (var player:actors.players()) {
            if (player.has(ActorBody.INVENTORY_LENT)) continue;
            if (player.key().playerEpoch()<=demotedEpoch || residentObserver(player.key())!=demotedPlayer) continue;
            var ref=reference(player);
            if (ref!=null && ref.nexusAdopt(demotedPlayer)) demotedPlayer=null;
            return;
        }
    }

    /** Resident observer matching the bound remote player, if this side is currently observing. */
    Object residentObserver(ActorBody.Key key) { return null; }
    Object playerGeneration(ActorBody body) { return this; }
    void releasePlayerIndex() {}

    ZoneLoanTarget<?> menuLoan(long epoch) { return null; }

    // Each native entry has a distinct operation in the existing receipt book. Never
    // replay a step by tickCount: even same-tick entries may have observable effects.
    public final boolean effectTick(Object entity,int tickCount) {
        return Features.ENTITY_QUERY && remoteAttached.containsKey(entity)
            && effectStep(entity,ActorCall.Method.EFFECT_TICK,tickCount,null,null);
    }

    public final void effectHurt(Object entity,Object directSource,Object cause,float amount,String type,String message,
                                 int flags,ActorDamage.Point point) {
        if (!peerEffectEvents || !Features.ENTITY_DAMAGE || !remoteAttached.containsKey(entity)) return;
        var immediate=ActorLink.subject(this,directSource);
        var responsible=directSource==cause ? immediate : ActorLink.subject(this,cause);
        if (directSource!=null && immediate==null || cause!=null && responsible==null || !Float.isFinite(amount)
                || message==null || message.isEmpty() || message.length()>256 || type==null || type.length()>256) {
            missed(ActorCall.Method.EFFECT_HURT,"SOURCE");
            return;
        }
        effectStep(entity,ActorCall.Method.EFFECT_HURT,amount,new ActorDamage(type,message,flags,immediate,responsible,point),null);
    }

    public final void effectEnd(Object entity,boolean killed) {
        if (peerEffectEvents && remoteAttached.containsKey(entity))
            effectStep(entity,ActorCall.Method.EFFECT_END,killed ? 1 : 0,null,null);
    }

    public final boolean effectCure(Object entity,int cureMode,String cureKey,int count) {
        if (!Features.ENTITY_QUERY || actorDepth!=0 && acting==entity
                && (activeMethod==ActorCall.Method.EFFECT_CLEAR || activeMethod==ActorCall.Method.EFFECT_CURE)) return false;
        if (cureKey.length()>(cureMode==ActorCall.CURE_ITEM ? ActorCall.MAX_ITEM_CHARS : 256))
            return missed(ActorCall.Method.EFFECT_CURE,"OVERSIZE");
        var payload=new ActorCall.Payload(cureKey,"",cureMode,count,0);
        if (entity instanceof ActorReference ref) {
            var link=ref.nexusLink();
            return link!=null && link.boundTo(ref) && link.clearEffects(payload);
        }
        return remoteAttached.containsKey(entity) && effectStep(entity,ActorCall.Method.EFFECT_CURE,0,null,payload);
    }

    private static boolean missed(ActorCall.Method method,String reason) {
        if (Features.DETAILS) Count.ACTOR_EFFECT_STEP_MISSED.event(method.name(),method+" "+reason);
        return false;
    }

    private boolean effectStep(Object entity,ActorCall.Method method,double value,ActorDamage damage,ActorCall.Payload payload) {
        if (raw!=0 || direct==null || serving && (actorDepth==0 || acting!=entity || method==ActorCall.Method.EFFECT_TICK))
            return missed(method,"SCOPE");
        ActorBody body=owned(entity);
        if (body==null || body.companion()==0 || !body.key().equals(remoteAttached.get(entity)))
            return missed(method,"STALE");
        Object prior=beginActor(entity);
        try {
            var reply=direct.affect(body,null,method,value,0,0,damage,payload);
            if (!reply.executed()) return missed(method,"NOT_CONFIRMED");
            switch (method) {
                case EFFECT_TICK -> {
                    Count.ACTOR_EFFECT_TICK.hit();
                    if (!reply.result()) markRemoteAttachment(entity,body,false);
                }
                case EFFECT_END -> {
                    Count.ACTOR_EFFECT_END.hit();
                    markRemoteAttachment(entity,body,false);
                }
                case EFFECT_HURT -> Count.ACTOR_EFFECT_HURT.hit();
                case EFFECT_CURE -> Count.ACTOR_EFFECT_CURE.hit();
                default -> throw new IllegalStateException("Unexpected companion action");
            }
            return reply.result();
        } finally { endActor(prior); }
    }

    @Override public final long actorSampleTick() { return actors.localTick(); }

    final ActorReference argument(ActorBody body) { return argument(body,argumentTick); }

    private ActorReference argument(ActorBody body,long observed) {
        if (body==null) return null;
        // Only an owner-stamped server call may change the shared directory. Temporary
        // motion / pick arguments are not target publications.
        if (observed==0 ? !actors.accepts(body.key()) : !actors.observe(body.key(),body,observed)) return null;
        var ref=reference(body);
        if (ref==null || !ref.nexusLink().valid()) return null;
        ref.nexusLink().argument(ref,body,observed==0 ? actors.peerTick() : observed);
        return ref;
    }
    final Object resolve(ActorDamage.Subject subject) {
        if (subject==null) return null;
        if (!subject.atReceiver()) return argument(subject.body());
        var key=subject.body().key();
        Object nativeValue=actors.owner(key);
        var current=owned(nativeValue);
        return current!=null && key.equals(current.key()) ? nativeValue : null;
    }
    Object nativeActor(int id) { return null; }
    ActorBody snapshot(Object actor) { return null; }
    Boolean invokeActor(Object receiver,ActorCall request) { throw new UnsupportedOperationException(); }
    Object activeEffect(Object receiver,String id) { throw new UnsupportedOperationException(); }
    ActorCall.Payload describeEffect(Object instance,String id,String generation) { throw new UnsupportedOperationException(); }
    Boolean updateEffect(Object instance,ActorCall.Payload value) { throw new UnsupportedOperationException(); }

    /** The receiver must still be the very same registered object, even if its numeric id was reused. */
    final ActorBody owned(Object actor) {
        if (actor==null || actor instanceof ActorReference) return null;
        var state=snapshot(actor);
        return state!=null && nativeActor(state.id())==actor ? state : null;
    }

    private static boolean permitsActor(ActorCall.Method method) {
        return switch (method) {
            case PUSH, VELOCITY, SET_VELOCITY -> Features.ENTITY_PUSH;
            case HURT, KNOCKBACK, KILLED, EFFECT_HURT -> Features.ENTITY_DAMAGE;
            case HEAL, IGNITE, EFFECT_TICK, EFFECT_CURE, EFFECT_SYNC, ATTRIBUTE_MOD, EFFECT_GET, EFFECT_HAS,
                 EFFECT_UPDATE, EFFECT_CLEAR, EFFECT_END, SET_HEALTH, SET_ABSORPTION -> Features.ENTITY_QUERY;
        };
    }

    final boolean canAttack() {
        return Thread.currentThread()==server && raw==0 && direct!=null && (!serving || acting!=null)
            && actorDepth<com.nobodiiiii.nexus.runtime.DirectionWindow.MAX_DEPTH;
    }

    final boolean affect(ActorLink target,Object source,ActorCall.Method method,double x,double y,double z,
                         ActorDamage damage,ActorCall.Payload payload) {
        return actorReply(target,source,method,x,y,z,damage,payload).result();
    }

    final ActorCall.Reply actorReply(ActorLink target,Object source,ActorCall.Method method,double x,double y,double z,
                                     ActorDamage damage,ActorCall.Payload payload) {
        if (Thread.currentThread()!=server) return declineActor(Count.ACTOR_NOT_OWNER);
        if (!permitsActor(method) || !canAttack() || !target.valid() || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || method==ActorCall.Method.KILLED && actorDepth==0
                || serving && method==ActorCall.Method.PUSH) return ActorCall.Reply.DENIED;
        var receiver=target.body();
        var ref=references.get(receiver.key());
        if (ref==null || ref.nexusLink()!=target) return ActorCall.Reply.DENIED;
        Object caller=source;
        if (caller==null && (method==ActorCall.Method.PUSH || method==ActorCall.Method.KNOCKBACK
                && !(acting instanceof ActorReference))) caller=acting;
        ActorBody sender=null;
        if (caller!=null) {
            sender=caller instanceof ActorReference && method==ActorCall.Method.EFFECT_SYNC
                ? ((ActorReference)caller).nexusLink().body() : owned(caller);
            if (sender==null || sender.key().uuid().equals(receiver.key().uuid())) return ActorCall.Reply.DENIED;
        }
        if (sender==null && (method==ActorCall.Method.PUSH || method==ActorCall.Method.KILLED))
            return ActorCall.Reply.DENIED;
        boolean ownWindow=acting==null && machines==0 && blockCallbacks==0 && !serving;
        try {
            var result=direct.affect(receiver,sender,method,x,y,z,damage,payload);
            if (result.executed()) target.confirm(ref,result.state(),result.observed());
            return result;
        } finally { if (ownWindow) releaseWindow(); }
    }

    private static ActorCall.Reply declineActor(Count reason) {
        reason.hit();
        return ActorCall.Reply.DENIED;
    }

    @Override public final ActorCall.Reply perform(ActorCall call,boolean child) {
        if (!permitsActor(call.method())) return declineActor(Count.ACTOR_FILTERED);
        if (!ready() || raw!=0 || !referencesLive() || call.layout()!=view.layout()
                || (!child ? (serving || acting!=null) : actorDepth>=com.nobodiiiii.nexus.runtime.DirectionWindow.MAX_DEPTH)
                || call.source()!=null && !call.ownerSource() && !actors.accepts(call.source().key()))
            return declineActor(Count.ACTOR_STALE);
        var key=call.receiver().key();
        Object receiver;
        ActorLink boundCompanion=null;
        Object boundResident=null;
        if (call.companion()) {
            if (!actors.accepts(key) || call.receiver().companion()==0) return declineActor(Count.ACTOR_STALE);
            if (child) {
                var current=references.get(key);
                if (current==null || !current.nexusLink().boundTo(current)
                        || current.nexusLink().body().companion()!=call.receiver().companion())
                    return declineActor(Count.ACTOR_EFFECT_STALE);
            }
            ActorReference ref=argument(call.receiver(),call.callerTick());
            if (ref==null) return declineActor(Count.ACTOR_STALE);
            receiver=ref;
            if (call.receiver().has(ActorBody.PLAYER)) {
                boundResident=residentObserver(key);
                if (boundResident!=null) boundCompanion=ref.nexusLink();
            }
        } else {
            receiver=actors.owner(key);
            if (receiver==null || nativeActor(key.id())!=receiver) return declineActor(Count.ACTOR_NOT_OWNER);
            ActorBody now=owned(receiver);
            boolean read=call.method()==ActorCall.Method.EFFECT_HAS || call.method()==ActorCall.Method.EFFECT_GET;
            if (now==null || !key.equals(now.key()) || !read && (now.has(ActorBody.SPECTATOR)
                    || call.method()!=ActorCall.Method.KILLED && call.method()!=ActorCall.Method.ATTRIBUTE_MOD
                        && now.has(ActorBody.DEAD)))
                return declineActor(Count.ACTOR_FILTERED);
            // The receiver's native push method applies noPhysics/noClip itself.
            // Its overrides can still have observable behavior before or after super.
        }
        Object previousActing=acting;
        var previousMethod=activeMethod;
        boolean previousServing=serving;
        int previousDepth=actorDepth;
        long previousTick=argumentTick;
        ActorLink previousCompanion=companionPlayer;
        Object previousResident=companionResident;
        if (child) {
            serving=true;
            actorDepth=previousDepth+1;
            depth++;
        } else {
            nativeScope(true);
            actorDepth=1;
        }
        acting=receiver;
        activeMethod=call.method();
        argumentTick=call.callerTick();
        companionPlayer=boundCompanion;
        companionResident=boundResident;
        try {
            Boolean result;
            boolean missingEffect=false;
            ActorCall.Payload effect=null;
            if (call.method()==ActorCall.Method.EFFECT_GET || call.method()==ActorCall.Method.EFFECT_UPDATE) {
                var id=call.payload().primary();
                var slot=new EffectSlot(key,id);
                var binding=effectBindings.get(slot);
                if (call.method()==ActorCall.Method.EFFECT_UPDATE && (binding==null || binding.instance().get()==null
                        || !binding.generation().equals(call.payload().secondary())))
                    return declineActor(Count.ACTOR_EFFECT_STALE);
                var instance=activeEffect(receiver,id);
                boolean same=instance!=null && binding!=null && binding.instance().get()==instance;
                if (call.method()==ActorCall.Method.EFFECT_UPDATE) {
                    if (!same) return declineActor(Count.ACTOR_EFFECT_STALE);
                    result=updateEffect(instance,call.payload());
                } else {
                    Count.ACTOR_EFFECT_READ.hit();
                    result=instance!=null;
                    if (instance==null) effectBindings.remove(slot);
                    else if (!same) {
                        binding=new EffectBinding(new java.lang.ref.WeakReference<>(instance),Long.toString(++effectGeneration));
                        effectBindings.put(slot,binding);
                    }
                }
                if (instance!=null) effect=describeEffect(instance,id,binding.generation());
            } else if (call.method()==ActorCall.Method.EFFECT_SYNC && call.payload()!=null && call.payload().primary().isEmpty()) {
                boolean attach=(call.payload().flags()&1)!=0;
                markRemoteAttachment(receiver,owned(receiver),attach);
                result=attach;
            } else {
                // A registered effect can still be absent from the destination's native save format.
                // Use the immutable handoff projection, never a later query of a ticking effect.
                boolean probe=call.method()==ActorCall.Method.EFFECT_SYNC && (call.payload().flags()&ActorCall.EFFECT_PROBE)!=0;
                result=probe && receiver==arrivalPlayer && unrepresented.contains(call.payload().primary())
                    ? null : invokeActor(receiver,call);
                if (result==null && call.method()==ActorCall.Method.EFFECT_SYNC && call.payload()!=null) {
                    missingEffect=true;
                    if ((call.payload().flags()&(1|ActorCall.EFFECT_PROBE))!=0) markRemoteAttachment(receiver,owned(receiver),true);
                    result=Boolean.FALSE;
                }
            }
            if (result==null) return declineActor(Count.ACTOR_UNAVAILABLE);
            if (call.companion()) {
                var link=((ActorReference)receiver).nexusLink();
                if (call.method()==ActorCall.Method.EFFECT_END) link.terminated();
                else link.checkpoint(false);
            }
            Count.ACTOR_INVOKED.hit();
            ActorBody after=call.companion() ? call.receiver()
                : nativeActor(key.id())==receiver ? owned(receiver) : null;
            return new ActorCall.Reply(call.operation(),result,actors.localTick(),
                after!=null && key.equals(after.key()) ? after : null,missingEffect,effect);
        } finally {
            acting=previousActing;
            activeMethod=previousMethod;
            actorDepth=previousDepth;
            argumentTick=previousTick;
            companionPlayer=previousCompanion;
            companionResident=previousResident;
            if (child) {
                depth--;
                serving=previousServing;
            } else {
                nativeScope(false);
            }
        }
    }

    private void releaseActors() {
        movementActors=null;
        releasePlayerIndex();
        for (var value:references.values()) value.nexusLink().invalidate();
        references.clear();
        for (var player:new ArrayList<>(transientModifiers.keySet())) clearModifiers(player);
        remoteAttached.clear();
        effectBindings.clear();
        actors.clear();
    }

    private void refreshReferences() {
        if (!actors.current(view.layout())) return;
        for (var iterator=references.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();
            var body=actors.lookup(entry.getKey());
            var ref=entry.getValue();
            if (body==null || !ref.nexusLink().valid()) {
                ref.nexusLink().invalidate();
                iterator.remove();
            } else {
                var link=ref.nexusLink();
                link.refresh(ref,body);
                link.checkpoint(false);
            }
        }
    }

    // Keep frozen residents out of native predicates even when the remote
    // directory is between layouts or the peer currently owns the call stack.
    static ZoneWorld searching(Object level) {
        var world=of(level);
        return world!=null && (world.acting!=null || world.machines!=0 || world.blockCallbacks!=0)
            && world.raw==0 && world.view.bounds().isBlockBox() ? world : null;
    }

    static ZoneWorld querying(Object level) {
        var world=searching(level);
        // An empty peer directory still needs the local observer removed from native candidates.
        return world!=null && !world.serving
            && world.referencesLive() && (world.actors.count()!=0 || WorldAccess.zoneObserver()) ? world : null;
    }

    final Object beginActor(Object current) {
        Object prior=acting;
        acting=current;
        return prior;
    }

    final void endActor(Object prior) {
        acting=prior;
        if (prior==null && machines==0 && blockCallbacks==0 && !serving && direct!=null) releaseWindow();
    }

    /** Iterate the loaded native population, without asking either endpoint to load a chunk. */
    abstract void population();

    /**
     * A placement can commit while the server is waiting between ticks. Publish the same
     * ownership snapshot to readers before any native callbacks can run on the new layout.
     * Only the local view changes here. Terrain traffic still runs at the end of the tick.
     */
    public static void layoutChanged(Object level, boolean special, BlockBoxManifest manifest) {
        var current = of(level);
        if (current == null || current.view.special() != special || !current.view.bounds().isBlockBox()
            || manifest.layoutRevision() <= current.view.layout()
            || !ZoneProtocol.scope(manifest.zoneId()).equals(current.scope!=null ? current.scope : current.link.scope())) return;
        current.view.relayout(manifest.bounds(), manifest.layoutRevision());
        current.updatePreviewGate();
        current.refreshPlayerTerrain();
    }

    /** A disconnected native mount still owns its cells. Parked storage is never a fallback. */
    static void unavailable(Object level,String scope,ZoneBounds shape,boolean special,long layout,String peerVersion,
                            Supplier<? extends ZoneWorld> create) {
        var state = active;
        if (state==null || state.level!=level || state.link!=null || !scope.equals(state.scope)
            || state.view.special()!=special) {
            if (state!=null) detach(state.level);
            state = create.get();
            state.scope = scope;
            GameVersion.require(peerVersion);
            state.view = new TerrainView(state,special,shape,layout,GameVersion.height(peerVersion));
            state.attach();
        } else if (state.view.layout()!=layout) state.view.relayout(shape,layout);
        state.residency();
    }

    private void attach() {
        if (Features.PORTS) devices.onInvalidated(view::portChanged);
        columns.attach(() -> active = this);
    }

    static void tick(Object level, String scope, ZoneBounds shape, boolean special, long layout, String peerVersion,
                     Supplier<? extends ZoneWorld> create) {
        var link = ZoneLocalSession.environmentLink();
        if (link == null || !link.open() || !link.scope().equals(scope) || !ZoneLocalSession.live()
            || WorldAccess.closing()) {
            unavailable(level,scope,shape,special,layout,peerVersion,create);
            return;
        }
        try {
            var current = active;
            if (current == null || current.link != link || current.level != level || current.view.special() != special) {
                if (current != null) {
                    current.replaceCollisionTickets(Map.of());
                    if (current.view != null) current.view.clearOptics();
                    current.disconnectCapabilities();
                    current.releaseActors();
                    current.resetPorts();
                }
                current = create.get();
                current.link = link;
                current.scope = scope;
                GameVersion.require(peerVersion);
                current.view = new TerrainView(current,special,shape,layout,GameVersion.height(peerVersion));
                current.forwardRegionTickets=shape.isBlockBox()
                    && GameVersion.terrainPair(peerVersion,ZoneLocalSession.platform().version());
                current.attach();
            } else if (current.view.layout() != layout) current.view.relayout(shape,layout);
            if (shape.isBlockBox() || current.resources()!=null) current.connectCapabilities(peerVersion);
            long started=TerrainMetrics.start();
            try { current.advance(); }
            finally { TerrainMetrics.finish("zoneAdvance",started); }
        } catch (IOException | RuntimeException | LinkageError failure) {
            unavailable(level,scope,shape,special,layout,peerVersion,create);
            link.close();
            ZoneLocalSession.platform().bridge().diagnostics.put("terrainError",failure.toString());
        }
    }

    final void residency() {
        var events = columns.drain();
        if (events!=null) for (var pair : events.entrySet()) {
            var key = pair.getKey();
            var value = pair.getValue();
            var chunk = value == null ? null : value.chunk().get();
            sections.remove(key);
            devices.unload(key.x,key.z);
            if (chunk==null) {
                unloadPorts(key.x,key.z);
                view.unload(key.x,key.z);
            } else {
                bindSections(key,chunk,value.first(),value.end());
                reconcileChunkLight(chunk);
                if (online()) view.loaded(key.x,key.z,value.first(),value.end());
            }
        }
    }

    private void advance() throws IOException {
        if (depth != 0 || machines != 0 || raw != 0) throw new IllegalStateException("Unclosed world query scope");
        residency();
        // If the directory is stale, a ray or move would fail unconditionally
        // here. Drain the normal incoming batch before taking it at the next
        // safe point below. Keep both the original deadline and request.
        safePoint(true);
        bodies.clear();
        boolean sampleSpaces = Features.SPACE && view.presenceDue();
        sampledSpaces.clear();
        outside.clear();
        actors.begin(view.layout());
        sampledPlayer=movementOnly=null;
        population();
        viewer=sampledPlayer;
        mobilePlayer=sampledPlayer!=null ? sampledPlayer : movementOnly;
        actors.finish();
        if (forwardRegionTickets) {
            nativeTickets.clear();
            collectRegionTickets(nativeTickets);
            view.regionTickets(nativeTickets);
        }
        if (forwardRegionTickets && view.special()) {
            var owner=ZoneLocalSession.activeBoxOwner();
            var watches=columns.watched(owner==null ? null : watchingPlayer(owner.epoch()));
            if (watches!=lastWatches || watchLayout!=view.layout()) {
                view.playerColumns(watches);
                lastWatches=watches;
                watchLayout=view.layout();
            }
        }
        remoteAttached.entrySet().removeIf(entry -> actors.owner(entry.getValue())!=entry.getKey());
        if (!effectBindings.isEmpty()) effectBindings.entrySet().removeIf(entry ->
            actors.owner(entry.getKey().actor())==null || entry.getValue().instance().get()==null);
        invalidCount=0;
        for (var section : lighting) {
            lighting.remove(section);
            view.lighting(section);
        }
        // Publication reads the local storage backing this side's ownership
        // mask. It must not ask the peer for a value to publish back to it.
        raw++;
        // With entity queries off this sends only the directory heartbeat. Its layout
        // and freshness still authorize the identities used by rays and motion requests.
        try { view.tick(link::poll,link::send,bodies,actors); }
        finally { raw--; }
        // Native loading can run block callbacks. Leave the raw publication scope first.
        replaceCollisionTickets(view.peerCollisionTickets());
        updatePreviewGate();
        if (portWindowReleased) {
            portWindowReleased=false;
            if (Features.PORTS) refreshPorts();
        }
        if (Features.ENTITY_QUERY) {
            refreshReferences();
            resumeObserverEffects();
        }
        subscribed = view.subscriptions() != 0;
        safePoint();
        boolean peerChanged = peer != view.peerBodies();
        if (peerChanged) {
            peer = view.peerBodies();
            if (Features.SPACE) {
                var spaces=new ArrayList<Presence>();
                for (var body:peer) if (body.actor()==Presence.SPACE && !body.pickable()) spaces.add(body);
                if (!moving.isEmpty() && spaces.isEmpty()) resetContacts();
                moving=moving.update(spaces);
            }
        }
        updateRenderBounds(sampleSpaces,peerChanged);
        if (!outside.equals(nativeActors)) nativeActors = Set.copyOf(outside);
        if (++report == 40) {
            report = 0;
            var log = ZoneLocalSession.platform().bridge().diagnostics;
            log.remove("terrainError");
            if (Features.DETAILS) {
                log.put("entityDirectory",actors.stats());
                log.put("terrainView", view.stats() + ",roaming=" + outside.size() + ",peer=" + peer.size());
                if (movementGap!=null) log.put("lastMovementGap",movementGap);
                else log.remove("lastMovementGap");
            }
            var currentLane = lane;
            if (currentLane!=null && currentLane.open()) log.put("capabilityTransport",currentLane.transport());
            else log.remove("capabilityTransport");
            if (direct!=null) direct.report(log);
            else for (String key:List.of("windowTiming","portPending","portUncertain","actorPending","actorUncertain"))
                log.remove(key);
        }
    }

    final void body(int id, boolean pickable, double x, double y, double z, double x0, double y0, double z0, double x1, double y1, double z1) {
        if (!(Math.abs(x) < 30000000 && Math.abs(z) < 30000000 && Math.abs(y) < 30000000)) return;
        view.prefetch((int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z));
        if (view.bounds().contains(x,y,z) == view.special()) return;
        outside.add(id);
        if (bodies.size() < 4096) {
            var member=actors.publishedBody(id);
            try { bodies.add(new Presence(id,x0,y0,z0,x1,y1,z1,member==null ? pickable : member.has(ActorBody.PICK))); }
            catch (IllegalArgumentException invalid) { /* A malformed modded AABB is not an aim target. */ }
        }
    }

    /** Broad phase only. The owner solves actual contacts against its native moving spaces. */
    final void renderSpace(double x0,double y0,double z0,double x1,double y1,double z1) {
        if (bodies.size() >= 4096) { Count.SPACE_BOUNDS_REJECTED.hit(); return; }
        try {
            // Round the broad phase outwards. Sub-grid pose noise must neither
            // republish a stationary space nor shrink the actual query envelope.
            if (x1-x0<1023 && y1-y0<1023 && z1-z0<1023 && x1>=x0 && y1>=y0 && z1>=z0
                    && x0>=-30000999 && y0>=-30000999 && z0>=-30000999
                    && x1<=30000999 && y1<=30000999 && z1<=30000999) {
                x0=lower(x0); y0=lower(y0); z0=lower(z0);
                x1=upper(x1); y1=upper(y1); z1=upper(z1);
            }
            var space=new Presence(Presence.SPACE,x0,y0,z0,x1,y1,z1,false);
            bodies.add(space);
            sampledSpaces.add(space);
            Count.SPACE_BOUNDS_SAMPLED.hit();
        } catch (IllegalArgumentException invalid) {
            Count.SPACE_BOUNDS_REJECTED.hit();
        }
    }

    private static double lower(double x) { return (Math.rint(x*4096)-.5)/4096; }
    private static double upper(double x) { return (Math.rint(x*4096)+.5)/4096; }

    static boolean hasRoaming() {
        var state = active;
        return state != null && !state.nativeActors.isEmpty() && state.online();
    }

    static boolean roaming(int id) {
        var state = active;
        return state != null && state.online() && state.nativeActors.contains(id);
    }

    private boolean sharedSpace() {
        if (!view.bounds().isBlockBox()) return false;
        var site=resources();
        if (site!=null && site.movingCells()) return true;
        for (var part:view.bounds().terrain().parts()) if (part.plotId()!=null) return true;
        return false;
    }

    // The spatial host can need the peer's pixels at a local body's physical
    // position. Keep its bounds between samples, separate from peer physics and aim.
    private void updateRenderBounds(boolean sampled,boolean changed) {
        if (sampled && (!sampledSpaces.isEmpty() || !localSpaces.isEmpty())) {
            if (!sharedSpace()) sampledSpaces.clear();
            if (!sampledSpaces.equals(localSpaces)) {
                localSpaces=List.copyOf(sampledSpaces);
                changed=true;
            }
        }
        if (!changed) return;
        if (localSpaces.isEmpty()) projected=Presence.group(peer);
        else if (peer.isEmpty()) projected=Presence.group(localSpaces);
        else {
            var visible=new ArrayList<>(peer);
            visible.addAll(localSpaces);
            projected=Presence.group(List.copyOf(visible));
        }
    }

    static List<Presence> renderBounds() {
        var state = active;
        return state != null && state.online() ? state.projected : List.of();
    }

    private static List<Presence> visible() {
        var state = active;
        return state != null && state.online() ? state.peer : List.of();
    }

    static Integer aim(Point eye, Point look, double reach) {
        return Features.ENTITY ? Presence.aim(visible(),eye,look,reach) : null;
    }

    static ZoneWorld of(Object world) {
        var state = active;
        return state != null && state.level == world && state.server == Thread.currentThread() ? state : null;
    }

    // Only the getter inside the native write is a storage read. The client
    // shares its level with mesh workers, which must keep their normal views.
    private static final ThreadLocal<Object> CLIENT_STORAGE = new ThreadLocal<>();

    static boolean readingClientStorage(Object level) { return CLIENT_STORAGE.get()==level; }

    static Object enterClientStorage(Object level) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.CLIENT_STORAGE.entered();
        var previous=CLIENT_STORAGE.get();
        CLIENT_STORAGE.set(level);
        return previous;
    }

    static void exitClientStorage(Object previous) {
        CLIENT_STORAGE.set(previous);
    }

    static <T> T clientStorage(Object level, Supplier<T> read) {
        var previous=enterClientStorage(level);
        try { return read.get(); }
        finally { exitClientStorage(previous); }
    }

    static void changed(Object world, int x, int y, int z) {
        var state = of(world);
        if (state != null) {
            state.refreshSection(x>>4,y>>4,z>>4);
            if (portPosition(x,y,z)) state.devices.revoke(ZoneCells.pack(x,y,z));
            state.view.changed(x,y,z);
        }
    }

    /** Classic storage can allocate an empty section on its first write, after chunk load.
     * Look only at the resident array and retire the previous palette identity immediately. */
    private void refreshSection(int cx,int sy,int cz) {
        var entry = columns.section(cx, sy, cz);
        if (entry == null) return;
        var chunk = entry.chunk().get();
        if (chunk != null && sections.refresh(entry.key(), chunk, sy)) {
            devices.unload(cx,sy,cz);
            if (online()) view.loaded(cx,cz,sy,sy+1);
        }
    }

    public static com.nobodiiiii.nexus.terrain.OpticalSnapshot opticalSnapshot(Object level) {
        var state = active;
        return state != null && state.level == level && state.view != null ? state.view.opticalSnapshot() : null;
    }

    static void opticsDirty(Object world, int x, int y, int z) {
        var state = of(world);
        if (state != null && state.view != null) state.view.opticsDirty(x, y, z);
    }

    static void tileChanged(Object world, int x, int y, int z) {
        var state = of(world);
        if (state != null) {
            if (state.view != null) state.view.opticsDirty(x, y, z);
            if (state.subscribed) state.view.tileChanged(x,y,z);
        }
    }

    @Override public final void providerChanged(int x,int y,int z) {
        providerRevoked(ZoneCells.pack(x,y,z),Long.MAX_VALUE);
    }
    @Override public final void providerRevoked(long pos,long through) {
        if (!remotePort(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos))) return;
        var service = resources();
        if (service != null) service.forget(pos);
        retirePort(pos,through);
    }

    @Override public final void invalidated(Section key) {
        if (invalidCount==invalidated.length) invalidated=Arrays.copyOf(invalidated,invalidCount*2);
        invalidated[invalidCount++]=ZoneCells.pack(key.x(),key.y(),key.z());
        sortedInvalidations=false;
    }
    final boolean changedTerrain() { return invalidCount!=0; }
    final boolean touchesPath(int x,int y,int z) {
        if (invalidCount==0 || y<ZoneBounds.MIN_BOX_Y || y>ZoneBounds.MAX_BOX_Y
                || x< -ChunkKey.LIMIT*16 || x>=ChunkKey.LIMIT*16 || z< -ChunkKey.LIMIT*16 || z>=ChunkKey.LIMIT*16) return false;
        if (!sortedInvalidations) {
            Arrays.sort(invalidated,0,invalidCount);
            sortedInvalidations=true;
        }
        return changedSection(x>>4,y>>4,z>>4) || (y&15)==0 && changedSection(x>>4,(y-1)>>4,z>>4);
    }
    private boolean changedSection(int x,int y,int z) {
        long key=ZoneCells.pack(x,y,z);
        return key>=invalidated[0] && key<=invalidated[invalidCount-1]
            && Arrays.binarySearch(invalidated,0,invalidCount,key)>=0;
    }

    static void deferPath(java.lang.reflect.Field field,Object navigation) {
        if (field==null) return;
        try { field.setBoolean(navigation,true); }
        catch (IllegalAccessException | RuntimeException unavailable) {
            com.nobodiiiii.nexus.bridge.NativeField.warn("navigation refresh",unavailable);
        }
    }

    /** Only the coordinate crosses from an asynchronous light worker. Never read a world or
     * the mutable subscription table on that thread. Legacy light writes are already synchronous. */
    static void relit(Object world, int sx, int sy, int sz) {
        var state = active;
        if (state == null || state.level != world || !state.subscribed) return;
        if (state.server == Thread.currentThread()) state.view.lighting(new Section(sx,sy,sz));
        else if (state.lighting.size() < 4096) state.lighting.add(new Section(sx,sy,sz));
    }

    private static ResidentColumns activeColumns() {
        var state = active;
        return state == null ? null : state.columns;
    }

    static void loaded(Object world,Object chunk,int x,int z,int first,int end) {
        ResidentColumns.loaded(world, chunk, x, z, first, end, ZoneWorld::activeColumns);
    }

    final Object resident(Section key) {
        return columns.resident(key);
    }

    static void unload(Object world,Object chunk,int x,int z) {
        ResidentColumns.unload(world, chunk, x, z, ZoneWorld::activeColumns);
    }

    static void detach(Object world) {
        var state = active;
        if (state != null && state.level == world) {
            active = null;
            state.replaceCollisionTickets(Map.of());
            if (state.view != null) state.view.clearOptics();
            state.disconnectCapabilities();
            state.releaseActors();
            state.resetPorts();
            // Rejoining the same layout must not replay presence or interests from the previous view.
            if (state.link!=null) state.link.close();
        }
    }

    /** No ThreadLocal or per-query allocation on native reads. try/finally scopes are nestable. */
    static ZoneWorld enter(Object world) {
        var state = of(world);
        if (state != null) {
            if (state.depth==0 && state.columns.pending()) state.residency();
            state.depth++;
        }
        return state;
    }

    public static com.nobodiiiii.nexus.box.SpaceCellViews spaceViews(Object level) {
        if (!Features.SPACE) return null;
        var state=of(level);
        var lane=state==null ? null : state.lane;
        return lane!=null && lane.open() ? lane.cells() : null;
    }

    static ZoneWorld enterCollisionScan(Object access) {
        var state=enter(access);
        if (state!=null) state.collisionScans++;
        return state;
    }

    // Bracket only the native client collision iterator. A pending page
    // must never become a solid block for a renderer, ray or material read.
    static ZoneWorld enterClientScan() {
        var state=active;
        if (state==null || state.playerTerrain==null) return null;
        state.clientScans++;
        return state;
    }

    static boolean clientScanning() {
        var state=active;
        return state!=null && state.clientScans>0;
    }

    static void exitCollisionScan(ZoneWorld state) {
        if (state!=null && state.server!=Thread.currentThread()) {
            state.clientScans--;
            return;
        }
        if (state!=null) state.collisionScans--;
        exit(state);
    }

    final boolean synchronousRead() {
        // A fallback read borrows the direction but doesn't turn an actor or
        // random tick into a synchronous block update. Writes do, until release.
        return blockCallbacks>randomCallbacks || machines>0 || lane!=null && lane.window().writes()!=0;
    }

    final boolean synchronousRead(int x,int y,int z) {
        return synchronousRead() || view.awaitingWrite(x,y,z);
    }

    /** An isolated observation has no outer native callback to retain a grant. */
    final boolean isolatedRead() {
        return blockCallbacks==0 && machines==0 && acting==null && direct.blockWindow()==0;
    }

    static void exit(ZoneWorld state) {
        if (state != null && --state.depth < 0) throw new IllegalStateException("Unbalanced terrain query");
    }

    /**
     * Cached pages do not confer permission to extract a material. Native block calls
     * validate individual addresses with the owner while holding the direction window.
     */
    final boolean projectionOnly() { return machines != 0 || serving; }

    static ZoneWorld beginServerTask() {
        var state=active;
        // This is the outer executor boundary, before any native code in the task.
        // Motion has its own queue and does not post a direction-window offer.
        if (state!=null && state.blockCallbacks==0 && state.machines==0) {
            var lane=state.lane;
            if (state.pending.get()!=null || lane!=null && lane.motion().pending()) safePoint();
        }
        return beginBlockCallback(null);
    }

    /** A task or block event bounds the lease. It does not open the direction window. */
    static ZoneWorld beginBlockCallback(Object level) {
        var state=active;
        if (state==null || state.server!=Thread.currentThread() || level!=null && state.level!=level
                || state.serving || state.raw!=0 || state.direct==null || !state.direct.blocks()) return null;
        state.blockCallbacks++;
        return state;
    }

    public static ZoneBoxLink projectionLink() { return ZoneLocalSession.boxLink(); }

    /** Deliver after the projection marker, outside the provider's raw-storage
     * scope. Neighbour logic can read the opposite side and cause further edits. */
    public static boolean neighborCallbacks(Object level,boolean saving,Runnable invoke) {
        var activeView=of(level);
        if (activeView!=null && (activeView.serving || activeView.raw!=0 || activeView.depth!=0
                || activeView.acting!=null || activeView.blockCallbacks!=0)) return false;
        safePoint();
        var view=enter(level);
        var callback=beginBlockCallback(level);
        try {
            if (!saving && (callback==null || !callback.direct.beginBlockReads())) {
                Count.BLOCK_NEIGHBOR_DEFERRED.hit();
                return false;
            }
            invoke.run();
            return true;
        }
        finally {
            exit(view);
            if (callback!=null) callback.endBlockCallback();
            safePoint();
        }
    }

    final void endBlockCallback() {
        if (--blockCallbacks==0 && machines==0 && acting==null && !serving && direct!=null) releaseWindow();
    }

    static ZoneWorld blockCaller() {
        var state=active;
        if (state==null || state.server!=Thread.currentThread() || state.raw!=0 || state.serving
                || state.collisionScans!=0 || state.collisionPages!=null || state.direct==null || !state.direct.blocks()) return null;
        return state;
    }

    /** A call outside a longer native callback releases its own direction window. */
    final void endBlockCall() {
        if (raw==0 && machines==0 && blockCallbacks==0 && acting==null && !serving && direct!=null) releaseWindow();
    }

    final CapabilitySession blockSession() { return direct; }

    final CapabilitySession blockSession(BlockExchange<?,?> blocks) {
        if (exchange!=blocks) {
            if (exchange!=null) exchange.bind(null,null);
            exchange=blocks;
            blocks.bind(lane.window(),peerHeight);
        }
        return direct;
    }

    private void releaseWindow() {
        if (exchange!=null) exchange.endCallback();
        direct.exit();
    }

    static ZoneWorld beginRandom(Object world) {
        var state=beginBlockCallback(world);
        if (state!=null) state.randomCallbacks++;
        return state;
    }

    final void endRandom() {
        randomCallbacks--;
        endBlockCallback();
        if (blockCallbacks==0) safePoint();
    }

    /** A cell grant runs at the other server's outer safe point. Its thread
     * cannot answer that request while it is serving our completed pick reads. */
    static void beforeCellReservation() {
        var state=blockCaller();
        if (state!=null && state.machines==0 && state.acting==null && state.direct.blockWindow()!=0)
            state.releaseWindow();
    }

    /** Bound raw sections bypass LevelChunk. Recheck native reservations and edit fences. */
    boolean permitsLocalWrite(int x,int y,int z) { return true; }

    /** Temporary native addresses that are not yet reflected in a pinned page. */
    java.util.function.LongPredicate pendingWrites() { return null; }

    /** Scope one native update, including nested reads, simulation and execution. */
    static ZoneWorld enterMachine(Object world) {
        var state = enter(world);
        if (state != null) state.machines++;
        return state;
    }

    public static void exitMachine(ZoneWorld state) {
        if (state==null) return;
        try {
            if (--state.machines==0 && state.blockCallbacks==0 && state.acting==null && state.direct!=null && !state.serving) state.releaseWindow();
        } finally { exit(state); }
        if (state.depth==0) safePoint();
    }

    public static boolean machineTick(Object world) {
        var state = of(world);
        return state != null && state.machines > 0;
    }

    static ZoneWorld reading() {
        var state = active;
        return state != null && state.server == Thread.currentThread() && state.depth != 0 && state.raw==0 ? state : null;
    }

    // Unlike a projected read, an edit of a bound section can originate outside a
    // ticking callback. Never consult this server's identity map on a worker thread.
    static SectionBindings.Binding storageWrite(Object storage) {
        var state = active;
        if (state == null || state.server != Thread.currentThread()) return null;
        if (state.depth == 0 && !state.view.bounds().isBlockBox()) return null;
        return state.sections.find(storage);
    }

    /** Path caches can be constructed for another dimension during the same server callback.
     * Their world field is private/protected and has different names in the runtime mappings. */
    final boolean sameRegion(Object region, Class<?> type, Class<?> worldType) {
        if (!type.isInstance(region)) return false;
        try {
            if (!checkedRegion) {
                checkedRegion = true;
                java.lang.reflect.Field match = null;
                for (var field : type.getDeclaredFields()) {
                    if (field.getType() != worldType || java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                    if (match != null) return false;
                    match = field;
                }
                if (match == null) return false;
                match.setAccessible(true);
                regionWorld = match;
            }
            return regionWorld != null && regionWorld.get(region) == level;
        } catch (IllegalAccessException | RuntimeException unavailable) {
            regionWorld = null;
            return false;
        }
    }

    /** Only lend the completed batch while the engine reads its colliders. Neighbour
     * lookups cannot subscribe to unrelated chunks or mix in a newer detail revision. */
    final void readCollisions(Map<Section,TerrainSection> pages, Runnable read) {
        if (depth!=0 || raw!=0 || of(level)!=this) throw new IllegalStateException("Invalid collision scope");
        enter(level);
        collisionPages=pages;
        try { read.run(); }
        finally {
            collisionPages=null;
            collisionKey=null;
            collisionPage=null;
            exit(this);
        }
    }

    final TerrainSection pin(Section key) {
        return collisionPages==null ? view.section(key) : collisionPages.get(key);
    }

    final boolean readingCollisions() { return collisionPages!=null; }

    final TerrainCell query(int x, int y, int z) {
        if (collisionPages==null) return view.read(x,y,z);
        var key=collisionKey;
        if (key==null || key.x()!=x>>4 || key.y()!=y>>4 || key.z()!=z>>4) {
            collisionKey=new Section(x>>4,y>>4,z>>4);
            collisionPage=collisionPages.get(collisionKey);
        }
        var page=collisionPage;
        return page==null ? null : page.get(com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(x,y,z));
    }
}
