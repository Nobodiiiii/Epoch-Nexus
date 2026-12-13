package com.nobodiiiii.nexus.box;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxCapabilityBridge.Port;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Two native processes share small transfer commands and receipts through the box directory. */
final class BlockBoxCapabilityLink implements AutoCloseable {
    private volatile BlockBoxManifest manifest;
    void geometry(BlockBoxManifest next) { manifest = next; }
    private final Path directory;
    private final boolean special;
    private final Function<Endpoint, Port> local;
    private final ExecutorService sender = worker("Epoch Nexus box command");
    private final ExecutorService receiver = worker("Epoch Nexus box receipt");
    private final AtomicBoolean polling = new AtomicBoolean();
    private UUID replied;

    BlockBoxCapabilityLink(Path mainWorld, BlockBoxManifest manifest, boolean special, Function<Endpoint, Port> local) {
        this.manifest = manifest;
        this.special = special;
        this.local = local;
        directory = manifest.directory(mainWorld);
    }

    Port port(Endpoint endpoint) {
        if (local(endpoint)) return local.apply(endpoint);
        return new Port() {
            @Override public CompletableFuture<Observation> observe(Transfer transfer) {
                return request(endpoint, transfer, null, null).thenApply(result -> {
                    if (!result.get("reachable").getAsBoolean()) return Observation.unavailable();
                    var receipt = readReceipt(result);
                    return receipt == null ? Observation.absent() : Observation.confirmed(receipt);
                });
            }
            @Override public CompletableFuture<Receipt> execute(Transfer transfer, Next action, Receipt proof) {
                return request(endpoint, transfer, action, proof).thenApply(BlockBoxCapabilityLink::readReceipt);
            }
        };
    }

    private CompletableFuture<JsonObject> request(Endpoint endpoint, Transfer transfer, Next action, Receipt proof) {
        return CompletableFuture.supplyAsync(() -> {
            var id = UUID.randomUUID();
            var message = AtomicFiles.objectOf("request", id, "at", System.currentTimeMillis(), "endpoint", endpoint.json(),
                "transfer", transfer.json(), "action", action, "receipt", proof == null ? JsonNull.INSTANCE : proof.json());
            try {
                AtomicFiles.atomicJson(mailbox(special, "request"), message);
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(700);
                while (System.nanoTime() < end) {
                    var answer = read(mailbox(special, "reply"));
                    if (answer != null && id.equals(BoxJson.uuid(answer.get("request")))) return answer;
                    Thread.sleep(12);
                }
                throw new IOException("对侧边界转运响应超时");
            } catch (IOException | InterruptedException unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new CompletionException(unavailable);
            }
        }, sender);
    }

    void tick(long gameTime) {
        if ((gameTime & 3) != 0 || !polling.compareAndSet(false, true)) return;
        receiver.execute(() -> {
            try { poll(); }
            finally { polling.set(false); }
        });
    }

    private void poll() {
        try {
            var incoming = read(mailbox(!special, "request"));
            if (incoming == null || System.currentTimeMillis() - BoxJson.number(incoming.get("at")) > 5000) return;
            UUID id = BoxJson.uuid(incoming.get("request"));
            if (id.equals(replied)) return;
            var transfer = Transfer.read(incoming.getAsJsonObject("transfer"));
            transfer.validateFor(manifest);
            var endpoint = Endpoint.read(incoming.getAsJsonObject("endpoint"));
            if (!local(endpoint) || !transfer.source().equals(endpoint) && !transfer.target().equals(endpoint)) return;
            // AtomicFiles omits null fields. Observations carry no action, and an endpoint
            // with no durable receipt must still reply so the ledger can decide the next step.
            var requested = incoming.get("action");
            var action = requested == null || requested.isJsonNull() ? null : Next.valueOf(BoxJson.string(requested));
            var port = local.apply(endpoint);
            Observation result = Observation.unavailable();
            if (port != null) {
                if (action == null) result = port.observe(transfer).get(400, TimeUnit.MILLISECONDS);
                else {
                    if (action == Next.DONE || action == Next.WAIT) return;
                    var receipt = port.execute(transfer, action, readReceipt(incoming)).get(400, TimeUnit.MILLISECONDS);
                    result = receipt == null ? Observation.absent() : Observation.confirmed(receipt);
                }
            }
            var answer = AtomicFiles.objectOf("request", id, "reachable", result.reachable(),
                "receipt", result.receipt() == null ? JsonNull.INSTANCE : result.receipt().json());
            AtomicFiles.atomicJson(mailbox(!special, "reply"), answer);
            replied = id;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unavailable) {
            // The coordinator retries with the same transfer ID and observes the durable endpoint receipt.
        }
    }

    private boolean local(Endpoint endpoint) {
        return endpoint.instanceId().equals(special ? manifest.targetInstanceId() : manifest.mainInstanceId());
    }

    private Path mailbox(boolean fromPeer, String kind) {
        return directory.resolve("cap-" + (fromPeer ? "peer-" : "main-") + kind + ".json");
    }

    private static JsonObject read(Path path) throws IOException {
        return Files.isRegularFile(path) && Files.size(path) <= 256 * 1024 ? AtomicFiles.readObject(path) : null;
    }

    private static Receipt readReceipt(JsonObject data) {
        var receipt = data.get("receipt");
        return receipt == null || receipt.isJsonNull() ? null : Receipt.read(receipt.getAsJsonObject());
    }

    private static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override public void close() {
        sender.shutdownNow();
        receiver.shutdownNow();
    }
}
