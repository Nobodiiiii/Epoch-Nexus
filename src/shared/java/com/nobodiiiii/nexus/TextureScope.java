package com.nobodiiiii.nexus;

/** Saves texture state through the same backend that owns the binding cache. */
final class TextureScope implements AutoCloseable {
    interface Backend {
        int active();
        void active(int unit);
        int bound();
        void bind(int texture);
        boolean enabled();
        void enabled(boolean enabled);
    }

    private final Backend backend;
    private final int previous, base, light, binding;
    private final boolean baseEnabled, lightEnabled;

    TextureScope(Backend backend,int base,int light) {
        this.backend=backend; this.base=base; this.light=light;
        previous=backend.active();
        if(light!=base) {
            backend.active(light);
            lightEnabled=backend.enabled();
        } else lightEnabled=false;
        backend.active(base);
        binding=backend.bound();
        baseEnabled=backend.enabled();
    }

    void skin(int texture) {
        backend.active(light);
        backend.enabled(false);
        backend.active(base);
        backend.enabled(true);
        backend.bind(texture);
    }

    @Override public void close() {
        if(light!=base) {
            backend.active(light);
            backend.enabled(lightEnabled);
        }
        backend.active(base);
        backend.enabled(baseEnabled);
        backend.bind(binding);
        backend.active(previous);
    }
}
