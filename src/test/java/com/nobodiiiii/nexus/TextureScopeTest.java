package com.nobodiiiii.nexus;

import java.util.Arrays;

/** A rebinding request reuses the cached ID, just as GlStateManager does. */
public final class TextureScopeTest {
    private static final class CachedTextures implements TextureScope.Backend {
        final int[] actual={7,21,32}, cached=actual.clone();
        final boolean[] enabled={false,true,true};
        int active=2, binds;
        public int active() { return active; }
        public void active(int unit) { active=unit; }
        public int bound() { return actual[active]; }
        public void bind(int texture) {
            if(cached[active]!=texture) {
                actual[active]=cached[active]=texture;
                binds++;
            }
        }
        public boolean enabled() { return enabled[active]; }
        public void enabled(boolean value) { enabled[active]=value; }
    }

    public static void main(String[] args) {
        CachedTextures gl=new CachedTextures();
        for(int pass=0;pass<2;pass++) {
            int before=gl.binds;
            try(TextureScope scope=new TextureScope(gl,0,1)) {
                scope.skin(19);
                if(gl.active!=0 || gl.bound()!=19 || !gl.enabled[0] || gl.enabled[1])
                    throw new AssertionError("The arm did not switch to the base texture unit");
            }
            if(gl.active!=2 || !Arrays.equals(gl.actual,new int[]{7,21,32}) || !Arrays.equals(gl.actual,gl.cached)
                    || gl.enabled[0] || !gl.enabled[1] || !gl.enabled[2])
                throw new AssertionError("Restoring the texture scope desynchronized the cache");
            gl.active(0);
            gl.bind(7);
            if(gl.binds!=before+2 || gl.bound()!=7) throw new AssertionError("Repeated atlas binding would have been skipped incorrectly");
            gl.active(2);
        }
        System.out.println("Cached texture binding, active texture and enable state restored");
    }
}
