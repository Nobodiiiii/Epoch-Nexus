package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.nobodiiiii.nexus.ZoneRenderCapture;
import com.nobodiiiii.nexus.SablePlots;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

@Pseudo
@Mixin(targets={
    "dev.ryanhcode.sable.sublevel.render.dispatcher.VanillaSubLevelRenderDispatcher",
    "dev.ryanhcode.sable.sublevel.render.dispatcher.FancySubLevelRenderDispatcher"
}, remap=false)
abstract class RenderDispatcherMixin {
    // The vanilla dispatcher only registers single-block layers here. Their
    // geometry is emitted later, in renderAfterSections.
    @Unique private static final MethodHandle nexus$deferred = nexus$bindDeferred();

    @Unique
    private static MethodHandle nexus$bindDeferred() {
        try {
            var loader = SablePlots.class.getClassLoader();
            var client = Class.forName("dev.ryanhcode.sable.sublevel.ClientSubLevel", false, loader);
            var single = Class.forName("dev.ryanhcode.sable.sublevel.render.vanilla.VanillaSingleSubLevelRenderData", false, loader);
            var lookup = MethodHandles.publicLookup();
            var data = lookup.unreflect(client.getMethod("getRenderData"));
            var test = lookup.unreflect(Class.class.getMethod("isInstance", Object.class)).bindTo(single);
            return MethodHandles.filterReturnValue(data, test.asType(test.type().changeParameterType(0, data.type().returnType())));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    @Unique
    private static boolean nexus$draws(Object space, RenderType layer) {
        if (!SablePlots.hasLayer(List.of(space), layer)) return false;
        try { return nexus$deferred == null || !(boolean)nexus$deferred.invoke(space); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(failure); }
    }

    @WrapMethod(method="renderSectionLayer", remap=false)
    private void nexus$spaceLayer(Iterable<?> spaces, RenderType layer, ShaderInstance shader,
                                  double x, double y, double z, Matrix4f view, Matrix4f projection,
                                  float partial, Operation<Void> original) {
        var camera = ZoneRenderCapture.spaceCamera(layer);
        if (camera == null) {
            original.call(spaces,layer,shader,x,y,z,view,projection,partial);
            return;
        }
        // Iterate one-shot inputs once. Keep every entry and its original order
        // for the dispatcher, including entries with no geometry in this layer.
        var copy = spaces instanceof Collection<?> ? null : new ArrayList<>();
        var contributing = new ArrayList<>();
        for (var space : spaces) {
            if (copy != null) copy.add(space);
            if (nexus$draws(space, layer)) contributing.add(space);
        }
        var area = contributing.isEmpty() ? null : SablePlots.screenArea(camera, contributing);
        Runnable draw = () -> original.call(copy == null ? spaces : copy,layer,shader,x,y,z,view,projection,partial);
        if (area == null) draw.run();
        else ZoneRenderCapture.drawSpaceLayer(layer, area, draw);
    }
}
