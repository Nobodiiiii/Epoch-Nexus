package com.nobodiiiii.nexus.gpu;

/** A local GL context sharing the game's texture namespace. No GLFW dependency on this boundary. */
public interface FrameWorker {
    void bind() throws Exception;
    void release() throws Exception;
    void destroy();
    Fence insert();

    interface Fence {
        default boolean signaled() { return await(0); }
        /** Queue a server wait in the receiving context after the sender's flush. */
        void waitGpu();
        /** Nonzero budgets are reserved for the offscreen worker during latency-sensitive scene copies. */
        boolean await(long nanos);
        void delete();
    }

    static boolean signaled(int status) {
        switch (status) {
            case 0x911A: // GL_ALREADY_SIGNALED
            case 0x911C: return true; // GL_CONDITION_SATISFIED
            case 0x911B: return false; // GL_TIMEOUT_EXPIRED
            default: throw new IllegalStateException("Shared texture GL fence failed");
        }
    }
}
