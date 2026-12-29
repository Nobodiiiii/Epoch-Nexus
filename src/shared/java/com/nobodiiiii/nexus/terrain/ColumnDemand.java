package com.nobodiiiii.nexus.terrain;

/** Region ticket radii relative to FULL. A missing kind contributes no ticket.
 * Keep the two maxima separately so a large ordinary ticket can never enlarge
 * the radius of a smaller forced-tick ticket on the same native column. */
public record ColumnDemand(int resident,int forced) {
    public static final ColumnDemand FULL=new ColumnDemand(0,-1);
    public static final ColumnDemand TICKING=new ColumnDemand(-1,2);

    public ColumnDemand {
        if (resident < -1 || resident > 33 || forced < -1 || forced > 33 || resident==-1 && forced==-1)
            throw new IllegalArgumentException("Invalid native region ticket");
    }

    public static ColumnDemand of(int radius,boolean forceTicks) {
        if (forceTicks) return radius==2 ? TICKING : new ColumnDemand(-1,radius);
        return radius==0 ? FULL : new ColumnDemand(radius,-1);
    }

    public ColumnDemand merge(ColumnDemand next) {
        if (resident>=next.resident && forced>=next.forced) return this;
        if (next.resident>=resident && next.forced>=forced) return next;
        return new ColumnDemand(Math.max(resident,next.resident),Math.max(forced,next.forced));
    }
}
