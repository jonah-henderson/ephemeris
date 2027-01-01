package co.voik.ephemeris.client

import org.joml.Quaternionf

import co.voik.ephemeris.Rgba
import co.voik.ephemeris.RuntimeLevelLog
import co.voik.ephemeris.sky.CloudDeck
import co.voik.ephemeris.sky.LevelLooks
import co.voik.ephemeris.sky.SkySpec
import com.mojang.blaze3d.pipeline.RenderTarget
import net.minecraft.client.Camera
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.dimension.DimensionType
import net.minecraft.world.attribute.EnvironmentAttributeSystem
import net.minecraft.world.level.MoonPhase
import net.minecraft.world.phys.Vec3

/**
 * How a level looks, for levels that should not look like the overworld.
 *
 * **This is the escape hatch, and everything else is built on it.** The vocabulary tier — suns, moons,
 * starfields, cloud decks — is a renderer registered here like any other, so nothing it can do is closed to
 * a caller who wants to draw their own, and the convenient road is the same road.
 *
 * **It exists because 26.1 closed every other one.** `DimensionSpecialEffects` is gone, Fabric API dropped
 * `DimensionRenderingRegistry`, and a dimension type still cannot carry this to the client — so a mod that
 * wants a sky of its own has to Mixin `SkyRenderer` itself. Every such mod writes the same two Mixins, and
 * two mods that do fight over the same seam.
 *
 * **A renderer decides for itself whether it applies**, rather than being registered against a level key.
 * That is deliberate: the interesting cases are dynamic — a level made at runtime, a look that changes when
 * its description is rewritten — and a registration keyed by dimension cannot express either. Returning
 * `false` means "not mine", and the next renderer is asked; if none claims it, vanilla draws its own.
 *
 * **Registration order is the order asked**, and the first claim wins.
 *
 * **A renderer should read its moment and never the game.** Every moment carries the level being drawn, the
 * target being drawn onto and the camera it is seen through, so a renderer that takes them from there works
 * unchanged when something renders a level off-screen — a portal, a mirror, a preview panel. Reaching for
 * `Minecraft.getInstance()` instead is the one mistake this seam cannot protect you from, and it fails
 * silently: the sky drawn is the player's, and only ever looks wrong to somebody else.
 */
object LevelRendering {

    private val skies = mutableListOf<LevelSkyRenderer>()
    private val clouds = mutableListOf<LevelCloudRenderer>()
    private val horizons = mutableListOf<LevelHorizonRenderer>()
    private val overlays = mutableListOf<LevelSkyOverlay>()
    private val backdrops = mutableListOf<LevelSkyBackdrop>()
    private val environments = mutableListOf<LevelEnvironment>()
    private val horizonHeights = mutableListOf<LevelHorizonHeight>()
    private val bodyLooks = mutableListOf<LevelBodyLooks>()

    /** Offer to draw suns, moons and stars. */
    fun sky(renderer: LevelSkyRenderer) {
        skies += renderer
    }

    /** Offer to draw the overcast. */
    fun clouds(renderer: LevelCloudRenderer) {
        clouds += renderer
    }

    /**
     * Offer to paint the light at the horizon — the sunrise and the sunset.
     *
     * A seam of its own because vanilla draws this separately from the bodies, and because neither half of
     * what vanilla does survives a sky with suns of its own: the colour is keyframed against the world clock,
     * and the position is a coin toss between east and west.
     */
    fun horizon(renderer: LevelHorizonRenderer) {
        horizons += renderer
    }

    /**
     * Offer to draw **over** whatever drew the sky — a curtain, a haze, an aurora.
     *
     * Unlike [sky] this one **does not claim**, in the way [environment] does not: every overlay registered
     * is drawn, and it is drawn whether this library's own renderer took the sky or vanilla drew its own.
     *
     * That is the whole reason it exists rather than being folded into [sky]. Something a level adds
     * *above* its sun and moon is not a reason to take its sun and moon away from it: a level whose sky is
     * one vanilla can already draw should go on getting vanilla's own code rather than an imitation of it,
     * and still get whatever it added. A claiming seam cannot express that.
     */
    fun skyOverlay(overlay: LevelSkyOverlay) {
        overlays += overlay
    }

    /**
     * Show a level's bodies otherwise than its sky says, frame by frame: one hidden, swollen or recoloured.
     *
     * While any body is shown otherwise, a level whose sky vanilla could draw is drawn by [SkyPainter] instead,
     * since vanilla's own sun and moon cannot be told to change. A level with no look of its own is vanilla's
     * throughout and is not reached.
     */
    fun bodyLooks(looks: LevelBodyLooks) {
        bodyLooks += looks
    }

    /** How each body of [level]'s [spec] is shown otherwise this frame, by its index in [spec]; empty where none is. */
    fun bodyLooksFor(level: ClientLevel, spec: SkySpec): Map<Int, BodyLook> =
        bodyLooks.fold(emptyMap()) { merged, looks -> merged + looks.looksFor(level, spec) }

    /**
     * Offer shapes to hang **behind** the sun, moon and stars — something vast and far off, a nebula.
     *
     * Like [skyOverlay] this does not claim, and it reaches vanilla's sky as well as one of ours: drawn after
     * the dome and the horizon's light and before the bodies, so a sun passes in front of it and stars shine
     * over it. Its shapes are asked for as data rather than drawn, because on vanilla's sky they go into a
     * pass vanilla already has open, and must be uploaded before it is.
     */
    fun skyBackdrop(backdrop: LevelSkyBackdrop) {
        backdrops += backdrop
    }

    /**
     * Offer to bend a level's air — its fog, sky colour, light tint and how far you can see.
     *
     * Unlike the two above this one **does not claim**: every layer offered is applied, in order, over
     * whatever the last one left. Attributes compose by their nature and a first-claim rule would make two
     * mods that both tint the fog silently exclusive.
     */
    fun environment(layers: LevelEnvironment) {
        environments += layers
    }

    /**
     * Offer to stand the light at the horizon taller or shorter — a sunset that climbs further up the sky, or
     * one that hugs the horizon.
     *
     * The fan a sunrise is painted on is flattened by the glow's strength, so a weak glow is a thin band; an
     * answer here multiplies that flattening, raising the fan's top edge without moving where it stands or
     * what colour it is. Applied to both fans: vanilla's, where a level's sky is ordinary, and this library's
     * own, where the level has suns of its own.
     *
     * Like [environment] this **does not claim**: every answer is applied, by multiplying, so two mods that
     * each stretch the glow compose rather than one silencing the other. One is vanilla's height.
     */
    fun horizonHeight(height: LevelHorizonHeight) {
        horizonHeights += height
    }

    /** How tall the horizon's light stands for [camera] in [level] — every answer multiplied, one if none. */
    fun horizonHeightFor(level: ClientLevel?, camera: Camera): Float {
        if (level == null) return VANILLAS_HORIZON
        return horizonHeights.fold(VANILLAS_HORIZON) { height, each -> height * each.heightFor(level, camera) }
    }

    private const val VANILLAS_HORIZON = 1.0f

    // The three below are what the Mixins call. Public because a Java Mixin cannot see a Kotlin
    // `internal` — the name is mangled — and not because a consumer has any business calling them.

    /** Asked by the sky Mixin. Registering a renderer is the way in; this is the way out. */
    fun drawSky(moment: SkyMoment): Boolean = skies.any { it.draw(moment) }

    /**
     * Whether this level's sky is **ours to draw whole** — asked by the sky Mixin before it lays anything
     * down, because the background has to go under the suns and by then it is too late to ask.
     *
     * **It has to be answerable without drawing.** Since 26.3 the seam is one method wide: cancelling it
     * takes vanilla's disc, its sunrise, its bodies and the disc below the world all together, so the
     * decision is made once for the frame and everything after it is ours. A renderer's own `draw` still
     * decides whether it personally has anything to say — this only decides whose frame it is.
     *
     * **The condition is `SkyPainter`'s and `HorizonPainter`'s own**, deliberately: all three ask whether
     * the level is described and whether its sky is ordinary, and an ordinary one is left to vanilla
     * entirely — unless a body in it is shown otherwise ([bodyLooks]), which vanilla cannot do. They must not
     * be able to disagree, which is why it is written once and read from there.
     */
    fun ownsTheSky(level: ClientLevel): Boolean {
        val sky = LevelLooks.of(level.dimension())?.sky ?: return false
        return !sky.isOrdinary || showsBodiesOtherwise(level, sky)
    }

    /** Whether any body of [level]'s [sky] is shown otherwise than it says this frame, which only Ephemeris can draw. */
    fun showsBodiesOtherwise(level: ClientLevel, sky: SkySpec): Boolean = bodyLooksFor(level, sky).isNotEmpty()

    /** What stands behind [level]'s sky: what its look says, or its dimension type's own where that says nothing. */
    fun skyboxOf(level: ClientLevel): DimensionType.Skybox =
        LevelLooks.of(level.dimension())?.sky?.skybox ?: level.dimensionType().skybox()

    /**
     * The skybox vanilla is to read [level]'s sky as. One that is ours to draw is always read as the overworld's,
     * whatever stands behind it: that is the only one vanilla gathers the angles and colours of a [SkyMoment] for, and
     * it draws nothing at all over none.
     */
    fun skyboxVanillaReads(level: ClientLevel): DimensionType.Skybox =
        if (ownsTheSky(level)) DimensionType.Skybox.OVERWORLD else skyboxOf(level)

    /** How many times vanilla's speed [level]'s clouds drift at, or vanilla's own where it said nothing. */
    fun cloudPace(level: ClientLevel?): Float =
        level?.let { LevelLooks.of(it.dimension())?.sky?.cloudPace } ?: SkySpec.ORDINARY_CLOUD_PACE

    /**
     * Asked by the sky Mixin, from **both** of its injectors — once where a renderer claimed the sky, and
     * once at the tail where vanilla drew it. A cancelled head returns at the injection point, so the tail
     * runs exactly when the head did not cancel and each path draws these once.
     */
    fun drawSkyOverlays(moment: SkyMoment) {
        // **Once, and only to say the seam was reached.** An overlay that draws nothing is indistinguishable
        // from a seam that never runs, and the two want opposite investigations — so the seam says which it
        // is, exactly once, rather than leaving silence to mean both (Jonah, 2026-08-30, walked).
        if (!saidTheSeamRan) {
            saidTheSeamRan = true
            RuntimeLevelLog.info("Sky overlays reached, ${overlays.size} registered")
        }
        for (overlay in overlays) overlay.draw(moment)
    }

    private var saidTheSeamRan = false

    /**
     * Asked by the sky Mixin while no pass is open: every backdrop's shapes for this frame, uploaded for
     * [drawBackdrops].
     */
    fun readyBackdrops(moment: SkyMoment) {
        Blaze3dSkyCanvas.stageShapes(backdrops.flatMap { it.shapesFor(moment) })
    }

    /** Asked by the sky Mixin, where the bodies are about to go — into a lent pass where there is one. */
    fun drawBackdrops() {
        Blaze3dSkyCanvas.drawStagedShapes()
    }

    /** Asked by the sky Mixin once the sky is drawn, so what was uploaded for it is let go. */
    fun releaseBackdrops() {
        Blaze3dSkyCanvas.releaseStagedShapes()
    }

    /** Asked by the cloud Mixin. */
    fun drawClouds(moment: CloudMoment): Boolean = clouds.any { it.draw(moment) }

    /**
     * Whether this level's clouds are ours — the same question [drawClouds] answers, without drawing.
     *
     * **For the order-independent path, which asks three times for one frame.** `renderOit` is called once
     * per `OitStage`, and a deck drawn on each would be drawn three times; so it is drawn on one of them
     * and vanilla is silenced on all three, which is what this is for. [CloudPainter]'s own condition, for
     * the reason [ownsTheSky] gives.
     */
    fun claimsClouds(moment: CloudMoment): Boolean = cloudDecksOf(moment.level).isNotEmpty()

    /**
     * The decks this level would draw, for the questions asked before one is.
     *
     * [LevelLooks] rather than the renderers, for the reason [ownsTheSky] gives.
     */
    fun cloudDecksOf(level: ClientLevel): List<CloudDeck> =
        LevelLooks.of(level.dimension())?.sky?.decks.orEmpty()

    /**
     * Asked by the cloud Mixin at `prepare`, where no pass is open — see [LevelCloudRenderer.ready].
     *
     * Every renderer is asked, not just the one that will claim: which claims is not known until the draw,
     * and a renderer that uploaded nothing has nothing to undo.
     */
    fun readyClouds(moment: CloudMoment) {
        for (renderer in clouds) renderer.ready(moment)
    }

    /** Asked by the sunrise Mixin. */
    fun drawHorizon(moment: HorizonMoment): Boolean = horizons.any { it.draw(moment) }

    /**
     * Asked by the client-level Mixin, once, as the level builds its attribute system. Turning colours go over
     * everything registered ([CyclingAir]), and a dim sun and an eclipse over those ([SunlitAir], [EclipseAir]), so
     * whatever air a level has turns from its own colour and goes dark from where it is.
     */
    fun paintEnvironment(
        level: ClientLevel,
        layers: EnvironmentAttributeSystem.Builder,
    ): EnvironmentAttributeSystem.Builder {
        val painted = environments.fold(layers) { built, each -> each.paint(level, built) }
        return EclipseAir.paint(level, SunlitAir.paint(level, CyclingAir.paint(level, painted)))
    }
}

/**
 * Everything vanilla knows at the instant it is about to draw a sky.
 *
 * [level] and [target] together are what let a renderer work for a level that is not the player's and a
 * frame that is not the window — a preview panel, a portal, a camera. Read them rather than reaching for
 * `Minecraft`, and a renderer costs nothing to reuse off-screen.
 */
class SkyMoment(
    val level: ClientLevel,
    /** Where this frame is being drawn. The window's own target in ordinary play. */
    val target: RenderTarget,
    /**
     * The camera this frame is seen through.
     *
     * Ask this for the eye position, the look direction, or an environment attribute where the eye is —
     * never `gameRenderer.mainCamera`, which is the *player's* however the frame came to be drawn.
     */
    val camera: Camera,
    /**
     * How far into the tick being drawn this frame is, `0..1`.
     *
     * Anything whose place is worked out from the level's clock wants this on top of it, or it moves in
     * whole-tick steps at twenty a second however many frames are drawn between them.
     */
    val partOfATickOn: Float,
    /** Vanilla's own angles, in radians, so a body on its path needs nothing reconstructed. */
    val sunAngle: Float,
    val moonAngle: Float,
    val starAngle: Float,
    val moonPhase: MoonPhase,
    /**
     * How much of the sky the weather is **leaving**, `0..1` — **1 in clear weather and 0 in a downpour**,
     * which is the opposite of what the name suggests.
     *
     * The name is vanilla's and so is the quantity: `SkyRenderer.renderSun` multiplies its sprite's alpha by
     * this, so a body *dims* as it grows. Said this plainly because the old wording here said the reverse
     * and a painter believed it — an aurora multiplied by `1 - this` and so could only ever appear in a
     * storm, which read as a renderer that never worked at all (Jonah, 2026-08-30, walked).
     */
    val rainBrightness: Float,
    /** How visible stars are at this hour, before anything of yours dims them further. */
    val starBrightness: Float,
    /**
     * What vanilla would have painted the sky itself — its `sky_color` attribute for this level and hour.
     *
     * Here because a renderer that takes the sky over takes the **background** over with it: since 26.3
     * nothing of vanilla's sky is drawn once the seam cancels, so the colour behind a level's suns is the
     * renderer's to lay down. [SkyCanvas.drawDome] is what lays it, and this is what vanilla would have
     * used — a baseline to depart from rather than a rule.
     */
    val skyColour: Rgba,
    /**
     * Whether vanilla would have drawn the disc **below** the world this frame — true where the camera is
     * high enough to see past its edge. See [SkyCanvas.drawUnderside], which is drawn last.
     */
    val undersideShowing: Boolean,
) {
    /**
     * How far the stars have turned, as vanilla turns them — for anything that should ride round with them.
     * Applied to a direction, it carries a point fixed among the stars to where it stands this frame.
     */
    val starTurn: Quaternionf get() = SkyTurn.byVanillasAxis(starAngle)
}

/** How vanilla swings its sky: about the axis a quarter turn round from north, by an angle in radians. */
object SkyTurn {
    private const val SKY_AXIS_DEGREES = -90.0

    fun byVanillasAxis(angle: Float): Quaternionf =
        Quaternionf().rotateY(Math.toRadians(SKY_AXIS_DEGREES).toFloat()).rotateX(angle)
}

/** Draws a level's suns, moons and stars. */
fun interface LevelSkyRenderer {
    /** **True** if this drew the sky; **false** to pass, leaving it to the next renderer or to vanilla. */
    fun draw(moment: SkyMoment): Boolean
}

/**
 * Draws whatever a level hangs above its sun, moon and stars.
 *
 * No return: an overlay adds to the sky rather than deciding it, so there is nothing for it to claim and
 * nothing for a caller to do about the answer.
 */
fun interface LevelSkyOverlay {
    fun draw(moment: SkyMoment)
}

/** Hangs shapes behind a level's sun, moon and stars — see [LevelRendering.skyBackdrop]. */
fun interface LevelSkyBackdrop {
    /** What to hang this frame, drawn in the order given; empty where there is nothing in this level. */
    fun shapesFor(moment: SkyMoment): List<SkyShapes>
}

/** Quads of the caller's, and how they meet the sky behind them — one submission's worth. */
data class SkyShapes(val quads: List<SkyQuad>, val blend: SkyBlend)

/** Shows a level's bodies otherwise than its sky says — see [LevelRendering.bodyLooks]. */
fun interface LevelBodyLooks {
    /** How bodies of [level]'s [spec] are shown otherwise this frame, by their index in [spec]; empty to leave them. */
    fun looksFor(level: ClientLevel, spec: SkySpec): Map<Int, BodyLook>
}

/**
 * A body shown otherwise than its sky says: not at all where [isHidden], else [sizeScale] times its size, in [tint] if
 * given, and rolled [rollDegrees] about the line of sight, so a square stands as a diamond at 45.
 */
data class BodyLook(val isHidden: Boolean = false, val sizeScale: Float = 1.0f, val tint: Rgba? = null, val rollDegrees: Float = 0.0f) {
    companion object {
        val HIDDEN = BodyLook(isHidden = true)
    }
}

/**
 * Everything vanilla knows at the instant it is about to paint the horizon.
 *
 * [vanillaColour] is what vanilla would have used, packed ARGB, straight off
 * `EnvironmentAttributes.SUNRISE_SUNSET_COLOR` — worth having even for a renderer that ignores it, because
 * its alpha is vanilla's own judgement of how strong the moment is.
 */
class HorizonMoment(
    val level: ClientLevel,
    /** Where this frame is being drawn. The window's own target in ordinary play. */
    val target: RenderTarget,
    /**
     * The camera this frame is seen through.
     *
     * Ask this for the eye position, the look direction, or an environment attribute where the eye is —
     * never `gameRenderer.mainCamera`, which is the *player's* however the frame came to be drawn.
     */
    val camera: Camera,
    /** Vanilla's own sun angle, in radians. */
    val sunAngle: Float,
    val vanillaColour: Int,
)

/** How tall a level's light at the horizon stands, as seen from a camera — see [LevelRendering.horizonHeight]. */
fun interface LevelHorizonHeight {
    /** A multiple of vanilla's height: **1** to leave it, more for a taller glow, less for a lower one. */
    fun heightFor(level: ClientLevel, camera: Camera): Float
}

/** Paints a level's sunrises and sunsets. */
fun interface LevelHorizonRenderer {
    /** **True** if this painted the horizon; **false** to pass, leaving vanilla's own glow to run. */
    fun draw(moment: HorizonMoment): Boolean
}

/** Everything vanilla knows at the instant it is about to draw clouds. */
class CloudMoment(
    val level: ClientLevel,
    /**
     * Where the cloud pass is being drawn.
     *
     * Not always the same target as the rest of the frame: vanilla gives clouds one of their own when the
     * transparency chain is on.
     */
    val target: RenderTarget,
    /**
     * The camera this frame is seen through.
     *
     * Ask this for the eye position, the look direction, or an environment attribute where the eye is —
     * never `gameRenderer.mainCamera`, which is the *player's* however the frame came to be drawn.
     */
    val camera: Camera,
    val colour: Int,
    val status: net.minecraft.client.CloudStatus,
    val bottomY: Float,
    val range: Int,
    val cameraPosition: Vec3,
    /** The level's clock, in whole ticks. */
    val gameTime: Long,
    /**
     * How far into the tick being drawn this frame is, `0..1`, as [SkyMoment.partOfATickOn].
     *
     * Kept apart from [gameTime] rather than added into it, because the sum does not fit a `Float`: game
     * time passes 2^24 after a few weeks of play and a float has no room left for a fraction, so a single
     * `gameTime + partialTicks` quantises the drift long before that and then stops moving within a tick
     * at all. [time] does the addition in a `Double`, where it costs nothing.
     */
    val partOfATickOn: Float,
) {
    /** The clock with this frame's fraction on it — what anything drifting with time should read. */
    val time: Double get() = gameTime + partOfATickOn.toDouble()
}

/** Draws a level's overcast. */
fun interface LevelCloudRenderer {
    /** **True** if this drew the clouds; **false** to pass. */
    fun draw(moment: CloudMoment): Boolean

    /**
     * Upload whatever [draw] will need — **the half of a cloud renderer that 26.3 made compulsory.**
     *
     * Clouds are drawn inside the transparency pass, which the game opens and hands down, and inside a pass
     * a renderer may issue **pass commands and nothing else**. Loading a texture, mapping a buffer, writing
     * a uniform or rotating a ring buffer are all refused there — *"Close the existing render pass before
     * performing additional commands"* — and each of the three took the client down in turn before this
     * existed.
     *
     * So this runs at `CloudRenderer.prepare`, where no pass is open and where vanilla builds its own mesh
     * for exactly the same reason. The moment carries the same numbers [draw] will be given, so anything
     * worked out from them can be worked out here.
     *
     * Nothing by default: a renderer drawing something that needs no upload has nothing to do here.
     */
    fun ready(moment: CloudMoment) = Unit
}

/**
 * Bends a level's air.
 *
 * The builder is vanilla's own, so anything it accepts works here — a constant layer for the whole level, a
 * layer that applies only in one biome, or a **positional** one asked per position, which is what a gradient
 * around something in the world needs.
 */
fun interface LevelEnvironment {
    fun paint(
        level: ClientLevel,
        layers: EnvironmentAttributeSystem.Builder,
    ): EnvironmentAttributeSystem.Builder
}
