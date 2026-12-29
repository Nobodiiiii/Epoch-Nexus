package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Inventory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One server-thread receipt links a borrowed inventory to the remaining native ground stacks. */
public final class DropPickup {
    public interface Native {
        void apply(Drop original, int remaining) throws Exception;
        void save(List<Drop> batch, boolean arriving) throws Exception;
    }

    private final Path path;
    private final Native world;
    private final boolean nativeMount;
    private JsonObject receipt;
    private ZoneInventoryLoan mountedLoan;

    public DropPickup(Path directory, boolean guest, Native world) {
        this(directory,guest,world,false);
    }

    public DropPickup(Path directory, boolean guest, Native world,boolean nativeMount) {
        this.nativeMount=nativeMount;
        path = directory.resolve(guest ? "guest-pickup.json" : "main-pickup.json");
        this.world = world;
    }

    public boolean pending() { return nativeMount ? receipt!=null : Files.exists(path); }
    private void publish(JsonObject value) throws IOException {
        if (nativeMount) receipt=value;
        else AtomicFiles.atomicJson(path,value);
    }
    private JsonObject current() throws IOException { return nativeMount ? receipt : AtomicFiles.readObject(path); }

    public ZoneInventoryLoan.Entry begin(ZoneInventoryLoan loan) throws IOException {
        if (pending()) throw new IOException("上一笔拾取尚未结算");
        var entry = loan.read();
        if (entry == null || entry.phase() != ZoneInventoryLoan.Phase.OFFERED || entry.edge() != null) return null;
        // Keep the same mount through recovery, including a lost claim acknowledgement.
        if (nativeMount && loan.mounted()) mountedLoan = loan;
        publish(loan.custody());
        var claimed = loan.claim();
        if (claimed == null && mountedLoan != null) clear();
        return claimed;
    }

    /** No world save or other game tick may run between the native touches and this write. */
    public void commit(ZoneInventoryLoan loan, Inventory inventory, List<Drop> before, List<Integer> remaining) throws Exception {
        var job = loan.custody();
        if (!job.equals(current()) || remaining.size() != before.size() || before.size() > DropLedger.LIMIT)
            throw new IOException("掉落物拾取凭据不符");
        var rows = new JsonArray();
        for (int i = 0; i < before.size(); i++) {
            var original = before.get(i);
            int left = remaining.get(i);
            if (left == original.count()) continue;
            if (left < 0 || left > original.count()) throw new IOException("掉落物数量发生异常变化");
            var row = original.json();
            row.addProperty("left", left);
            rows.add(row);
        }
        job.add("changes", rows);
        inventory.write(job);
        publish(job);
        settle(loan, job, false);
    }

    public void recover(Path authority) throws Exception {
        if (!pending()) return;
        if (!nativeMount && (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > (16L << 20)))
            throw new IOException("无效掉落物拾取记录");
        var job = current();
        var loan = mountedLoan != null ? mountedLoan : new ZoneInventoryLoan(authority, UUID.fromString(job.get("id").getAsString()),
            UUID.fromString(job.get("player").getAsString()), job.get("epoch").getAsLong());
        settle(loan, job, true);
    }

    private void settle(ZoneInventoryLoan loan, JsonObject job, boolean replay) throws Exception {
        var entry = loan.read();
        // This mount already exposed OFFERED for this ID. Only the source can
        // retire its slot, and only after RETURNED (including cancellation).
        if (entry == null && loan == mountedLoan) {
            clear();
            return;
        }
        if (entry == null) throw new IOException("找不到拾取背包");
        if (entry.phase() == ZoneInventoryLoan.Phase.CLAIMED) {
            if (!job.has("changes")) loan.returned(entry.inventory(), false);
            else {
                var result = Inventory.read(job);
                var changed = new ArrayList<Drop>();
                for (var row : job.getAsJsonArray("changes")) {
                    var drop = Drop.read(row.getAsJsonObject());
                    int left = row.getAsJsonObject().get("left").getAsInt();
                    if (left < 0 || left >= drop.count() || changed.size() >= DropLedger.LIMIT)
                        throw new IOException("拾取回执数量无效");
                    if (replay) world.apply(drop, left);
                    changed.add(drop);
                }
                if (!changed.isEmpty()) {
                    if (!nativeMount) world.save(changed,false);
                    else if (world instanceof DropLedger.Native source) source.changed(changed,false);
                }
                loan.returned(changed.isEmpty() ? entry.inventory() : result, !changed.isEmpty());
            }
        } else if (entry.phase() == ZoneInventoryLoan.Phase.OFFERED) {
            if (loan.cancel() == null && loan == mountedLoan) throw new IOException("拾取背包状态已变化，等待重新结算");
        } else if (entry.phase() != ZoneInventoryLoan.Phase.RETURNED) throw new IOException("拾取背包归属异常");
        clear();
    }

    private void clear() throws IOException {
        if (nativeMount) {
            receipt = null;
            mountedLoan = null;
        } else Files.delete(path);
    }
}
