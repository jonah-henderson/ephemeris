package co.voik.ephemeris.sky

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder

/**
 * How a level's rain falls and sounds, as shares of vanilla's: [pace] of the speed every streak falls at, and
 * [pitch] of the pitch its patter is played at. Snow is left as it is, or where [snows] is false never falls: nothing
 * does, wherever a biome is cold enough for it.
 */
data class RainLook(val pace: Float = ORDINARY, val pitch: Float = ORDINARY, val snows: Boolean = true) {

    val isOrdinary: Boolean get() = pace == ORDINARY && pitch == ORDINARY && snows

    companion object {
        const val ORDINARY = 1.0f

        val CODEC: Codec<RainLook> = RecordCodecBuilder.create { instance ->
            instance.group(
                Codec.FLOAT.optionalFieldOf("pace", ORDINARY).forGetter(RainLook::pace),
                Codec.FLOAT.optionalFieldOf("pitch", ORDINARY).forGetter(RainLook::pitch),
                Codec.BOOL.optionalFieldOf("snows", true).forGetter(RainLook::snows),
            ).apply(instance, ::RainLook)
        }
    }
}
