package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;

/** Admission evidence stays on the native thread. Only the requested slot or the quantity
 * of one identified fluid/energy is observed. No private state is serialized or restored. */
final class ObservedTransfer {
    private ObservedTransfer() {}

    // Keep the capturing lambda out of a default interface method for Java 8.
    static long fluidBalance(CapabilitySession.Access access,Query query) {
        var size=access.invoke(Query.inspect(Method.SIZE,Kind.FLUID,query.face(),0));
        return size==null ? -1 : CapabilitySession.Access.fluidBalance(query,size.value(),
            i -> access.invoke(Query.inspect(Method.READ,Kind.FLUID,query.face(),i)));
    }

    private static long quantity(CapabilitySession.Access access, Query query) {
        Kind kind=query.kind();
        if (kind==Kind.FLUID) return access.fluidBalance(query);
        var visible=access.invoke(Query.inspect(Method.READ,kind,query.face(),query.slot()));
        if (visible==null) return -1;
        if (kind==Kind.ENERGY || visible.value()==0 || query.matches(visible.resource())) return visible.value();
        return -1;
    }

    static Result run(CapabilitySession.Access access,Query query) {
        if (!query.writes() || query.identity()==null) throw new IllegalArgumentException("Missing transfer identity");
        // A handler can expose one stack for inspection and extract from another
        // source. An unfiltered extract already has its own same-slot simulation.
        boolean witnessed = query.kind()==Kind.ITEM && query.witness()!=null;
        long before;
        try { before=quantity(access,query); }
        catch (RuntimeException | LinkageError unsupported) {
            if (!witnessed) return null;
            before=-1;
        }
        if (!witnessed && (before<0 || !query.inserting() && before==0)) return null;
        Result actual;
        try {
            actual=access.invoke(query);
            if (actual==null) throw new IllegalStateException("Missing native transfer result");
        }
        catch (RuntimeException | LinkageError partial) {
            // A provider may have changed the public balance before throwing. Do not execute
            // a compensating operation or guess a refusal. Only a measurable transfer is usable.
            if (before<0 || !query.inserting() && before==0) throw partial;
            long after=quantity(access,query);
            long moved=query.inserting() ? after-before : before-after;
            if (after<0 || moved<=0 || moved>query.amount()) throw partial;
            return query.inserting() || query.kind()==Kind.ENERGY ? Result.number((int)moved)
                : Result.resource(query.identity().withAmount(moved));
        }
        // Invalid returned identities cannot be inferred from an unrelated balance difference.
        return actual.validate(query);
    }
}
