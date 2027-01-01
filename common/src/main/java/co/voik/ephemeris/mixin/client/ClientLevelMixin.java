package co.voik.ephemeris.mixin.client;

import co.voik.ephemeris.client.GroundTints;
import co.voik.ephemeris.client.LevelClientClock;
import co.voik.ephemeris.client.LevelRain;
import co.voik.ephemeris.client.LevelRendering;
import co.voik.ephemeris.client.RepaintableAir;
import net.minecraft.client.ClientClockManager;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets a level bend its own air — fog, sky colour, light tint, and how far you can see.
 *
 * <p><b>The one thing a server cannot do for itself.</b> {@code ServerLevel.setEnvironmentAttributes} is
 * public, so every *gameplay* attribute is settled server-side; the visual half is read from
 * {@code ClientLevel}'s own {@code private final} system, built in its constructor from the dimension type
 * and the biomes. There is no setter and no event, and the value it builds is what every renderer asks.
 *
 * <p>So this joins the one seam there is: the private method that assembles the layers. Injecting at its
 * return leaves vanilla's whole stack intact underneath and adds anything registered on top, which is what
 * a level's own air is — a layer over the world it is standing in.
 *
 * <p>Unlike the sky, layers do not claim: every one registered is applied over the last. Attributes compose
 * by their nature, and a first-wins rule would make two mods that both tint the fog silently exclusive.
 *
 * <p>It also lets a level repaint what grows in it. That is a second seam and a different shape — see
 * {@link #ephemeris$tintTheGround}. And it pitches a level's rain as it says, in {@link #ephemeris$pitchTheRain}, and
 * keeps its snow from falling, in {@link #ephemeris$letNoSnowFall}.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin implements RepaintableAir {

    @Shadow @Final @Mutable private EnvironmentAttributeSystem environmentAttributes;

    /** The End's flashes, which vanilla keeps for a level whose dimension type has the End's skybox. */
    @Shadow @Final @Mutable private EndFlashState endFlashState;

    /** This level's clocks — built on the first asking, which is during its own constructor. */
    @Unique private LevelClientClock ephemeris$clock;

    /**
     * This level's own clock where the server said it keeps one, the connection's otherwise
     * ({@link LevelClientClock}). Vanilla answers the connection's for every level, which is one clock manager
     * per connection however many levels — a panel's preview level included.
     */
    @Inject(method = "clockManager", at = @At("RETURN"), cancellable = true)
    private void ephemeris$ownClock(CallbackInfoReturnable<ClientClockManager> callback) {
        if (this.ephemeris$clock == null) {
            this.ephemeris$clock = new LevelClientClock((ClientLevel) (Object) this, callback.getReturnValue());
        }
        callback.setReturnValue(this.ephemeris$clock);
    }

    /** Vanilla's, which is private; the body is never run, the shadow standing in for it. */
    @Shadow
    private EnvironmentAttributeSystem.Builder addEnvironmentAttributeLayers(
            EnvironmentAttributeSystem.Builder environmentAttributes) {
        throw new AssertionError("shadowed");
    }

    /**
     * The constructor's own lines again, for a look that arrived after the level was built — see
     * {@link RepaintableAir}. The fields are final, and the constructor is the only other place they are set.
     */
    @Override
    public void repaintEphemerisAir() {
        this.environmentAttributes = this.addEnvironmentAttributeLayers(EnvironmentAttributeSystem.builder()).build();
        if (!this.ephemeris$hasTheEndsSkybox()) {
            this.endFlashState = null;
        } else if (this.endFlashState == null) {
            this.endFlashState = new EndFlashState();
        }
    }

    /**
     * The End's flashes go with the End's skybox, which a look may hang over a level of any dimension type or take
     * from one. The flash, the light it throws and the sound of it all follow from this.
     */
    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/dimension/DimensionType;hasEndFlashes()Z"))
    private boolean ephemeris$flashesWithTheEndsSkybox(DimensionType type) {
        return this.ephemeris$hasTheEndsSkybox();
    }

    @Unique
    private boolean ephemeris$hasTheEndsSkybox() {
        return LevelRendering.INSTANCE.skyboxOf((ClientLevel) (Object) this) == DimensionType.Skybox.END;
    }

    @Inject(method = "addEnvironmentAttributeLayers", at = @At("RETURN"), cancellable = true)
    private void ephemeris$paintTheAir(
            EnvironmentAttributeSystem.Builder builder,
            CallbackInfoReturnable<EnvironmentAttributeSystem.Builder> layers) {
        ClientLevel level = (ClientLevel) (Object) this;
        layers.setReturnValue(LevelRendering.INSTANCE.paintEnvironment(level, layers.getReturnValue()));
    }

    /**
     * Lets a level repaint its own grass, leaves and litter.
     *
     * <p><b>The argument rather than the result, which is what makes this one line instead of twenty.</b>
     * {@code ColorResolver} is handed a biome and a position and knows nothing about which level it is in,
     * so nothing can be decided there; {@code calculateBlockTint} has the level, and then hands the resolver
     * to its own blending loop. Swapping the resolver on the way in means <i>vanilla's</i> loop runs, over
     * ours — so the biome-blend radius, the averaging, and the boundary between a repainted biome and an
     * ordinary one all keep working with nothing written for them.
     *
     * <p>Wrapping the result instead would have meant re-implementing that loop and keeping it in step
     * forever; wrapping the inner call would have fired per sample and still not carried the level.
     *
     * <p>Once per cache miss, never per block — {@code ClientLevel} keeps a {@code BlockTintCache} per
     * resolver, and it is keyed on the resolver vanilla passed rather than on what this returns.
     */
    @ModifyVariable(method = "calculateBlockTint", at = @At("HEAD"), argsOnly = true)
    private ColorResolver ephemeris$tintTheGround(ColorResolver resolver) {
        return GroundTints.INSTANCE.wrap((ClientLevel) (Object) this, resolver);
    }

    /**
     * No snow where the level lets none fall ({@code RainLook.snows}). The weather's columns and what the wind carries
     * past both ask this.
     */
    @Inject(method = "getPrecipitationAt", at = @At("RETURN"), cancellable = true)
    private void ephemeris$letNoSnowFall(BlockPos at, CallbackInfoReturnable<Biome.Precipitation> callback) {
        boolean isSnow = callback.getReturnValue() == Biome.Precipitation.SNOW;
        if (isSnow && !LevelRain.of((ClientLevel) (Object) this).getSnows()) {
            callback.setReturnValue(Biome.Precipitation.NONE);
        }
    }

    /**
     * The rain's patter, overhead and under a roof, at the level's own pitch ({@code RainLook.pitch}). Both
     * are played from {@code tickWeatherEffects}, and nothing else there plays a sound.
     */
    @ModifyArg(
            method = "tickWeatherEffects",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;playLocalSound(Lnet/minecraft/core/BlockPos;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V"),
            index = 4)
    private float ephemeris$pitchTheRain(float pitch) {
        return pitch * LevelRain.of((ClientLevel) (Object) this).getPitch();
    }
}
