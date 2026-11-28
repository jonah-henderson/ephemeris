package co.voik.ephemeris.mixin.client;

import co.voik.ephemeris.client.DrawnOverWater;
import co.voik.ephemeris.client.RecolouredRenderTypes;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A creature's model drawn in a recoloured copy of its render type ({@link RecolouredRenderTypes}), and geometry on a
 * render type drawn over water put in the phase after translucent terrain ({@link DrawnOverWater}), and on one that
 * forces the solid model phase put there.
 *
 * <p><b>Why a mixin.</b> Every model an entity submits — its body, each layer, a beam — funnels into these two calls
 * with the render type already chosen, and vanilla only reads it back when it draws. Swapping it here reaches the render
 * types a renderer built once when its class loaded (a spider's eyes), which no hook where a texture is named can.
 * Likewise the phase a custom geometry submit lands in is chosen here from its render type alone, and vanilla offers no
 * way to name another. Neither loader has a submission event.
 */
@Mixin(SubmitNodeCollection.class)
public abstract class SubmitNodeCollectionMixin {

    @ModifyVariable(method = "submitModel", at = @At("HEAD"), argsOnly = true)
    private RenderType ephemeris$recolouredModel(RenderType renderType) {
        return RecolouredRenderTypes.swapped(renderType);
    }

    @ModifyVariable(method = "submitCustomGeometry", at = @At("HEAD"), argsOnly = true)
    private RenderType ephemeris$recolouredGeometry(RenderType renderType) {
        return RecolouredRenderTypes.swapped(renderType);
    }

    @Inject(method = "submitCustomGeometry", at = @At("HEAD"), cancellable = true)
    private void ephemeris$overWater(
        PoseStack poseStack, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer,
        CallbackInfo callback
    ) {
        if (!DrawnOverWater.isDrawnOverWater(renderType)) return;
        SubmitNodeCollection self = (SubmitNodeCollection) (Object) this;
        self.afterTerrain.submit(new CustomFeatureRenderer.Submit(poseStack.last().copy(), renderType, customGeometryRenderer));
        callback.cancel();
    }

    /**
     * A blended render type that forces the solid model phase (a banner's pattern) put there, as {@code submitModel}
     * already does. Vanilla files it with the translucent geometry, which under improved transparency is the sorted
     * phase, and such a type has no pipelines for it.
     */
    @Inject(method = "submitCustomGeometry", at = @At("HEAD"), cancellable = true)
    private void ephemeris$forcedSolid(
        PoseStack poseStack, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer,
        CallbackInfo callback
    ) {
        boolean wouldBeFiledTranslucent = renderType.hasBlending() && !renderType.isOutline();
        if (!wouldBeFiledTranslucent || !renderType.forceSolidModelPhase()) return;
        SubmitNodeCollection self = (SubmitNodeCollection) (Object) this;
        self.solid.submit(new CustomFeatureRenderer.Submit(poseStack.last().copy(), renderType, customGeometryRenderer));
        callback.cancel();
    }
}
