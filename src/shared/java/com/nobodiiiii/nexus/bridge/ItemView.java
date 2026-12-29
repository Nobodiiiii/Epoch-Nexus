package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Objects;

/** A view belongs to one destination registry. Only a native view can provide the
 * original item's gameplay behaviour. Both forms must recover the same units. */
public record ItemView<T>(T value, Form form) {
    public enum Form { NATIVE, SEALED }

    public ItemView {
        Objects.requireNonNull(value);
        Objects.requireNonNull(form);
    }

    public interface Codec<T,C> {
        /** Return null if this registry cannot provide the native behaviour. */
        T nativeView(PortableItem item, C destination) throws Exception;
        T sealedView(PortableItem item, C destination) throws Exception;
        PortableItem capture(T value, C destination) throws Exception;
    }

    /** Storage may keep a sealed view. A recipe, equipped item or trade needs the original behaviour. */
    public T requireNative() throws IOException {
        if (form != Form.NATIVE) throw new IOException("Item requires its native registry");
        return value;
    }

    public static boolean preserves(PortableItem a, PortableItem b) {
        return a.identity().equals(b.identity()) && a.count() == b.count();
    }

    public static <T,C> ItemView<T> project(PortableItem item, C destination, Codec<T,C> codec) throws Exception {
        T nativeValue = codec.nativeView(item, destination);
        if (nativeValue != null && preserves(item,codec.capture(nativeValue,destination)))
            return new ItemView<>(nativeValue, Form.NATIVE);
        T sealed = codec.sealedView(item, destination);
        if (sealed == null || !preserves(item,codec.capture(sealed,destination)))
            throw new IOException("Cannot preserve " + item.identity().id() + " in the destination registry");
        return new ItemView<>(sealed, Form.SEALED);
    }
}
