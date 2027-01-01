package co.voik.ephemeris.sky

import co.voik.ephemeris.Rgba
import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import net.minecraft.util.RandomSource
import net.minecraft.world.level.dimension.DimensionType
import net.minecraft.world.level.levelgen.XoroshiroRandomSource

/**
 * Everything a level's sky is, as data: its celestial bodies and its stars.
 *
 * **What crosses to the client**, and nothing here is a registry object — which is the whole reason a level
 * made at runtime can have a sky at all. See [LevelLookPayload].
 *
 * **Meant to be derived rather than stored**: [drawn] is a pure function, so a caller that keeps only the
 * seed rebuilds the same sky on every open. The codec exists to *send* a spec, not to persist one.
 */
data class SkySpec(
    val bodies: List<CelestialBody>,
    val stars: StarField,
    /** Overcast layers, outermost last, and empty for the great majority of skies that have none. */
    val decks: List<CloudDeck> = emptyList(),
    /** The curtain that stands in it on some nights, or null for the great majority that have none. */
    val aurora: Aurora? = null,
    /** The bow that stands opposite its light in the right weather, or null where nothing asked for one. */
    val rainbow: Rainbow? = null,
    /** How many times vanilla's speed its clouds drift at — nought holds them still. */
    val cloudPace: Float = ORDINARY_CLOUD_PACE,
    /** The shape of its vanilla clouds — how much, in what clumps, how large — or null for vanilla's own. */
    val cloudPattern: CloudPattern? = null,
    /** The level's own rings arching overhead, or null for the great majority that have none. */
    val planetaryRings: PlanetaryRings? = null,
    /**
     * What stands behind everything else here: the overworld's coloured dome, the End's own picture with its flashes, or
     * nothing but the fog. Null for whatever the level's dimension type says.
     */
    val skybox: DimensionType.Skybox? = null,
) {

    /**
     * Whether this is an ordinary sky — vanilla's sun, moon and stars, nothing added. The renderer declines
     * to draw one, so vanilla's own `renderSunMoonAndStars` runs and an unremarkable level gets vanilla's sky
     * exactly rather than an imitation of it.
     *
     * The star *seed* is deliberately not compared: a different arrangement of the same number of stars is
     * not something vanilla cannot draw. A star **reveal** is, so it counts — [decks] do not, because the
     * cloud renderer draws those and a level may have them over an otherwise unremarkable sky.
     *
     * **[aurora], [rainbow] and [planetaryRings] do not count either, and that is the point of drawing them on an overlay.**
     * Both are things vanilla cannot draw, and neither is a reason to take vanilla's sun and moon away from
     * a level that wanted neither changed: the overlay runs whether this renderer claimed the sky or
     * vanilla drew it, so an otherwise unremarkable sky keeps vanilla's own and gains a curtain or a bow.
     *
     * A [skybox] other than the overworld's does count: vanilla hangs a sun in front of no other.
     */
    val isOrdinary: Boolean
        get() {
            val bodiesAreVanillas = bodies == VANILLA.bodies
            val starsAreVanillas = stars.count == VANILLA.stars.count &&
                stars.reveal == null &&
                stars.glow == VANILLA.stars.glow &&
                stars.byDay == VANILLA.stars.byDay &&
                stars.tint == null &&
                stars.pace == StarField.VANILLAS_PACE &&
                stars.size == StarField.VANILLAS_SIZE
            val skyboxCarriesThem = skybox == null || skybox == DimensionType.Skybox.OVERWORLD
            return bodiesAreVanillas && starsAreVanillas && skyboxCarriesThem
        }

    /**
     * This sky in a line per body, for a command that reports one. Numbers and all — it is an instrument for
     * whoever is tuning a sky, not something a player is meant to read.
     */
    fun described(): List<String> = bodies.map { body ->
        val sprite = body.appearance as? Appearance.Sprite
        val kind = if (body.phase == null) "sun " else "moon"
        val size = sprite?.angularSize ?: 0.0f
        when (val path = body.path) {
            // A circle can be read back in the angles it was written in. Anything else cannot, so it is
            // described by what it *does* — which is what a reader wants of a shape they cannot picture.
            is Orbit -> {
                val direction = if (path.retrograde) " retrograde" else ""
                val days = path.periodTicks.toFloat() / Orbit.TICKS_PER_VANILLA_DAY
                // The node is drawn as a swing either side of vanilla's -90, so it can land outside a turn —
                // `-208°` rather than the `152°` that means the same thing. Rotations are modular so the
                // *value* is correct; only the read-out is confusing, so it is normalised here.
                val node = ((path.ascendingNodeDegrees % FULL_TURN) + FULL_TURN) % FULL_TURN
                "$kind tilt %+4.0f° node %3.0f° phase %3.0f° period %.2f days distance %.0f size %.0f%s".format(
                    path.inclinationDegrees, node, path.phaseDegrees, days, path.distance, size, direction,
                )
            }

            else -> {
                val days = path.periodTicks.toFloat() / Orbit.TICKS_PER_VANILLA_DAY
                val swing = path.swing()
                "$kind %s reaching %+4.0f°..%+4.0f° period %.2f days distance %.0f size %.0f".format(
                    path.kindKey, swing.lowest, swing.highest, days, path.distance, size,
                )
            }
        }
    } + decks.map { deck ->
        // Whether it has holes, because that is the whole difference between an overcast and vanilla's
        // scattered cloud — and the one thing about a deck that a report showing a correct one had no way
        // of contradicting when the client was drawing a different one.
        val cover = deck.texture?.let { "cut from $it" } ?: "unbroken"
        "deck height %.0f drift %.3f thickness %.0f %s".format(
            deck.height,
            deck.driftSpeed,
            deck.halfThickness * 2,
            cover,
        )
    } + listOfNotNull(
        // Crown first, which is the order it was written in and the order it is drawn in — a report that
        // said it the other way round would be the one place the three disagree.
        aurora?.let { curtain ->
            val ramp = curtain.colours.joinToString(" over ") { colour -> colour.packed().toUInt().toString(16) }
            "aurora %s ×%d glow %.2f breadth %.2f height %.2f on %.0f%% of nights bearing %.0f".format(
                ramp,
                curtain.curtains,
                curtain.glow,
                curtain.breadth,
                curtain.height,
                curtain.frequency * 100.0f,
                curtain.bearingDegrees,
            )
        },
        // Outermost first, likewise — the order it was written, reported and drawn in.
        rainbow?.let { bow ->
            val band = bow.colours.joinToString(" then ") { colour -> colour.packed().toUInt().toString(16) }
            val second = if (bow.secondary) " with a second bow" else ""
            "rainbow %s radius %.0f width %.1f glow %.2f needing %.0f%% rain on %.0f%% of days%s".format(
                band,
                bow.radiusDegrees,
                bow.widthDegrees,
                bow.glow,
                bow.needsRain * 100.0f,
                bow.frequency * 100.0f,
                second,
            )
        },
        planetaryRings?.let { rings ->
            "planetary rings %08x glow %.2f from %.2f to %.2f radii at latitude %.0f density %.2f bearing %.0f, crown at %.0f°".format(
                rings.colour.packed(),
                rings.glow,
                rings.innerRadius,
                rings.outerRadius,
                rings.latitudeDegrees,
                rings.density,
                rings.bearingDegrees,
                rings.crownAltitudeDegrees(rings.outerRadius),
            )
        },
        skybox?.let { "behind it all, the ${it.serializedName} skybox" },
        "stars ${stars.count}" + (if (stars.glow == ORDINARY_STAR_GLOW) "" else
            " burning %.2f times vanilla's".format(stars.glow)) +
            (stars.tint?.let { " tinted %.2f %.2f %.2f".format(it.red, it.green, it.blue) } ?: ""),
        stars.reveal?.let { "— hidden below %.0f, fully shown above %.0f".format(it.hiddenBelow, it.fullyShownAbove) },
        "— an ordinary sky, so vanilla draws this one and we stay out of it".takeIf { isOrdinary },
    )

    companion object {
        /** Vanilla's own sun, spelled once so [drawn] and [VANILLA] cannot disagree about it. */
        private val VANILLA_SUN_BODY = CelestialBody(Orbit.VANILLA_SUN, sun(Rgba.WHITE, VANILLA_SUN_SIZE))

        /**
         * Vanilla's own moon: the same orbit as the sun, half a turn behind it, cycling its eight phases over
         * eight days — which is `moonPhase(dayTime) = dayTime / 24000 % 8`, said as a period.
         */
        private val VANILLA_MOON = CelestialBody(
            Orbit.VANILLA_MOON,
            moon(Rgba.WHITE, VANILLA_MOON_SIZE),
            PhaseCycle(
                periodTicks = Orbit.TICKS_PER_VANILLA_DAY * PhaseCycle.VANILLA_PHASES,
                offsetTicks = 0,
                steps = Appearance.MOON_SHAPES.size,
            ),
            // A moon is a body, not a light: it hides what is behind it. Safe now that the sky baked into
            // vanilla's sprite is cropped away — see `Blending.COVERS` and `Blaze3dSkyCanvas.keptOf`.
            blending = Blending.COVERS,
        )

        /** An ordinary sky: one sun on vanilla's own orbit, one moon opposite it, vanilla's star count. */
        val VANILLA = SkySpec(
            bodies = listOf(VANILLA_SUN_BODY, VANILLA_MOON),
            stars = StarField(VANILLA_STAR_COUNT, seed = 0L),
        )

        val CODEC: Codec<SkySpec> = RecordCodecBuilder.create { instance ->
            instance.group(
                CelestialBody.CODEC.listOf().fieldOf("bodies").forGetter(SkySpec::bodies),
                StarField.CODEC.fieldOf("stars").forGetter(SkySpec::stars),
                CloudDeck.CODEC.listOf().optionalFieldOf("decks", emptyList()).forGetter(SkySpec::decks),
                Aurora.CODEC.optionalFieldOf("aurora")
                    .forGetter { spec -> java.util.Optional.ofNullable(spec.aurora) },
                Rainbow.CODEC.optionalFieldOf("rainbow")
                    .forGetter { spec -> java.util.Optional.ofNullable(spec.rainbow) },
                Codec.FLOAT.optionalFieldOf("cloud_pace", ORDINARY_CLOUD_PACE).forGetter(SkySpec::cloudPace),
                CloudPattern.CODEC.optionalFieldOf("cloud_pattern").forGetter { java.util.Optional.ofNullable(it.cloudPattern) },
                PlanetaryRings.CODEC.optionalFieldOf("planetary_rings")
                    .forGetter { spec -> java.util.Optional.ofNullable(spec.planetaryRings) },
                DimensionType.Skybox.CODEC.optionalFieldOf("skybox")
                    .forGetter { spec -> java.util.Optional.ofNullable(spec.skybox) },
            ).apply(instance) { bodies, stars, decks, aurora, rainbow, cloudPace, cloudPattern, rings, skybox ->
                SkySpec(
                    bodies, stars, decks, aurora.orElse(null), rainbow.orElse(null), cloudPace, cloudPattern.orElse(null),
                    rings.orElse(null), skybox.orElse(null),
                )
            }
        }

        /**
         * The sky a level gets, drawn from its seed — **the caller names the character and the seed decides
         * the specifics**, so two levels asking for the same thing at different seeds differ.
         *
         * Counts arrive as plain integers rather than as whatever the caller graded them from, which is what
         * lets this be checked offline.
         *
         * **The first sun is exactly vanilla's**, and that is load-bearing: the lightmap still runs on
         * `DimensionType.timeOfDay`, so a primary sun off that schedule would leave noon bright with the
         * sun to one side. `SkyCheck` holds it.
         *
         * [spread] is how far the extra bodies wander from that first orbit — 0 puts them all in vanilla's
         * plane at different phases, 1 scatters their inclinations across the sky.
         */
        fun drawn(
            suns: Int,
            moons: Int,
            starCount: Int,
            spread: Float,
            seed: Long,
            sunSize: Float = VANILLA_SUN_SIZE,
            sunColour: Rgba? = null,
            starGlow: Float = ORDINARY_STAR_GLOW,
        ): SkySpec {
            val random = XoroshiroRandomSource(seed xor SKY_SALT)
            val bodies = mutableListOf<CelestialBody>()

            // Said of the star this world goes round rather than of its spare bodies, so it reaches the
            // first sun too — and where nothing said either, the first sun stays vanilla's exactly.
            val sunWasAskedFor = sunColour != null || sunSize != VANILLA_SUN_SIZE
            repeat(suns.coerceAtLeast(0)) { index ->
                bodies += if (index == 0 && !sunWasAskedFor) {
                    VANILLA_SUN_BODY
                } else if (index == 0) {
                    CelestialBody(Orbit.VANILLA_SUN, sun(sunColour ?: Rgba.WHITE, sunSize))
                } else {
                    CelestialBody(
                        wanderingOrbit(random, spread, SUN_PERIOD_SPREAD, SUN_BAND),
                        // A drawn tint spreads a sky's spare suns apart; a written one is what they all are.
                        sun(sunColour ?: sunTint(random), sized(random, sunSize, SUN_SIZE_VARIANCE)),
                    )
                }
            }

            repeat(moons.coerceAtLeast(0)) { index ->
                if (index == 0) {
                    bodies += VANILLA_MOON
                    return@repeat
                }
                bodies += CelestialBody(
                    wanderingOrbit(random, spread, MOON_PERIOD_SPREAD, MOON_BAND),
                    moon(moonTint(random), sized(random, VANILLA_MOON_SIZE, MOON_SIZE_VARIANCE)),
                    PhaseCycle(
                        periodTicks = Orbit.TICKS_PER_VANILLA_DAY * random.nextIntBetweenInclusive(2, LONGEST_PHASE_DAYS),
                        offsetTicks = random.nextInt(Orbit.TICKS_PER_VANILLA_DAY),
                        // Vanilla has eight moon shapes, so a cycle through them has eight steps. Held by
                        // `SkyCheck`, because a mismatch would index past the last sprite.
                        steps = Appearance.MOON_SHAPES.size,
                        // The first moon keeps the game's month, which slimes read; the rest are lit by the sun.
                        litBySun = true,
                    ),
                    blending = Blending.COVERS,
                )
            }

            // Drawn even when the count is zero, so that "no stars" and "stars we happened to draw none of"
            // cannot be confused — the count is the statement, the seed is only how it is arranged.
            val stars = StarField(starCount.coerceAtLeast(0), random.nextLong(), glow = starGlow)
            return SkySpec(bodies, stars)
        }

        /**
         * An orbit that departs from vanilla's by [spread].
         *
         * **Inclination, ascending node and period all scale with it, not inclination alone.** A random
         * ascending node rotates an untilted plane about the vertical, so gating only the inclination gave
         * "shared" several visibly distinct great circles; unequal periods drift apart over a longer
         * timescale. At `spread 0` all three collapse onto vanilla's orbit and only the *phase* stays
         * random, which strings the bodies along one arc like beads.
         *
         * [band] is the range of radii this kind of body may take. Distance varies regardless of spread,
         * because two bodies at one radius flicker against each other on draw order — the sky pass runs with
         * depth writes off, so there is no z-buffer to separate them.
         */
        private fun wanderingOrbit(
            random: RandomSource,
            spread: Float,
            periodSpread: Float,
            band: ClosedFloatingPointRange<Float>,
        ): Orbit {
            val period = Orbit.TICKS_PER_VANILLA_DAY * (1.0f + symmetric(random) * periodSpread * spread)
            return Orbit(
                inclinationDegrees = symmetric(random) * spread * WIDEST_INCLINATION,
                ascendingNodeDegrees = Orbit.VANILLA_SUN.ascendingNodeDegrees +
                    symmetric(random) * spread * WIDEST_NODE_SWING,
                phaseDegrees = random.nextFloat() * FULL_TURN,
                periodTicks = period.toInt().coerceAtLeast(SHORTEST_PERIOD),
                // Rare, and never on the primary sun, which never reaches this function. Not gated by spread:
                // a body going the other way around a *shared* path is one of the better things this can do.
                retrograde = random.nextFloat() < RETROGRADE_CHANCE,
                distance = band.start + random.nextFloat() * (band.endInclusive - band.start),
            )
        }

        /**
         * Vanilla's sun sprite, tinted. One shape, so no phases — a sun does not wane.
         */
        private fun sun(tint: Rgba, size: Float) = Appearance.Sprite(tint, size, Appearance.SUN_SHAPES)

        /**
         * Vanilla's eight moon shapes, tinted, so a phase can pick one.
         */
        private fun moon(tint: Rgba, size: Float) = Appearance.Sprite(tint, size, Appearance.MOON_SHAPES)

        private fun sized(random: RandomSource, base: Float, variance: Float): Float =
            base * (1.0f + symmetric(random) * variance)

        /** Warm: white through to a deep amber. */
        private fun sunTint(random: RandomSource): Rgba =
            Rgba.WHITE.lerp(EMBER, random.nextFloat())

        /** Cool: white through to a pale blue. */
        private fun moonTint(random: RandomSource): Rgba =
            Rgba.WHITE.lerp(FROST, random.nextFloat())

        /** A value in `-1.0..1.0`, so a variance reads as "either side of" rather than "up to". */
        private fun symmetric(random: RandomSource): Float = random.nextFloat() * 2.0f - 1.0f

        private const val SKY_SALT = 0x5C1E_7A5EL

        /** Vanilla's own half-extents, so the ordinary case is spelled rather than approximated. */
        const val VANILLA_SUN_SIZE = 30.0f
        const val VANILLA_MOON_SIZE = 20.0f

        /**
         * How many stars vanilla actually shows, which is **not** the 1500 its code names: it samples a cube
         * and drops every point outside the unit ball, so a little over half survive. Ours are placed rather
         * than rejected, so asking for 1500 gave a sky twice as crowded as the one it was copying.
         */
        const val VANILLA_STAR_COUNT = 780

        /** Vanilla's own, and what [StarField.glow] is a multiple of. */
        const val ORDINARY_STAR_GLOW = 1.0f

        /** Vanilla's own cloud drift, and what [cloudPace] is a multiple of. */
        const val ORDINARY_CLOUD_PACE = 1.0f

        private const val FULL_TURN = 360.0f
        private const val WIDEST_INCLINATION = 85.0f

        /** Half a turn either side, so the widest spread reaches every compass heading. */
        private const val WIDEST_NODE_SWING = 180.0f
        private const val SUN_PERIOD_SPREAD = 0.4f
        private const val MOON_PERIOD_SPREAD = 0.8f
        private const val SHORTEST_PERIOD = 2000
        private const val LONGEST_PHASE_DAYS = 12
        private const val RETROGRADE_CHANCE = 0.2f
        /**
         * Moons orbit inside every sun and suns outside every moon, so a moon always passes in front.
         * Bodies are drawn farthest first, which is what makes that ordering mean anything — and it is
         * where an eclipse would hook in, ordering being the only tool the depthless sky pass has.
         */
        private val SUN_BAND = 100.0f..108.0f
        private val MOON_BAND = 88.0f..96.0f
        private const val SUN_SIZE_VARIANCE = 0.35f
        private const val MOON_SIZE_VARIANCE = 0.45f

        private val EMBER = Rgba(1.0f, 0.55f, 0.25f)
        private val FROST = Rgba(0.72f, 0.82f, 1.0f)
    }
}

/**
 * The stars, as a count and an arrangement seed. Zero is "no stars", which is a thing a caller may ask for;
 * the seed is per level, so two levels with the same number still get different constellations.
 *
 * Brightness is absent because a replacement renderer owns it outright — `ClientLevel.getStarBrightness` is
 * read only by `LevelRenderer.renderSky`, which such a renderer replaces entirely.
 */
data class StarField(
    val count: Int,
    val seed: Long,
    /**
     * The height band the stars fade in across, or null for a field that is simply always there.
     *
     * Present only where a sky hides its stars behind something, such as an overcast you have to climb above.
     */
    val reveal: StarReveal? = null,
    /**
     * How brightly the field burns, against vanilla's own — [SkySpec.ORDINARY_STAR_GLOW] being vanilla's.
     *
     * A separate fact from how many there are and from how far into its night the level is: a sky may have
     * vanilla's count at vanilla's hour and still be one whose stars blaze. **Not the way to make a field
     * fainter** — a thin sky is a sparse one, and that is [count]'s to say.
     *
     * The sky pass blends `(SRC_ALPHA, ONE)`, so what is added goes as the *square* of the brightness a
     * field is drawn at: doubling this quadruples the light it lays on the sky.
     */
    val glow: Float = SkySpec.ORDINARY_STAR_GLOW,
    /**
     * How much of its midnight brightness the field keeps through the day, from none to all of it — a floor
     * under the night's own curve, so the stars are never fainter at midnight than they would have been.
     */
    val byDay: Float = NONE_BY_DAY,
    /** A colour every star's light is multiplied by, or null for their own whites. */
    val tint: Rgba? = null,
    /**
     * How fast the field wheels against vanilla's, which turns with the day: nought holds it where it is, and the
     * stars then no longer keep step with the sun.
     */
    val pace: Float = VANILLAS_PACE,
    /** How many times its own size each star is drawn. */
    val size: Float = VANILLAS_SIZE,
) {
    companion object {
        val CODEC: Codec<StarField> = RecordCodecBuilder.create { instance ->
            instance.group(
                Codec.INT.fieldOf("count").forGetter(StarField::count),
                Codec.LONG.fieldOf("seed").forGetter(StarField::seed),
                StarReveal.CODEC.optionalFieldOf("reveal")
                    .forGetter { field -> java.util.Optional.ofNullable(field.reveal) },
                Codec.FLOAT.optionalFieldOf("glow", SkySpec.ORDINARY_STAR_GLOW).forGetter(StarField::glow),
                Codec.FLOAT.optionalFieldOf("by_day", NONE_BY_DAY).forGetter(StarField::byDay),
                Rgba.CODEC.optionalFieldOf("tint").forGetter { field -> java.util.Optional.ofNullable(field.tint) },
                Codec.FLOAT.optionalFieldOf("pace", VANILLAS_PACE).forGetter(StarField::pace),
                Codec.FLOAT.optionalFieldOf("size", VANILLAS_SIZE).forGetter(StarField::size),
            ).apply(instance) { count, seed, reveal, glow, byDay, tint, pace, size ->
                StarField(count, seed, reveal.orElse(null), glow, byDay, tint.orElse(null), pace, size)
            }
        }

        const val NONE_BY_DAY = 0.0f
        const val VANILLAS_PACE = 1.0f
        const val VANILLAS_SIZE = 1.0f
    }
}
