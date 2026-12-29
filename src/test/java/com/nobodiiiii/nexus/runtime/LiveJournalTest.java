package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.TestFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

public final class LiveJournalTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static String id() { return UUID.randomUUID().toString(); }

    private static JsonObject snapshot(long seq, boolean save) {
        return object("owner","host","epoch",1,"root","0","nativeSave",save,
            "snapshot",object("schema",3,"version","1.18.2","settings",object("values",object("GameType",1)),
                "extras",object("worldFiles",object("sequence",seq,"mapHighWater",7,"maps",new JsonObject(),"scoreboard","{}"))));
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("nexus-live-journal-");
        try {
            String world=id(), selected;
            Path file=root.resolve(WorldStore.DATABASE);
            long first;
            try (var host=new WorldAuthority(root,world); var db=WorldStore.connect(root)) {
                host.call("transfer",object("owner","host","expected",0),id());
                host.call("definition",object("owner","host","epoch",1,"source",root.toString(),
                    "profile",object("seed",42,"values",new JsonObject())),id());
                var live=host.call("projectionDefinition",new JsonObject(),id()).getAsJsonObject();
                check(number(live,"seed")==42 && live.getAsJsonObject("fields").size()==0);
                host.call("save",snapshot(1,false),id());
                var view=host.call("projectionDefinition",new JsonObject(),id()).getAsJsonObject();
                check(view.getAsJsonObject("fields").has("GameType"));
                check(!Files.exists(file) && !Files.exists(root.resolve("published-view.json")));

                int changes=db.database.pending.size();
                for (int i=0;i<1000;i++) db.update("UPDATE @world SET clock=?",i);
                db.update("INSERT INTO stages VALUES (?,?)","tmp",new byte[1024]);
                db.update("DELETE FROM stages WHERE id=?","tmp");
                check(db.database.pending.size()==changes && !Files.exists(file));

                String save=id();
                db.database.fault=at -> {
                    if (at==JournalTables.FaultPoint.HALF_APPEND) throw new IOException("simulated disk failure");
                };
                try { host.call("save",snapshot(2,true),save); throw new AssertionError("save accepted"); }
                catch (IOException expected) { check(expected.getCause()!=null); }
                db.database.fault=null;
                selected=WorldStore.state(db).selected();
                check(selected.equals(host.call("save",snapshot(2,true),save).getAsString()));
                first=Files.size(file);
                check(first>0 && db.database.pending.isEmpty());
                check(selected.equals(host.call("save",snapshot(2,true),save).getAsString()) && Files.size(file)==first);

                // Force multiple records in one native close without manufacturing more transactions per row.
                for (int i=0;i<9;i++) db.update("INSERT INTO stages VALUES (?,?)","s"+i,new byte[1<<20]);
                host.call("transfer",object("owner","next","expected",1),id());
                check(Files.size(file)==first);
            }
            long closed=Files.size(file);
            check(closed>first+(9L<<20));
            try (var db=WorldStore.connect(root)) {
                var state=WorldStore.state(db);
                check("next".equals(state.owner()) && selected.equals(state.selected()) && state.epoch()==2);
                check(db.row("SELECT clock FROM @world").number(0)==999 && db.rows("SELECT id FROM stages").size()==9);
                check(WorldDefinition.current(db).getAsJsonObject("fields").has("GameType"));
            }
            check(Files.size(file)==closed);
        } finally { TestFiles.deleteTree(root); }
        System.out.println("PASS in-memory projection, coalesced mutations, save retry, bounded batches, close and reopen");
    }
}
