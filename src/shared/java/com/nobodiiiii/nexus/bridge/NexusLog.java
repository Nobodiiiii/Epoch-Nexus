package com.nobodiiiii.nexus.bridge;

/** Ordered from the most severe to the most verbose. Counters never use this filter. */
public enum NexusLog {
    ERROR("[Error]"), WARNING("[Warning]"), INFO("[Info]"), DEBUG("[Debug]");

    public static final NexusLog DEFAULT = WARNING;
    private static volatile NexusLog minimum = DEFAULT;
    public final String tag;

    NexusLog(String tag) { this.tag = tag; }

    public boolean includes(NexusLog severity) { return severity.ordinal() <= ordinal(); }
    public NexusLog next() {
        var levels = values();
        return levels[(ordinal()+1) % levels.length];
    }

    public static boolean valid(String name) {
        for (var level : values()) if (level.name().equals(name)) return true;
        return false;
    }

    // One integrated world per process. The session owns the setting and resets it on close.
    public static NexusLog minimum() { return minimum; }
    public static void minimum(NexusLog level) { minimum = level; }

    public void log(String message) {
        log(message,null);
    }

    public void log(String message,Throwable cause) {
        if (!minimum.includes(this)) return;
        var output = this==ERROR ? System.err : System.out;
        output.println("[Epoch Nexus] "+tag+" "+message);
        if (cause!=null) cause.printStackTrace(output);
    }
}
