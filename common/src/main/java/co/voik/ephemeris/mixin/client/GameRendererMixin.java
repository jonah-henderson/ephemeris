package co.voik.ephemeris.mixin.client;

import co.voik.ephemeris.client.Blaze3dSkyCanvas;
import co.voik.ephemeris.client.CameraShake;
import co.voik.ephemeris.client.OffscreenLightmap;
import co.voik.ephemeris.client.TurningTerrain;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lights a level drawn off-screen by its own lightmap ({@code OffscreenLightmap}) rather than the player's, ends the
 * frame for the uniforms of the turning terrain and the sky ({@code TurningTerrain.endFrame},
 * {@code Blaze3dSkyCanvas.endFrame}), and shakes the view ({@code CameraShake}).
 *
 * <p>The lightmap is a private final field of {@code GameRenderer} with no setter, read by every renderer through
 * these two getters; neither loader has an event for it. Outside an off-screen scope both answer as vanilla does. The
 * frame's end is where vanilla ends its own uniforms' frame, beside the fog's, which no loader event marks. The shake
 * is laid on the hurt tilt, the one place vanilla tilts what is seen without turning the player; NeoForge's camera
 * angles event would turn where they look, and Fabric has none.
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    @Inject(
        method = "render",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/fog/FogRenderer;endFrame()V"))
    private void ephemeris$endOurUniformsFrame(CallbackInfo callback) {
        TurningTerrain.endFrame();
        Blaze3dSkyCanvas.endFrame();
    }

    @Inject(method = "bobHurt", at = @At("RETURN"))
    private void ephemeris$shake(CameraRenderState camera, PoseStack pose, CallbackInfo callback) {
        CameraShake.shake(pose);
    }

    @Inject(method = {"lightmap", "levelLightmap"}, at = @At("HEAD"), cancellable = true)
    private void ephemeris$lightTheLevelBeingDrawn(CallbackInfoReturnable<GpuTextureView> callback) {
        GpuTextureView offscreen = OffscreenLightmap.INSTANCE.view();
        if (offscreen != null) {
            callback.setReturnValue(offscreen);
        }
    }
}
