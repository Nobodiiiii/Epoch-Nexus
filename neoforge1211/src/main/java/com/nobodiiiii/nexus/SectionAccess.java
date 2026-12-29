package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.neoforged.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Adapt the native renderer's visibility list and section upload queue. */
abstract class SectionAccess {
    static int entries(ViewArea area) {
        var entries = area.sections;
        return entries == null ? 0 : entries.length;
    }
    static SectionRenderDispatcher dispatcher(LevelRenderer renderer) { return renderer.getSectionRenderDispatcher(); }
    // Only the null-region fast path publishes EMPTY. A real build with all
    // faces occluded has its own CompiledSection, even if it has no layers.
    static boolean compiledAsAir(SectionRenderDispatcher.CompiledSection compiled) {
        return compiled == SectionRenderDispatcher.CompiledSection.EMPTY;
    }
    static void rebuildLanding(SectionRenderDispatcher dispatcher, SectionRenderDispatcher.RenderSection mesh) {
        dispatcher.rebuildSectionSync(mesh, new net.minecraft.client.renderer.chunk.RenderRegionCache());
        mesh.setNotDirty();
    }
    static boolean hasVisibleAccess() { return true; }
    static void clearVisibleEntries() {} // Sections are already the native visible entries.
    static Object visibleMesh(Object info) throws IllegalAccessException {
        return info;
    }
    static Object visibleEntry(SectionRenderDispatcher.RenderSection section) throws ReflectiveOperationException {
        return section;
    }
    static BlockPos origin(Object info) {
        return ((SectionRenderDispatcher.RenderSection) info).getOrigin();
    }

    private static Field optionalField(Class<?> owner, String name) {
        try { return ObfuscationReflectionHelper.findField(owner, name); }
        catch (RuntimeException | LinkageError unavailable) {
            NativeField.warn("section visibility " + owner.getSimpleName() + "." + name, unavailable);
            return null;
        }
    }

    private static Method optionalMethod(Class<?> owner, String name, Class<?>... params) {
        try { return ObfuscationReflectionHelper.findMethod(owner, name, params); }
        catch (RuntimeException | LinkageError unavailable) {
            NativeField.warn("section visibility " + owner.getSimpleName() + "." + name, unavailable);
            return null;
        }
    }

    static final class Grid {
        static final Field AREA = optionalField(LevelRenderer.class, "viewArea");
    }
    static final class Native {
        static final Field VISIBLE = optionalField(LevelRenderer.class, "visibleSections");
        static final Field UPLOAD = optionalField(SectionRenderDispatcher.class, "toUpload");
        static final Method AT = optionalMethod(ViewArea.class, "getRenderSectionAt", BlockPos.class);
    }
}
