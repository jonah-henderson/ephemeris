package co.voik.ephemeris.sky

import co.voik.ephemeris.Rgba
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.dimension.DimensionType

/**
 * What each level looks like, as this client has been told.
 *
 * **This is the middle rung of three, and the one that makes "bring your own transport" possible.** Below it
 * is `LevelRendering`, where a caller draws whatever they like and this vocabulary is not involved at all.
 * Above it is the library's own sync, which fills this in for you. Here, a caller keeps the vocabulary —
 * suns, moons, starfields, cloud decks — and supplies the appearance themselves, from their own packet,
 * their own config, or a rule of their own.
 *
 * **The client cannot derive any of this**, which is the whole reason the rung exists. `DimensionType`'s
 * stream codec writes registry ids only, so a level made at runtime cannot carry its appearance in the join
 * packet; registries freeze at startup and runtime levels do not exist yet. Plain data on a channel can, and
 * something has to put it here.
 *
 * **In `common` despite being client-only state**, because both loaders' receivers write here and two caches
 * could disagree.
 */
object LevelLooks {

    /**
     * **Concurrent, because the tints are read off the render thread.** Everything else here is asked once
     * a frame by a renderer; a ground tint is asked while a chunk section is being compiled, on whichever
     * worker took it. A plain map read against a write from the network thread is a race with no symptom
     * until it has one.
     */
    private val looks = java.util.concurrent.ConcurrentHashMap<ResourceKey<Level>, LevelLook>()

    /**
     * How [dimension] looks, or **null** where nobody has said.
     *
     * Null means *unanswered*, not *ordinary*: the first frames of a connection genuinely have no answer,
     * and a renderer that conflated the two would make a dropped packet look like a decision.
     */
    fun of(dimension: ResourceKey<Level>): LevelLook? = looks[dimension]

    /**
     * Record what a level looks like, **replacing** any earlier answer for it.
     *
     * Replacing rather than merging is deliberate: a level whose description is rewritten gets a new
     * appearance, and a store keeping the first answer would show the old one until the client restarted.
     * It is also why renderers read this every frame rather than registering per dimension — Fabric's own
     * registry is `putIfAbsent` with no removal.
     */
    fun remember(dimension: ResourceKey<Level>, look: LevelLook) {
        val before = looks.put(dimension, look)
        // The same answer again changes nothing a client baked, and rebuilding every chunk mesh for it is a blink.
        if (before != look) whenTold(dimension)
    }

    /**
     * Told whenever a level's answer changes, so a client can drop whatever it baked from the old one.
     *
     * **A slot rather than a call, because this file is common and the baking is not.** Chunk meshes and
     * tint caches are the client's, and reaching for `Minecraft` from a class a server also loads is how a
     * dedicated server ends up trying to resolve a client class. The client sets this in its own init.
     */
    var whenTold: (ResourceKey<Level>) -> Unit = {}

    /** Everything a payload said, which is what a loader's receiver hands over and all it has to do. */
    fun remember(payload: LevelLookPayload) {
        for (entry in payload.looks) remember(entry.dimension, entry.look)
    }

    /**
     * Forgotten on disconnect, because these keys mean nothing on the next server and an id can be reused.
     * Keeping them would let one world's sky appear in another's.
     */
    fun forgetAll() = looks.clear()

    /**
     * How [level] looks, **as the side asking was told**.
     *
     * A server fills `LevelAppearance` and never this; a client fills this and never that. So one call
     * answers on both, and the shared code that needs an appearance — the day and night rules, which run on
     * a server and are read on a client — needs no test for which side it is on.
     *
     * **Asked of the level rather than of its key**, because in single player both stores live in one JVM
     * and reading whichever is filled hands a client the *server's* answer. The two are allowed to differ:
     * a client told something directly — `LevelLookPreview`, or a consumer filling this rung from its own
     * packet — was told it on purpose, and every rule that reads a look on the client must follow it.
     */
    fun anywhere(level: Level): LevelLook? =
        if (level.isClientSide) of(level.dimension()) else LevelAppearance.of(level.dimension())
}

/**
 * Everything about how one level looks — its sky, and the air the eye sees through.
 *
 * Both halves ride together because they are the same fact: what a client should show for that level. Split
 * in two they would be two messages, two codecs, and two chances to disagree about one place.
 */
data class LevelLook(
    val sky: SkySpec,
    /** The air over the whole level. */
    val air: Look = Look.NOTHING,
    /** And any corner of it painted differently — keyed by biome. */
    val corners: Map<Identifier, Look> = emptyMap(),
    /** What this sky is allowed to decide about the level under it, and how it paints the horizon. */
    val rules: SkyRules = SkyRules.DEFAULT,
    /**
     * **Another world's air, which this level's starts from** — null for a level that starts from its own.
     *
     * A runtime level wears a `DimensionType` written before it existed, so a level built to *feel* like
     * one of vanilla's cannot wear that one's: our roofed type is worn by every roofed level, and baking
     * the nether's fog distances into it would give them to all of them. Naming the world instead costs one
     * identifier and keeps every number vanilla's own.
     *
     * **A floor under everything else here.** Whatever this look says wins; this fills what it leaves
     * unsaid. Applying it is the consumer's — the library carries it because this is what crosses.
     */
    val airFrom: ResourceKey<DimensionType>? = null,
    /**
     * Post effects the whole level is seen through, every frame, by id (`ephemeris:monochrome`) — the GUI
     * stays as it is. Applied on the client through vanilla's own list of the player's post effects.
     */
    val filters: List<Identifier> = emptyList(),
    /** How its rain falls and sounds. */
    val rain: RainLook = RainLook(),
    /** Which way its air moves, which its clouds drift along and its rain leans with. */
    val wind: Wind = Wind.STILL,
    /** Which of its colours turn round the colour wheel over time, each on its own cycle. */
    val cycles: ColourCycles = ColourCycles.NONE,
    /** The colours its creatures are drawn in. */
    val creatures: CreatureColours = CreatureColours.NONE,
    /**
     * The colour or colours of a block, by its id, that this level paints it — for a block whose model takes a tint and
     * whose tint asks ([blockTint]). A block's own tint stands wherever this says nothing about it.
     */
    val blocks: Map<Identifier, PatchedColours> = emptyMap(),
) {
    /** The colour this level paints [block] standing at ([x], [z]), or null where it leaves the block's own. */
    fun blockTint(block: Identifier, x: Int, z: Int): Rgba? = blocks[block]?.at(x, z)

    /** Where everything stands at [dayTime]. Pure, so both sides get the same answer without asking. */
    fun readAt(dayTime: Long): SkyReading = SkyReading.of(sky, dayTime)

    /** Whether this says anything at all, so a renderer can decline cheaply. */
    val saysNothing: Boolean
        get() = sky.isOrdinary && sky.skybox == null && air.saysNothing && corners.isEmpty() && sky.decks.isEmpty() && airFrom == null &&
            filters.isEmpty() && rain.isOrdinary && sky.cloudPace == SkySpec.ORDINARY_CLOUD_PACE && sky.cloudPattern == null &&
            wind.isStill &&
            cycles.isNone && creatures.isNone && blocks.isEmpty()

    companion object {
        /** The filter this library ships: the level drained of colour, to its own brightness. */
        val MONOCHROME: Identifier = Identifier.fromNamespaceAndPath("ephemeris", "monochrome")
    }
}
