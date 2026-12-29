package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoxWire.Stock;
import com.nobodiiiii.nexus.box.BoxWire.Stocks;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Server-thread cache of short-lived capability reads. It cannot initiate a debit. */
public final class StockQueries {
    private static final int LIMIT = 512, REFRESH = 8, EXPIRY = 24;
    private record Key(long position, Kind kind, int face) {}
    private static final class View {
        Stock answer;
        long id, sent, received, used;
    }
    private final Map<Key, View> views = new LinkedHashMap<>(16, .75f, true);
    // Refresh requests join the tail so hot ports cannot starve a first read.
    private final LinkedHashSet<Key> waiting = new LinkedHashSet<>();
    private long sequence;

    public Stock read(long position, Kind kind, int face, long now) {
        var key = new Key(position, kind, face);
        var view = views.computeIfAbsent(key, ignored -> new View());
        if (views.size() > LIMIT) {
            var oldest = views.keySet().iterator().next();
            waiting.remove(oldest);
            views.remove(oldest);
        }
        view.used = now;
        if (view.id == 0 || now < view.sent || now - view.sent >= REFRESH) waiting.add(key);
        return now >= view.received && now - view.received < EXPIRY ? view.answer : null;
    }

    public void send(long now, Predicate<Stocks> send) {
        if (waiting.isEmpty()) return;
        var batch = new java.util.ArrayList<Stock>(Stocks.MAX);
        var it = waiting.iterator();
        while (it.hasNext() && batch.size() < Stocks.MAX) {
            var key = it.next();
            var view = views.get(key);
            if (now < view.used || now - view.used >= EXPIRY) { it.remove(); continue; }
            batch.add(new Stock(++sequence, key.position, key.kind, key.face, false, false, List.of()));
        }
        if (batch.isEmpty() || !send.test(new Stocks(batch))) return;
        for (var query : batch) {
            var key = new Key(query.position(),query.kind(),query.face());
            waiting.remove(key);
            var view = views.get(key);
            view.id = query.id();
            view.sent = now;
        }
    }

    public void receive(Stock answer, long now) {
        var view = views.get(new Key(answer.position(), answer.kind(), answer.face()));
        if (answer.reply() && view != null && view.id == answer.id() && now >= view.sent && now - view.sent < EXPIRY
            && (view.answer == null || view.answer.id() < answer.id())) {
            view.answer = answer;
            view.received = now;
        }
    }

    public void invalidate(long position, Kind kind) {
        for (int face=-1;face<=5;face++) {
            var key = new Key(position,kind,face);
            waiting.remove(key);
            views.remove(key);
        }
    }

    public void forget(long position) {
        if (!views.isEmpty()) for (var kind : Kind.values()) invalidate(position,kind);
    }

    public void clear() {
        waiting.clear();
        views.clear();
    }
}
