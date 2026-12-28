package co.voik.ephemeris.sky

import co.voik.ephemeris.Rgba
import com.mojang.serialization.JsonOps
import io.kotest.core.spec.style.FunSpec

/** That a block painted several colours takes them in patches, a fair share each, and arrives as it was sent. */
class PatchedColoursCheck : FunSpec({

    val red = Rgba(0.8f, 0.1f, 0.1f)
    val gold = Rgba(0.9f, 0.7f, 0.1f)
    val blue = Rgba(0.1f, 0.2f, 0.9f)
    val side = 0..<1200

    test("each colour has a fair share of the ground, in patches rather than speckles") {
        val painted = PatchedColours(listOf(red, gold, blue), seed = 42L)
        val ground = side.map { x -> side.map { z -> painted.at(x - 600, z - 600) } }
        for (colour in painted.colours) {
            val share = ground.sumOf { row -> row.count { it == colour } } / (side.count() * side.count()).toDouble()
            check(share in 0.27..0.40) { "$colour covers $share of the ground, where a third was its share" }
        }
        val unlikeTheNext = ground.sumOf { row -> row.zipWithNext().count { (one, next) -> one != next } } / (side.count() * side.count()).toDouble()
        check(unlikeTheNext in 0.01..0.06) { "$unlikeTheNext of blocks differ from the next, so the patches are the wrong size" }
    }

    test("another seed lays other patches, and one colour is everywhere") {
        val one = PatchedColours(listOf(red, gold), seed = 1L)
        val other = one.copy(seed = 2L)
        check(side.any { one.at(it, it) != other.at(it, it) }) { "two seeds laid the same patches" }
        check(side.all { PatchedColours(listOf(red)).at(it, -it) == red }) { "a single colour was not everywhere" }
    }

    test("it arrives as it was sent") {
        val sent = PatchedColours(listOf(red, gold), seed = -9L)
        val written = PatchedColours.CODEC.encodeStart(JsonOps.INSTANCE, sent).getOrThrow()
        check(PatchedColours.CODEC.parse(JsonOps.INSTANCE, written).getOrThrow() == sent) { "it changed on the way" }
    }
})
