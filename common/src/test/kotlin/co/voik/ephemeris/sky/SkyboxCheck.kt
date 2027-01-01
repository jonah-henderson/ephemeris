package co.voik.ephemeris.sky

import com.mojang.serialization.JsonOps
import io.kotest.core.spec.style.FunSpec
import net.minecraft.world.level.dimension.DimensionType

/** Whose sky it is once a look says what stands behind it, and that the client is told. */
class SkyboxCheck : FunSpec({

    fun behind(skybox: DimensionType.Skybox?) = SkySpec.VANILLA.copy(skybox = skybox)

    test("vanilla's own bodies are vanilla's to draw over its overworld sky and no other") {
        check(behind(null).isOrdinary) { "A sky that says nothing of its skybox was taken from vanilla" }
        check(behind(DimensionType.Skybox.OVERWORLD).isOrdinary) { "The overworld's own sky was taken from vanilla" }
        for (skybox in listOf(DimensionType.Skybox.END, DimensionType.Skybox.NONE)) {
            check(!behind(skybox).isOrdinary) { "A sun over the ${skybox.serializedName} skybox was left to vanilla, which hangs none there" }
        }
    }

    test("a look that names only a skybox says something") {
        check(LevelLook(SkySpec.VANILLA).saysNothing) { "An ordinary sky said something" }
        check(!LevelLook(behind(DimensionType.Skybox.OVERWORLD)).saysNothing) { "The overworld's sky, named, was lost" }
    }

    test("the skybox arrives at the client as it was sent") {
        for (skybox in DimensionType.Skybox.entries + null) {
            val written = SkySpec.CODEC.encodeStart(JsonOps.INSTANCE, behind(skybox)).getOrThrow()
            val read = SkySpec.CODEC.parse(JsonOps.INSTANCE, written).getOrThrow()
            check(read.skybox == skybox) { "The $skybox skybox arrived as ${read.skybox}" }
        }
    }
})
