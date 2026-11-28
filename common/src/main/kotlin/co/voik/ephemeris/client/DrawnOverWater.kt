package co.voik.ephemeris.client

import net.minecraft.client.renderer.rendertype.RenderType
import java.util.concurrent.ConcurrentHashMap

/**
 * Render types whose blended custom geometry is drawn after the level's translucent terrain rather than before it, so
 * water and stained glass behind it do not paint over it. Vanilla draws its translucent particles in the same place.
 *
 * Under classic transparency the translucent terrain is drawn after blended geometry and writes depth. So something
 * drawn there that writes no depth (light added to what is behind it, say) is covered by any water behind it. Drawn
 * after the terrain instead, it shows in front of the water; the cost is that the part of it behind a water surface,
 * seen from above, is hidden by that surface's depth. With improved transparency on, vanilla already draws both in one
 * sorted pass, so nothing changes.
 *
 * `SubmitNodeCollectionMixin` puts a submit on one of these render types in vanilla's after-terrain phase.
 */
object DrawnOverWater {

    private val renderTypes: MutableSet<RenderType> = ConcurrentHashMap.newKeySet()

    /** Has [renderType]'s custom geometry drawn after translucent terrain from now on, and gives it back. */
    fun add(renderType: RenderType): RenderType {
        renderTypes.add(renderType)
        return renderType
    }

    @JvmStatic
    fun isDrawnOverWater(renderType: RenderType): Boolean = renderType in renderTypes
}
