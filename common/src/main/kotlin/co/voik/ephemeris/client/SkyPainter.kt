package co.voik.ephemeris.client

import co.voik.ephemeris.Rgba
import co.voik.ephemeris.sky.ColourCycles
import co.voik.ephemeris.sky.Corona
import co.voik.ephemeris.sky.Eclipse
import co.voik.ephemeris.sky.Airiness
import co.voik.ephemeris.sky.Appearance
import co.voik.ephemeris.sky.Blending
import co.voik.ephemeris.sky.CelestialBody
import co.voik.ephemeris.sky.CelestialPath
import co.voik.ephemeris.sky.LevelLook
import co.voik.ephemeris.sky.LevelDaylight
import co.voik.ephemeris.sky.LevelLooks
import co.voik.ephemeris.sky.Orbit
import co.voik.ephemeris.sky.SkyRules
import co.voik.ephemeris.sky.VanillasBody
import co.voik.ephemeris.sky.SkySpec
import co.voik.ephemeris.sky.StarWheel
import net.minecraft.client.Camera
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.Identifier
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.MoonPhase
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * The batteries: whatever suns, moons and stars a level's [SkySpec] asks for, drawn.
 *
 * **This is the vocabulary tier, and it is a renderer registered through `LevelRendering` like any other.**
 * Nothing it does is closed to a caller who would rather draw their own — the convenient road and the
 * escape hatch are the same road, which is the property the whole appearance stack is built to keep.
 *
 * It decides which bodies go where and how bright and says so to a [SkyCanvas], knowing nothing about how a
 * frame is drawn. That is what keeps the whole of Blaze3D inside [Blaze3dSkyCanvas], and what would let a
 * second canvas exist without this file changing.
 *
 * The sky disc and the dark disc are left to vanilla — those are colour, and colour is already data an
 * environment layer can set. The **horizon glow is not**: see [HorizonPainter] for why vanilla's cannot
 * serve a sky with suns of its own.
 */
object SkyPainter {

    /** Each body's colour as its cycle stands at [gameTime], or its own where it has none. */
    class Turning(private val cycles: ColourCycles, private val gameTime: Long) {
        fun bodyAt(index: Int, tint: Rgba): Rgba = cycles.bodies[index]?.over(tint, gameTime) ?: tint
    }

    /** Below this the stars are too faint to be worth the draw. */
    private const val STARS_WORTH_DRAWING = 0.01f

    /**
     * The drift the sky's own clock feeds, shared with [AuroraPainter] because both read `defaultClockTime`
     * — one name for one clock, or the two would carry it forward twice a frame.
     */
    internal const val SKY_DRIFT = "sky"

    /**
     * **How bright vanilla's own stars ever get, and it is half** — `Timelines.OVERWORLD_DAY` keyframes
     * `STAR_BRIGHTNESS` to a midnight peak of `0.5`.
     *
     * Nightliness runs `0..1` and drawing at it directly burned every strange sky's stars at one, which the
     * sky pass squares into four times vanilla's light. A field meant to blaze says so with its own
     * [co.voik.ephemeris.sky.StarField.glow] rather than by being the default.
     */
    private const val VANILLAS_BRIGHTEST_STARS = 0.5f

    private const val FULL_TURN_RADIANS = (2.0 * Math.PI).toFloat()


    /**
     * Draws the level's bodies and stars, or returns **false** having drawn nothing.
     *
     * False means "vanilla should draw this one", and it is the ordinary answer in three cases: nothing has
     * said what this level looks like, the server has not told us yet, or what it told us is a sky vanilla
     * can already draw. Falling through beats imitating in all three — an ordinary sky then runs vanilla's
     * own code rather than a copy of it.
     *
     * [sunAngle], [moonAngle] and [starAngle] are vanilla's, in radians, and are used verbatim for bodies on
     * vanilla's own path. Everything else turns on the level's own clock.
     */
    fun draw(
        canvas: SkyCanvas,
        /** The level being drawn. Off the moment, so this works for a level that is not the player's. */
        level: ClientLevel,
        /** The camera it is seen through — likewise off the moment, and likewise not always the player's. */
        camera: Camera,
        sunAngle: Float,
        moonAngle: Float,
        starAngle: Float,
        moonPhase: MoonPhase,
        rainBrightness: Float,
        starBrightness: Float,
    ): Boolean {
        val look = LevelLooks.of(level.dimension()) ?: return false
        val spec = look.sky
        // Vanilla's sky with a turning colour in it is one vanilla cannot draw, and so is one with a body shown
        // otherwise than its sky says.
        val shownOtherwise = LevelRendering.bodyLooksFor(level, spec)
        val vanillaCanDrawIt = spec.isOrdinary && !look.cycles.turnsTheSky && shownOtherwise.isEmpty()
        if (vanillaCanDrawIt) return false
        val gameTime = level.gameTime

        val clockTime = level.defaultClockTime
        val stars = spec.stars
        // **Stars first, because everything else is in front of them.** Vanilla draws them last and gets
        // away with it: all of its bodies add, so stars laid over a moon merely brighten it. A body that
        // *covers* is painted over by anything drawn after — which is how stars came to shine through a full
        // moon. The sky pass writes no depth, so order is the whole of what decides.
        val revealed = stars.reveal?.visibilityAt(eyeHeight(camera)) ?: 1.0f
        // **The stars follow the light, not the hour.** `STAR_BRIGHTNESS` is a timeline track and
        // `SKY_LIGHT_FACTOR` is another, and vanilla keeps them in antiphase by writing both — which is
        // exact for one sun on vanilla's path and wrong for every sky it could not have drawn. An Age with
        // no sun stood pitch dark and starless at noon, the track saying it was daytime (Jonah,
        // 2026-08-25, walked). [LevelDaylight.starlitnessFor] is the same ramp off the same sun the level's
        // own light already follows, so the two cannot disagree.
        //
        // **An authored nightliness still wins.** A level that pins its stars means it — the Spire holds
        // them on through its day, having been built around a reveal above the cloud decks.
        //
        // Vanilla's own track is the last resort and is read back onto this scale, so that a level keeping
        // vanilla's clock and one following its own suns mean the same thing by the same number.
        val nightliness = look.air.starBrightness
            ?: LevelDaylight.starlitnessFor(level)
            ?: (starBrightness / VANILLAS_BRIGHTEST_STARS)
        val starlit = maxOf(nightliness, stars.byDay)
        // Rain puts the stars out, those that show by day too; only vanilla's own track has it in already.
        val visibility = starlit * VANILLAS_BRIGHTEST_STARS * stars.glow * revealed * rainBrightness
        if (stars.count > 0 && visibility > STARS_WORTH_DRAWING) {
            // **The twinkle drifts where the field's position tells the hour**, so only the first of the
            // two takes the steady clock — see [SkyDrift]. `starAngle` is vanilla's and is used as given.
            val twinkle = SkyDrift.steady(level, SKY_DRIFT, clockTime.toDouble()).toLong()
            canvas.drawStarfield(
                stars.seed,
                stars.count,
                aroundVanillasAxis(StarWheel.angleAt(starAngle, stars.pace, clockTime)),
                visibility,
                twinkle,
                (stars.tint ?: Rgba.WHITE).let { tint -> look.cycles.stars?.over(tint, gameTime) ?: tint },
                stars.size,
            )
        }

        val skyLit = 1.0f - nightliness
        val eclipse = LevelDaylight.eclipseOf(look, clockTime)
        val turning = Turning(look.cycles, gameTime)
        val starsShowing = if (stars.count > 0) visibility / VANILLAS_BRIGHTEST_STARS else 0.0f
        drawBodies(canvas, camera, spec, clockTime, sunAngle, moonAngle, moonPhase, rainBrightness, look.rules, skyLit, eclipse, turning, starsShowing, shownOtherwise)
        eclipse?.let { drawDiamondRing(canvas, spec, it, clockTime) }
        return true
    }

    /** How far [eclipse] is past covering [from] of its sun, `0..1` from there to wholly covered. */
    private fun risingPast(eclipse: Eclipse, from: Float) =
        ((eclipse.coverage - from) / (1.0f - from)).coerceIn(0.0f, 1.0f)

    /**
     * The corona of a sun nearly or wholly covered, drawn straight after the sun and so under whatever covers it:
     * a smooth light rising from behind the moon's rim in uneven petals. It takes the colour of a sun's own
     * corona where it has one, and is a pearly white where it has not; each eclipse's is shaped by its day.
     */
    private fun drawEclipseCorona(
        canvas: SkyCanvas,
        sprite: Appearance.Sprite,
        eclipse: Eclipse,
        orientation: Quaternionf,
        distance: Float,
        clockTime: Long,
    ) {
        val coronaShows = risingPast(eclipse, CORONA_FROM)
        if (coronaShows <= 0.0f) return
        val colour = sprite.corona?.colour?.copy(alpha = 1.0f) ?: PEARLY
        val disc = sprite.angularSize * sprite.discShare
        canvas.drawEclipseCorona(orientation, distance, disc, colour, coronaShows, seed = (clockTime + DAWN_TO_MIDNIGHT) / A_DAY)
    }

    /**
     * The diamond ring: the last of the sun shining through one point of the covering rim just before totality, and
     * the first just after, as a small burst over the rim. It brightens to the moment the sun is gone and goes out.
     */
    private fun drawDiamondRing(canvas: SkyCanvas, spec: SkySpec, eclipse: Eclipse, clockTime: Long) {
        val ringShows = if (eclipse.isTotal) 0.0f else risingPast(eclipse, DIAMOND_FROM)
        if (ringShows <= 0.0f) return
        val sun = spec.bodies.getOrNull(eclipse.sun) ?: return
        val sprite = sun.appearance as? Appearance.Sprite ?: return
        val lastLight = Eclipse.lastLightOf(spec, eclipse, clockTime) ?: return
        val distance = sun.path.distanceAt(clockTime)
        val disc = sprite.angularSize * sprite.discShare
        val toward = Quaternionf().rotationTo(UP, lastLight.direction)
        canvas.drawGlow(toward, distance, disc * DIAMOND_POINT, Rgba.WHITE.copy(alpha = ringShows))
        canvas.drawCorona(toward, distance, disc * DIAMOND_BURST, DIAMOND_RAYS, DIAMOND_LIGHT, ringShows)
    }

    /**
     * How much of the sun is covered before its corona starts to show, and the diamond ring to burn: about ten
     * seconds and six before totality, at the eighty seconds of totality an eclipsing moon gives.
     */
    private const val CORONA_FROM = 0.98f
    private const val DIAMOND_FROM = 0.99f

    /** The diamond's point, and the burst round it, as shares of the sun's disc. */
    private const val DIAMOND_POINT = 0.12f
    private const val DIAMOND_BURST = 0.6f

    /** Eight rays round the diamond, long and short by turns, reaching about a disc and half of one. */
    private val DIAMOND_RAYS = (0..<8).map { index ->
        val isLong = index % 2 == 0
        Corona.Ray(turn = index / 8.0f, length = if (isLong) 1.4f else 0.6f, strength = 1.0f)
    }

    /** Pure light: it hides nothing behind it. */
    private val DIAMOND_LIGHT = Rgba(1.0f, 1.0f, 1.0f, 0.0f)

    private val UP = Vector3f(0.0f, 1.0f, 0.0f)

    /** The corona of a sun with none of its own. */
    private val PEARLY = Rgba(0.92f, 0.94f, 1.0f, 1.0f)

    /** A day, and how far a day's ticks run from its dawn to midnight: a corona's shape changes with the date at midnight. */
    private const val A_DAY = 24_000L
    private const val DAWN_TO_MIDNIGHT = 6_000L

    /**
     * Where the viewer's eye is, for a [co.voik.ephemeris.sky.StarReveal] to read.
     *
     * The *camera*, not the player: in third person or spectator the sky should answer to where it is
     * being looked at from, and that is also the only position available while no player is embodied.
     */
    private fun eyeHeight(camera: Camera): Double = camera.position().y

    /**
     * Every sun and moon the level has, **farthest first**, which is what lets a moon cover a sun behind it:
     * moons orbit inside every sun and do not draw additively. Ordering is the only tool available, the sky
     * pass writing no depth.
     */
    private fun drawBodies(
        canvas: SkyCanvas,
        camera: Camera,
        spec: SkySpec,
        clockTime: Long,
        sunAngle: Float,
        moonAngle: Float,
        moonPhase: MoonPhase,
        rainBrightness: Float,
        rules: SkyRules,
        skyLit: Float,
        eclipse: Eclipse?,
        turning: Turning,
        starsShowing: Float,
        shownOtherwise: Map<Int, BodyLook>,
    ) {
        // Sorted by where each body is *now*: a path that swells and shrinks changes which body is in
        // front, and the sky pass writes no depth, so order is the only thing that decides.
        val firstSun = spec.bodies.firstOrNull { it.phase == null }?.path
        val farthestFirst = spec.bodies.indices.sortedByDescending { spec.bodies[it].path.distanceAt(clockTime) }
        for (index in farthestFirst) {
            val body = spec.bodies[index]
            val sprite = body.appearance as? Appearance.Sprite ?: continue
            val otherwise = shownOtherwise[index]
            if (otherwise?.isHidden == true) continue
            val size = sprite.angularSize * (otherwise?.sizeScale ?: 1.0f)
            val shape = sprite.shapes[shapeIndexOf(body, sprite, clockTime, moonPhase, firstSun)]
            // Vanilla adds both its sun and its moon, and its sprites have no alpha to cover with — see
            // `Blending`, which is why this is the body's own choice and why the default is to add.
            val adds = body.blending == Blending.ADDS
            val own = turning.bodyAt(index, otherwise?.tint ?: sprite.tint)
            val lit = if (adds) own.dimmed(LUMINOUS_ADDS) else own
            val plain = lit.dimmed(1.0f - body.dimming * DIMMEST_DISC)
            val altitude = body.path.altitudeAt(clockTime)
            // Air only hides what covers. A luminous body *adds* its light, and scattered sky cannot take
            // light away — which is why the sun stays the sun at noon and the moon does not.
            //
            // **And it hides it by adding its own light in front, never by making it see-through.** The two
            // are the same sum against plain sky and nothing alike against a sun: drawn at alpha
            // `solidity`, a daytime moon let more than half of a sun behind it straight through (Jonah,
            // 2026-08-27, walked). So what survives the air dims the body, and the rest is the veil.
            val survivesTheAir = if (adds) 1.0f else Airiness.solidityAt(altitude, skyLit, rules.airThickness)
            // Rain is more of the same: something else lit and in front, so it thickens the veil rather
            // than opening a hole in the body. A luminous body keeps vanilla's own fade, which is a dimming.
            val survives = survivesTheAir * rainBrightness
            val tint = if (adds) plain.copy(alpha = plain.alpha * rainBrightness) else plain.dimmed(survives)
            val veil = if (adds) Rgba.CLEAR else airOver(camera, altitude, (1.0f - survives) * plain.alpha)
            val rolled = Math.toRadians((otherwise?.rollDegrees ?: 0.0f).toDouble()).toFloat()
            val orientation = facingOf(body, clockTime, sunAngle, moonAngle).rotateY(rolled)
            val distance = body.path.distanceAt(clockTime)
            val corona = sprite.corona
            if (adds && body.dimming > 0.0f && starsShowing > 0.0f) {
                val cover = airOver(camera, altitude, (starsShowing / STARS_A_DIM_DISC_HIDES_WHOLLY).coerceAtMost(1.0f))
                coverBehind(canvas, sprite, size, shape, orientation, distance, cover)
            }
            canvas.drawBody(
                shape = shape,
                orientation = orientation,
                distance = distance,
                angularSize = size,
                tint = tint,
                veil = veil,
                emitsOwnLight = adds,
                palette = sprite.palette,
                glowStrength = corona?.strengthAt(clockTime) ?: FULL_STRENGTH,
            )
            // Over the body, so a ray's root lies across its rim rather than under it.
            if (corona != null) {
                canvas.drawCorona(orientation, distance, size, corona.raysAt(clockTime), corona.colour, tint.alpha)
            }
            if (eclipse != null && eclipse.sun == index) {
                drawEclipseCorona(canvas, sprite, eclipse, orientation, distance, clockTime)
            }
            if (adds && body.glare > 0.0f) {
                val isAMoon = body.phase != null
                val halo = body.glare * (if (isAMoon) MOON_HALO else GLARE_HALO) * rainBrightness
                val reach = if (isAMoon) MOON_HALO_REACH else SkyCanvas.ECLIPSE_REACH
                val disc = size * sprite.discShare
                canvas.drawEclipseCorona(orientation, distance, disc, plain.copy(alpha = 1.0f), halo, seed = index.toLong(), reach = reach)
            }
        }
    }

    /**
     * The sky laid over where a dimmed luminous body's disc stands, in [cover], before the body adds its light: a body
     * that adds so little would otherwise let the stars behind it through and read as a hole in the sky. Vanilla's
     * sprites carry no alpha, so their square disc is shaded as a plain quad; a sprite of a level's own covers by its
     * own alpha.
     */
    private fun coverBehind(
        canvas: SkyCanvas,
        sprite: Appearance.Sprite,
        angularSize: Float,
        shape: Identifier,
        orientation: Quaternionf,
        distance: Float,
        cover: Rgba,
    ) {
        if (sprite.discShare >= 1.0f) {
            canvas.drawBody(shape, orientation, distance, angularSize, cover, Rgba.CLEAR, emitsOwnLight = false, palette = null, glowStrength = 0.0f)
            return
        }
        val halfDisc = angularSize * sprite.discShare
        fun corner(across: Float, along: Float) = SkyCorner(Vector3f(across * halfDisc, distance, along * halfDisc).rotate(orientation), cover)
        canvas.drawShapes(listOf(SkyQuad(corner(-1.0f, -1.0f), corner(1.0f, -1.0f), corner(1.0f, 1.0f), corner(-1.0f, 1.0f))), SkyBlend.SHADE)
    }

    /** How strongly the stars show by the time a dimmed body's disc hides them wholly. */
    private const val STARS_A_DIM_DISC_HIDES_WHOLLY = 0.1f

    /**
     * The light the air lays over a body at [altitudeDegrees], at [strength] of its full measure.
     *
     * **Vanilla's own two colours**, so a level that repainted either gets a veil that matches what it
     * painted: the sky's colour straight up, where you look through the least air, carried toward the fog's
     * along the horizon, where you look through all of it and the fog colour already *is* what that looks
     * like. Getting this wrong shows as a moon the wrong colour rather than as a moon in the wrong place.
     */
    private fun airOver(camera: Camera, altitudeDegrees: Float, strength: Float): Rgba {
        val probe = camera.attributeProbe()
        // Whole ticks: both are keyframed over minutes, and a partial tick is not worth threading through
        // the canvas to smooth a colour that cannot be seen to step.
        val sky = Rgba.of(probe.getValue(EnvironmentAttributes.SKY_COLOR, WHOLE_TICK))
        val fog = Rgba.of(probe.getValue(EnvironmentAttributes.FOG_COLOR, WHOLE_TICK))
        return sky.lerp(fog, Airiness.airmassAt(altitudeDegrees)).copy(alpha = strength)
    }

    private const val WHOLE_TICK = 1.0f

    /** How strong the halo round a sun at full [CelestialBody.glare] is, against an eclipse's whole corona. */
    private const val GLARE_HALO = 0.8f

    /**
     * How strong the halo round a moon at full [CelestialBody.glare] is, and how many times farther than an eclipse's
     * corona it spreads: a moon is looked at full on, so its halo must be wider and stronger than a sun's to show.
     */
    private const val MOON_HALO = 2.0f
    private const val MOON_HALO_REACH = 3.0f

    /** How much of its light a body at full [CelestialBody.dimming] loses from its disc. */
    private const val DIMMEST_DISC = 0.65f

    /**
     * How much of an authored tint a **luminous** body actually adds to the sky (Jonah, 2026-08-09, walked:
     * "the sun is still coming out almost white rather than red giant red").
     *
     * **A luminous body is blended additively** — `RenderPipelines.CELESTIAL` carries
     * `BlendFunction.OVERLAY`, which is `(SRC_ALPHA, ONE)`, so what is drawn is *summed* onto the sky rather
     * than covering it. A saturated tint at full brightness therefore drives its strongest channel to one
     * while the sky's other two are already high, and the middle of the disc comes out white with the colour
     * surviving only at the rim.
     *
     * Dimming what is added is the lever: the sun contributes less, so its dominant channel saturates over
     * a smaller area and the hue holds across more of the disc.
     *
     * **Know its ceiling, because it has a hard one.** Addition cannot take the sky's green and blue *away*,
     * so against a bright daytime sky no amount of dimming yields a deep red — the best it can do is stop
     * the core clipping. A red giant reads properly against the dim sky such a star would actually give, and
     * a level that wants one should ask for both. If a body must be dark against a bright sky, the
     * answer is not here but the occluding pipeline (`Blaze3dSkyCanvas.OCCLUDING_BODY_PIPELINE`), which
     * covers instead of adding and costs the body its glow.
     */
    private const val LUMINOUS_ADDS = 0.55f

    /** A glow nothing pulses. */
    private const val FULL_STRENGTH = 1.0f

    /**
     * How far around its circle a body is, in `0.0..1.0`.
     *
     * **A body on vanilla's own path takes vanilla's own angle.** That is exact where reconstructing the
     * day curve would only be close, and it survives vanilla changing that curve — which it has, the sun's
     * schedule now being a timeline rather than a formula. Everything else turns on the level's clock.
     *
     * The angle is read at the real hour and not the one an Age's suns are lit at, which is
     * [co.voik.ephemeris.sky.LevelClock.forTrack]'s doing — a lit-as hour may leap and a position may not.
     */
    /**
     * Where the body is, rolled about the line of sight so its sprite lies level on the horizon: **the orientation
     * its sprite is drawn with**, which [SkyCanvas.drawBody] is given.
     *
     * Public so that what is drawn about a body — an outline, a cover, something hung beside it — lines up with
     * its square exactly, at [CelestialPath.distanceAt] and its sprite's own angular size.
     *
     * **The roll is read at the level's own clock even for a body taking vanilla's angle.** The two agree
     * where it matters: only vanilla's own great circle claims that angle, and such a path is level with no
     * roll at all at every tick, so there is nothing for the two clocks to disagree about.
     */
    fun facingOf(
        body: CelestialBody,
        clockTime: Long,
        sunAngle: Float,
        moonAngle: Float,
    ): Quaternionf {
        val alongPath = orientationOf(body, clockTime, sunAngle, moonAngle)
        return Quaternionf(alongPath).rotateY(body.path.levellingTurnAt(clockTime))
    }

    /**
     * Where [body] actually stands at [clockTime], as a unit direction — **the drawn position and not a
     * second reckoning of it**.
     *
     * Public because a bow is placed opposite a light and must be opposite the light the viewer can see: a
     * body on vanilla's path takes vanilla's own angle here, so anything reconstructing the position for
     * itself would sit a degree off whatever this drew. See [RainbowPainter].
     */
    fun directionOf(body: CelestialBody, clockTime: Long, sunAngle: Float, moonAngle: Float): Vector3f =
        orientationOf(body, clockTime, sunAngle, moonAngle).transform(Vector3f(0.0f, 1.0f, 0.0f))

    private fun orientationOf(
        body: CelestialBody,
        clockTime: Long,
        sunAngle: Float,
        moonAngle: Float,
    ): Quaternionf {
        val path = body.path
        val vanillasAngle = when (path.vanillas) {
            VanillasBody.SUN -> sunAngle
            VanillasBody.MOON -> moonAngle
            null -> return path.orientationAt(clockTime)
        }
        // Only an Orbit ever answers `vanillas`, and only its progress form can take vanilla's own angle.
        val circle = path as? Orbit ?: return path.orientationAt(clockTime)
        return circle.orientationAtProgress(vanillasAngle / FULL_TURN_RADIANS)
    }

    /**
     * Which of the body's shapes it is showing. A body with one shape never changes; vanilla's own moon
     * takes vanilla's phase, for the same reason its path does.
     */
    private fun shapeIndexOf(
        body: CelestialBody,
        sprite: Appearance.Sprite,
        clockTime: Long,
        moonPhase: MoonPhase,
        firstSun: CelestialPath?,
    ): Int {
        val step = when {
            body.path == Orbit.VANILLA_MOON -> moonPhase.index()
            else -> body.phase?.stepShownAt(clockTime, body.path, firstSun) ?: 0
        }
        return step.coerceIn(0, sprite.shapes.size - 1)
    }

    /**
     * Vanilla turns its sky about the world's ±X axis, reaching it with a quarter turn about the vertical
     * first. An [Orbit] carries that turn in its own ascending node, so this is only for the starfield,
     * which has no orbit.
     */
    private fun aroundVanillasAxis(angle: Float): Quaternionf = SkyTurn.byVanillasAxis(angle)
}
