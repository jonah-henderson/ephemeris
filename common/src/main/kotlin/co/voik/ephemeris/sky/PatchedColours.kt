package co.voik.ephemeris.sky

import co.voik.ephemeris.Rgba
import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import kotlin.math.floor
import kotlin.math.sin
import net.minecraft.util.ExtraCodecs

/**
 * What a level paints its grass, its leaves or a kind of block: a single colour, or several laid over the ground in irregular
 * patches about [PATCH_WIDTH] blocks across, each patch one of them. Everything painted the same [colours] by the same
 * [seed] shares its patches, so two kinds of tree in one grove agree.
 */
data class PatchedColours(val colours: List<Rgba>, val seed: Long = 0L) {
    constructor(everywhere: Rgba) : this(listOf(everywhere))

    init {
        require(colours.isNotEmpty()) { "painted no colour at all" }
    }

    /** The colour at ([x], [z]). Pure, and cheap enough to ask of every leaf as a chunk is built. */
    fun at(x: Int, z: Int): Rgba {
        if (colours.size == 1) return colours.single()
        val wanderingX = x + BEND * sin(z / BEND_LENGTH) + SMALL_BEND * sin(z / SMALL_BEND_LENGTH)
        val wanderingZ = z + BEND * sin(x / BEND_LENGTH) + SMALL_BEND * sin(x / SMALL_BEND_LENGTH)
        return colours[Math.floorMod(patchNearest(wanderingX / PATCH_WIDTH, wanderingZ / PATCH_WIDTH), colours.size)]
    }

    /** The number drawn for the patch whose middle is nearest, in patches: one middle stands somewhere in each square of a grid. */
    private fun patchNearest(x: Double, z: Double): Int {
        val squareX = floor(x).toInt()
        val squareZ = floor(z).toInt()
        var nearest = Double.MAX_VALUE
        var drawn = 0L
        for (aroundX in squareX - 1..squareX + 1) for (aroundZ in squareZ - 1..squareZ + 1) {
            val here = scrambled(seed xor scrambled(aroundX.toLong() shl Int.SIZE_BITS xor (aroundZ.toLong() and LOW_HALF)))
            val awayX = aroundX + fractionOf(here) - x
            val awayZ = aroundZ + fractionOf(here ushr FRACTION_BITS) - z
            val away = awayX * awayX + awayZ * awayZ
            if (away < nearest) {
                nearest = away
                drawn = here
            }
        }
        return (drawn ushr (FRACTION_BITS * 2)).toInt()
    }

    private fun fractionOf(bits: Long): Double = (bits and FRACTION_MASK) / (FRACTION_MASK + 1).toDouble()

    companion object {
        /** About how far across a patch is, in blocks: a grove of a few trees. */
        const val PATCH_WIDTH = 28.0

        val CODEC: Codec<PatchedColours> = RecordCodecBuilder.create { instance ->
            instance.group(
                ExtraCodecs.nonEmptyList(Rgba.CODEC.listOf()).fieldOf("colours").forGetter(PatchedColours::colours),
                Codec.LONG.optionalFieldOf("seed", 0L).forGetter(PatchedColours::seed),
            ).apply(instance, ::PatchedColours)
        }

        // How far a patch's edge wanders and over what length, so that it is no straight line between two middles.
        private const val BEND = 4.0
        private const val BEND_LENGTH = 9.0
        private const val SMALL_BEND = 1.5
        private const val SMALL_BEND_LENGTH = 2.7

        private const val FRACTION_BITS = 20
        private const val FRACTION_MASK = (1L shl FRACTION_BITS) - 1
        private const val LOW_HALF = 0xFFFF_FFFFL

        /** SplitMix64's finisher: neighbouring numbers come out unrelated. */
        private fun scrambled(bits: Long): Long {
            val once = (bits xor (bits ushr 30)) * -0x40a7b892e31b1a47L
            val twice = (once xor (once ushr 27)) * -0x6b2fb644ecceee15L
            return twice xor (twice ushr 31)
        }
    }
}
