package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.zone.ZoneDigInput;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneUse;

import java.io.IOException;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Receiving side of a loan. The adapter closes the native menu before settling
 * and keeps custody until the return is recorded. */
abstract class ZoneLoanTarget<M> {
    final UUID id;
    final long epoch;
    final ZoneInventoryLoan loan;
    final ZoneInteractionFrame frame;
    final ZonePlayGate.Menu presentation = new ZonePlayGate.Menu();
    volatile M menu;
    private ActorReference viewer;
    volatile boolean closing, reopenLocal;
    boolean acted, loanLoaded, attackSpent, retarget, finishRequested;
    ZoneItemUse.Dispatch use;
    ZoneUse.Ray digRay;

    ZoneLoanTarget(UUID id, long epoch, ZoneInventoryLoan loan, ZoneInteractionFrame frame) {
        this.id = id;
        this.epoch = epoch;
        this.loan = loan;
        this.frame = frame;
    }

    abstract boolean here();
    abstract boolean inventoryScreen();

    // The menu itself stays on its native server. Never open, tick or close it a second time.
    final void setMenu(M next) {
        menu=next;
        if (viewer!=null) viewer.nexusMenu(next);
    }

    final void bindViewer(ActorReference next) {
        if (viewer!=null && viewer!=next) viewer.nexusMenu(null);
        viewer=next;
        if (next!=null) next.nexusMenu(menu);
    }

    // A callback may run after the loan has been returned or its mounted slot reused.
    final boolean holdsInventory() throws IOException {
        return loanLoaded && !closing && !resuming() && here() && id.equals(loan.id()) && loan.pendingReturn()!=null;
    }
    final boolean resuming() { return use != null && use.resume != null; }
    final boolean presentationExpired(long now) {
        if (!presentation.expired(now)) return false;
        Count.BLOCK_MENU_TIMEOUT.hit();
        return true;
    }

    interface Capture { ZoneInventoryLoan.Inventory read() throws IOException; }

    /** Even a receipt already consumed by the source must seal the screen.
     * Native reads remain lazy and run on the owning server in their original order. */
    final ZoneUse.Resume finishReturn(BooleanSupplier removed, Capture capture) throws IOException {
        var entry = loan.pendingReturn();
        var closed = presentation.finish();
        var resume = use == null || !here() ? null : use.receipt(menu != null || closed.shown());
        if (entry != null) {
            var digResult = ZoneDigInput.Result.END;
            if (digRay != null && menu == null && acted) {
                if (retarget) digResult = ZoneDigInput.Result.RETARGET;
                else if (removed.getAsBoolean()) digResult = ZoneDigInput.Result.REMOVED;
            }

            var returnedInventory = loanLoaded ? capture.read() : entry.inventory();
            // Screen loans report actual presentation. A pending item continuation
            // leaves the interaction unfinished until the source resumes it.
            boolean receiptActed = inventoryScreen() ? closed.shown() : resume == null && acted;
            loan.returned(returnedInventory, receiptActed, closed.menu(),
                inventoryScreen() && reopenLocal, attackSpent, digResult, resume);
        }
        return resume;
    }
}
