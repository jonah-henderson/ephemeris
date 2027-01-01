package co.voik.ephemeris.mixin.client;

import co.voik.ephemeris.Rgba;
import co.voik.ephemeris.client.Blaze3dSkyCanvas;
import co.voik.ephemeris.client.HorizonMoment;
import co.voik.ephemeris.client.LevelRendering;
import co.voik.ephemeris.client.OffscreenLevelRender;
import co.voik.ephemeris.client.SkyMoment;
import co.voik.ephemeris.client.SkyThroughFog;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets a level draw a sky of its own — the whole of it.
 *
 * <p><b>A Mixin because there is nothing else.</b> {@code DimensionSpecialEffects} is gone, Fabric API
 * dropped {@code DimensionRenderingRegistry}, and a dimension type cannot reach the client to carry this.
 * Every mod wanting a sky of its own writes this same Mixin, and two that do fight over one seam — which is
 * the case for it living in a library instead.
 *
 * <p><b>One seam where 26.3 left three.</b> It used to be possible to take vanilla's bodies and leave its
 * sky disc, or take its sunrise and leave both, because each was its own method. 26.3 gave every one of
 * those a {@code RenderPass} created by {@code render} and handed down — and a pass cannot be opened inside
 * a pass, so none of them can be drawn from any more. {@code render} itself is the last point at which no
 * pass is open, so that is where the seam is, and it is all-or-nothing: cancelling takes the disc, the
 * sunrise, the bodies and the disc below the world together.
 *
 * <p><b>Which is why the decision is made before anything is drawn.</b> {@link LevelRendering#ownsTheSky}
 * answers it without drawing, because the background has to go down first and by the time a renderer has
 * claimed the sky it is too late to put anything under it.
 *
 * <p><b>A sky of ours is extracted as the overworld's</b>, whatever its dimension type says, so everything a
 * {@link SkyMoment} is made of has been gathered by the time it is drawn. {@code state.skybox} is therefore how the
 * drawing half knows whose sky it is: the End's or none is vanilla's, with its colours never filled in.
 *
 * <p><b>The fog upload is not optional.</b> Vanilla's first line hands the frame's fog to the shaders, and
 * the sky disc is one flat colour whose whole gradient toward the horizon comes from it. Cancel without
 * doing the same and the sky comes out flat.
 *
 * <p><b>The order is vanilla's, and the disc below the world is last on purpose.</b> Dome, then the
 * horizon's light, then the bodies, then the underside — the sky pass writes no depth, so what is drawn
 * later covers what came before, and that last disc is what stops a sun that has set showing through the
 * ground.
 *
 * <p><b>Two injectors, because an overlay must run over whichever sky was drawn.</b> Cancelling from the
 * head returns at the injection point, so the {@code TAIL} injector runs exactly when the head did not
 * cancel — which is to say exactly when vanilla drew the sky itself.
 */
@Mixin(SkyRenderer.class)
public class SkyRendererMixin {

    private static final String RENDER = "render(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
        + "Lnet/minecraft/client/renderer/state/level/SkyRenderState;)V";

    /** The faintest flash vanilla draws. */
    private static final float FAINTEST_FLASH = 1.0E-5F;

    /** Vanilla's own colour for the disc below the world, which it does not offer a say in. */
    private static final Rgba UNDER_THE_WORLD = new Rgba(0.0f, 0.0f, 0.0f, 1.0f);

    /** Vanilla's picture of the End, drawn here behind a sky of ours. The bodies are never run, the shadows standing in. */
    @Shadow
    private void renderEndSky(RenderPass pass) {
        throw new AssertionError("shadowed");
    }

    @Shadow
    private void renderEndFlash(RenderPass pass, PoseStack poseStack, float intensity, float xAngle, float yAngle) {
        throw new AssertionError("shadowed");
    }

    /** What the level's look says stands behind its sky, and the overworld's for one that is ours to draw. */
    @Redirect(
        method = "extractRenderState",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/dimension/DimensionType;skybox()"
                + "Lnet/minecraft/world/level/dimension/DimensionType$Skybox;"))
    private DimensionType.Skybox ephemeris$theSkyboxOfTheLook(
            DimensionType type, ClientLevel level, float partialTick, Camera camera, SkyRenderState state) {
        return LevelRendering.INSTANCE.skyboxVanillaReads(level);
    }

    @Inject(method = RENDER, at = @At("HEAD"), cancellable = true)
    private void ephemeris$drawTheLevelsSky(
            GpuBufferSlice fog, SkyRenderState state, CallbackInfo callback) {
        ClientLevel level = OffscreenLevelRender.INSTANCE.levelBeingDrawn();
        if (level == null) {
            return;
        }
        boolean isGathered = state.skybox == DimensionType.Skybox.OVERWORLD;
        boolean oursToDraw = isGathered && LevelRendering.INSTANCE.ownsTheSky(level);
        DimensionType.Skybox behind = LevelRendering.INSTANCE.skyboxOf(level);

        // Nothing of the sky could be seen from in here, so none of it is drawn — a level's bodies, its
        // horizon and every overlay over them alike. See SkyThroughFog for why the fog cannot say this for
        // itself.
        //
        // **Asked before the sky is claimed, not after.** A level whose sky is ordinary is left to vanilla,
        // and vanilla's bodies carry no fog uniform either — so this ran for exactly the skies that did not
        // need it, and an abyss under an ordinary sky kept its sunset. Where the sky is ours the dome still
        // goes down, because vanilla's disc did: what the fog hides is the things *in* the sky, not the
        // colour of it. Where it is vanilla's there is no dome to lay, and cancelling outright leaves the
        // frame at the cleared fog colour — which is what vanilla itself does in lava and powder snow, and
        // is the picture a fully fogged sky would have made anyway.
        //
        // **And for every level, not only the ones a look was recorded for** (Jonah, 2026-09-22, walked).
        // Ordinary water closes at 96 against bodies standing at 100, so the sun no longer shows from under
        // the sea in the Overworld either. It is the same fault wherever a medium closes in front of the
        // sky, and drawing the line at levels this library happens to know about would only have made it
        // arbitrary.
        if (SkyThroughFog.INSTANCE.hidesTheSky(OffscreenLevelRender.INSTANCE.cameraBeingDrawnFrom())) {
            // Only the dome takes the fog's colour, so over any other skybox the cleared frame is the picture.
            if (oursToDraw && behind == DimensionType.Skybox.OVERWORLD) {
                RenderSystem.setShaderFog(fog);
                ephemeris$layTheDome(ephemeris$momentOf(level, state));
            }
            callback.cancel();
            return;
        }
        if (!oursToDraw) {
            // Vanilla draws this one, and opens its pass before its bodies: what goes behind them is uploaded
            // now, while no pass is open, and drawn into vanilla's below. The End's sky has no bodies to go behind.
            if (isGathered) {
                LevelRendering.INSTANCE.readyBackdrops(ephemeris$momentOf(level, state));
            }
            return;
        }
        RenderSystem.setShaderFog(fog);
        SkyMoment moment = ephemeris$momentOf(level, state);
        // Not a switch, which would put a class of its own beside this one for Mixin to refuse.
        if (behind == DimensionType.Skybox.OVERWORLD) {
            ephemeris$layTheDome(moment);
        } else if (behind == DimensionType.Skybox.END) {
            ephemeris$hangTheEnd(moment);
        }
        LevelRendering.INSTANCE.drawHorizon(new HorizonMoment(
                level,
                moment.getTarget(),
                moment.getCamera(),
                state.sunAngle,
                ARGB.colorFromVector4f(state.sunriseAndSunsetColor)));
        LevelRendering.INSTANCE.readyBackdrops(moment);
        LevelRendering.INSTANCE.drawBackdrops();
        LevelRendering.INSTANCE.releaseBackdrops();
        LevelRendering.INSTANCE.drawSky(moment);
        // The underside before the overlays, as vanilla's own sky has it when it draws its disc and the overlays go on
        // after at its tail: drawn after, it cut everything an overlay hung low along its edge.
        // Only the dome has one: the End's picture goes all the way round, and no skybox leaves the fog there.
        if (behind == DimensionType.Skybox.OVERWORLD && moment.getUndersideShowing()) {
            Blaze3dSkyCanvas.INSTANCE.drawUnderside(UNDER_THE_WORLD);
        }
        LevelRendering.INSTANCE.drawSkyOverlays(moment);
        callback.cancel();
    }

    /**
     * Vanilla's sky, just before its sun, moon and stars: the backdrops uploaded at the head go down here,
     * into the pass vanilla has open — the only point in its sky that is behind the bodies and still ours to
     * reach, since 26.3 draws the whole sky in one pass.
     */
    @Inject(method = "renderSunMoonAndStars", at = @At("HEAD"))
    private void ephemeris$hangTheBackdrop(
            RenderPass pass, PoseStack poseStack, float sunAngle, float moonAngle, float starAngle,
            MoonPhase moonPhase, float rainBrightness, float starBrightness, CallbackInfo callback) {
        Blaze3dSkyCanvas.INSTANCE.lending(pass, () -> {
            LevelRendering.INSTANCE.drawBackdrops();
            return null;
        });
    }

    /** Reached only where the sky was left to vanilla, so it has just drawn its own. */
    @Inject(method = RENDER, at = @At("TAIL"))
    private void ephemeris$drawOverVanillasSky(
            GpuBufferSlice fog, SkyRenderState state, CallbackInfo callback) {
        LevelRendering.INSTANCE.releaseBackdrops();
        ClientLevel level = OffscreenLevelRender.INSTANCE.levelBeingDrawn();
        if (level == null) {
            return;
        }
        LevelRendering.INSTANCE.drawSkyOverlays(ephemeris$momentOf(level, state));
    }

    /**
     * Whether the disc below the horizon goes down, asked of the camera a level is drawn from off-screen. Vanilla
     * asks the player's eye, so a level drawn from a sky camera while the player stood deep underground had the
     * lower half of its sky blacked out.
     */
    @Inject(method = "shouldRenderDarkDisc", at = @At("HEAD"), cancellable = true)
    private void ephemeris$belowTheHorizonOfTheCameraDrawnFrom(
            float partialTick, ClientLevel level, CallbackInfoReturnable<Boolean> callback) {
        if (!OffscreenLevelRender.INSTANCE.isDrawingElsewhere()) {
            return;
        }
        Camera camera = OffscreenLevelRender.INSTANCE.cameraBeingDrawnFrom();
        callback.setReturnValue(camera.position().y - level.getLevelData().getHorizonHeight(level) < 0.0);
    }

    private SkyMoment ephemeris$momentOf(ClientLevel level, SkyRenderState state) {
        return new SkyMoment(
                level,
                OffscreenLevelRender.INSTANCE.targetBeingDrawnOnto(),
                OffscreenLevelRender.INSTANCE.cameraBeingDrawnFrom(),
                ephemeris$partOfATickOn(),
                state.sunAngle,
                state.moonAngle,
                state.starAngle,
                state.moonPhase,
                state.rainBrightness,
                state.starBrightness,
                Rgba.Companion.of(state.skyColor),
                state.shouldRenderDarkDisc);
    }

    /**
     * **Vanilla's sunrise fan, as tall as the level is told it stands** — see
     * {@link LevelRendering#horizonHeight}. Vanilla flattens its fan by the glow's strength with
     * {@code scale(1, 1, alpha)}; this multiplies that one factor, and leaves where the fan stands and what
     * colour it is alone.
     */
    @ModifyArg(
            method = "renderSunriseAndSunset",
            at = @At(value = "INVOKE", target = "Lorg/joml/Matrix4fStack;scale(FFF)Lorg/joml/Matrix4f;"),
            index = 2)
    private float ephemeris$asTallAsTheLevelSays(float alpha) {
        return alpha * LevelRendering.INSTANCE.horizonHeightFor(
                OffscreenLevelRender.INSTANCE.levelBeingDrawn(), OffscreenLevelRender.INSTANCE.cameraBeingDrawnFrom());
    }

    /** The sky's own colour, laid before anything is drawn on it. */
    private void ephemeris$layTheDome(SkyMoment moment) {
        Blaze3dSkyCanvas.INSTANCE.drawDome(moment.getSkyColour());
    }

    /** The End's picture and the flash in it, as vanilla draws both, for the rest of the sky to go over. */
    private void ephemeris$hangTheEnd(SkyMoment moment) {
        RenderTarget target = moment.getTarget();
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Ephemeris End sky",
                target.getColorTextureView(), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            this.renderEndSky(pass);
            EndFlashState flash = moment.getLevel().endFlashState();
            if (flash == null) {
                return;
            }
            float intensity = flash.getIntensity(moment.getPartOfATickOn());
            if (intensity > FAINTEST_FLASH) {
                this.renderEndFlash(pass, new PoseStack(), intensity, flash.getXAngle(), flash.getYAngle());
            }
        }
    }

    /**
     * How far into the tick this frame is. Frozen counts as a whole one, which is what vanilla's own
     * renderers interpolate with.
     */
    private static float ephemeris$partOfATickOn() {
        return Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
    }

    /**
     * Vanilla's own sky goes where this frame is going, not where the renderer was built. A
     * {@code SkyRenderer} keeps the target it was constructed under, and an off-screen render that turns
     * between targets (a panel's two fields) would otherwise draw every other frame's sky out of sight.
     */
    @Redirect(
        method = RENDER,
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/renderer/SkyRenderer;renderTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;"))
    private RenderTarget ephemeris$theTargetBeingDrawnOnto(SkyRenderer renderer) {
        return OffscreenLevelRender.INSTANCE.targetBeingDrawnOnto();
    }
}
