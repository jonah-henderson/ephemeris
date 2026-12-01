package co.voik.ephemeris.client

import co.voik.ephemeris.Rgba
import co.voik.ephemeris.RuntimeLevelLog
import co.voik.ephemeris.Sphere
import co.voik.ephemeris.sky.Aurora
import co.voik.ephemeris.sky.CloudDeck
import co.voik.ephemeris.sky.Corona
import co.voik.ephemeris.sky.HorizonFan
import co.voik.ephemeris.sky.Palette
import co.voik.ephemeris.sky.Rainbow
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.cos
import kotlin.math.sin
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.pipeline.BindGroupLayout
import com.mojang.renderpearl.api.pipeline.BlendFunction
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.DepthStencilState
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.pipeline.UniformType
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.MappableRingBuffer
import net.minecraft.client.renderer.BindGroupLayouts
import net.minecraft.client.renderer.RenderPipelines
import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.data.AtlasIds
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector2f
import org.joml.Vector3f
import org.joml.Vector3fc
import org.joml.Vector4f
import org.joml.Vector4fc
import java.util.Optional
import java.util.OptionalDouble
import java.util.Random

/**
 * The one implementation of [SkyCanvas], drawing through Blaze3D. In `common` rather than per loader,
 * because Blaze3D is vanilla's; nothing server-side may reach this class.
 *
 * Geometry is built once into a [GpuBuffer] and a draw is a [RenderPass] whose pipeline carries the blend
 * and depth state, so each shape here is one static buffer drawn under a per-instance transform.
 *
 * Bodies borrow vanilla's `CELESTIAL`, whose `BlendFunction.OVERLAY` is what makes a sun read as light
 * rather than a pasted circle. Stars and cloud decks have pipelines of ours — see [STARFIELD_PIPELINE]
 * and [CLOUD_DECK_PIPELINE] for what each buys.
 */
object Blaze3dSkyCanvas : SkyCanvas {

    /**
     * The namespace the pipelines and shaders are registered under — **the library's own, not a consumer's**.
     *
     * Ephemeris ships these four shaders and nothing else. Every *texture* it draws is vanilla's, so a
     * consumer that supplies none still gets a sun and a moon, and one that supplies its own names them in
     * `Appearance.Sprite.shapes` without this file knowing.
     */
    private const val NAMESPACE = "ephemeris"


    /** A body is one quad: four corners, drawn as two triangles off the shared quad index buffer. */
    private const val QUAD_VERTICES = 4
    private const val QUAD_INDICES = 6

    /**
     * A body's quad, with the sprite's atlas coordinates baked in — and remembered, because a resource
     * reload re-stitches the atlas and a sprite that moved would otherwise keep drawing from where it used
     * to be.
     */
    private data class BodyQuad(val buffer: GpuBuffer, val u0: Float, val v0: Float, val u1: Float, val v1: Float) {
        fun wasBakedFrom(sprite: TextureAtlasSprite): Boolean =
            u0 == sprite.u0 && v0 == sprite.v0 && u1 == sprite.u1 && v1 == sprite.v1
    }

    private val bodyQuads = mutableMapOf<Pair<Identifier, Kept>, BodyQuad>()

    /** A field's geometry and how many indices it takes to draw, keyed by the field that asked for it. */
    private data class Starfield(val buffer: GpuBuffer, val indexCount: Int)

    /**
     * Built star fields, keyed by seed and count so two Ages that asked for the same field share one.
     * Never cleared: a field is one buffer and a player visits a bounded number of Ages, so eviction
     * bookkeeping would cost more than the memory it saves.
     */
    private val starfields = mutableMapOf<Triple<Long, Int, Float>, Starfield>()

    private const val STAR_DISTANCE = 100.0

    /** Vanilla's own half-extents at its own distance, so a star reads as one of vanilla's. */
    private const val MIN_STAR_SIZE = 0.15
    private const val STAR_SIZE_VARIATION = 0.10
    private const val FULL_CIRCLE_RADIANS = 2.0 * Math.PI

    /**
     * Stars vary along a warm→cool axis, each twinkling at its own phase and rate.
     *
     * Both ends sit near white and the dip is shallow, because vanilla's stars are white and undimmed and
     * this is meant to be a colour a second look finds rather than one the sky is made of.
     */
    private val WARM_STAR = Rgba(1.0f, 0.94f, 0.86f)
    private val COOL_STAR = Rgba(0.87f, 0.92f, 1.0f)
    private const val STAR_TWINKLE_DIP = 0.55f
    private const val SLOWEST_TWINKLE_RATE = 0.04f

    /**
     * Rates are whole multiples of [SLOWEST_TWINKLE_RATE] rather than anything in a range, so that one
     * period exists at which every star completes a whole number of cycles and the time can be wrapped.
     * Phases stay continuous, and they are what the eye reads anyway.
     */
    private const val TWINKLE_RATES = 3

    /**
     * The stars have a pipeline of ours rather than borrowing `RenderPipelines.STARS`, which is
     * `POSITION`-only and whose shader writes one flat colour for the whole field — no per-star tint and
     * no twinkle. Blend and depth match vanilla's.
     */
    /**
     * The one vertex buffer every pipeline here binds. 26.2 numbers vertex bindings, where the old
     * `withVertexFormat` took the single format it assumed.
     */
    private const val ONLY_VERTEX_BINDING = 0

    /** A sky is drawn once, not instanced — what 26.2's draw calls now ask for explicitly. */
    private const val ONE_INSTANCE = 1
    private const val FROM_THE_FIRST_INSTANCE = 0

    /**
     * 26.2's draw calls are `vkCmdDraw` and `vkCmdDrawIndexed` verbatim, so the **count leads** and the
     * offsets follow it — where 26.1 took `(baseVertex, firstIndex, indexCount, instanceCount)`, the offsets
     * first. A call left in the old order asks for a count of zero and draws nothing, silently.
     */
    private const val FROM_THE_FIRST_VERTEX = 0
    private const val FROM_THE_FIRST_INDEX = 0

    /** Every buffer here is drawn from its own start, so no index is displaced. */
    private const val NO_VERTEX_OFFSET = 0

    private val STARFIELD_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/starfield"))
        .withVertexShader(Identifier.fromNamespaceAndPath(NAMESPACE, "starfield"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "starfield"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withUniform("StarfieldInfo", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.OVERLAY))
        // Culling defaults to on, and `Sphere.tangentQuad` does not promise a winding.
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_TEX_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /** Where the twinkle may wrap without jumping — see [TWINKLE_RATES]. */
    private const val TWINKLE_PERIOD = FULL_CIRCLE_RADIANS / SLOWEST_TWINKLE_RATE

    private val starfieldInfo: MappableRingBuffer by lazy {
        MappableRingBuffer(
            { "Ephemeris starfield UBO" },
            GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_MAP_WRITE,
            STARFIELD_INFO_BYTES,
        )
    }

    /** One `vec4`, matching `StarfieldInfo` in the shaders. */
    private const val STARFIELD_INFO_BYTES = 4 * Float.SIZE_BYTES

    /**
     * Needs no registration: Blaze3D compiles a pipeline on first use, reading shaders through
     * `ShaderManager`, which scans `shaders/` across every namespace. Registering would only buy preloading.
     *
     * Depth is written, or looking down through the upper deck shows everything below it.
     */
    private val CLOUD_DECK_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/cloud_deck"))
        .withVertexShader(Identifier.fromNamespaceAndPath(NAMESPACE, "cloud_deck"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "cloud_deck"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withUniform("DeckInfo", UniformType.UNIFORM_BUFFER)
                // **Declared, where vanilla's own sky pipelines do not declare it** — a deck stands in the
                // world at a height of its own, so what you are looking *through* to reach it is a real
                // distance and the fog is entitled to eat it. Vanilla's `CLOUDS_SNIPPET` carries this for the
                // same reason; it is only the sun, moon, stars and sunset fan that vanilla leaves unfogged,
                // and `SkyThroughFog` answers those by declining to draw them at all. That answer cannot
                // serve here: a deck's distance varies across itself, so it has to fade rather than vanish.
                .withUniform("Fog", UniformType.UNIFORM_BUFFER)
                // The picture the deck is cut from. Declared even though a solid deck ignores it — one
                // pipeline that sometimes skips a sample beats two that each carry their own copy of the roil.
                .withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT))
        .withDepthStencilState(DepthStencilState.DEFAULT)
        // The viewer stands inside the slab as often as outside it, so neither face may be dropped.
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * For a body asking to **cover** rather than add — `Blending.COVERS`.
     *
     * Vanilla's `CELESTIAL` blends additively, so an overlap brightens instead of hiding; this is the same
     * pipeline with a translucent blend, which lets one body hide another behind it.
     *
     * **It needs a sprite with an alpha channel, and vanilla's have none** — theirs are indexed with no
     * `tRNS`, two thirds opaque near-black, which additive blending never reveals and this paints straight
     * over the sky. That is why nothing reaches this by default; see `Blending`.
     */
    private val OCCLUDING_BODY_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/occluding_body"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_tex"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/position_tex"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT))
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_TEX)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * For a body drawn through a [Palette]: each texel looked up by its brightness in `Sampler1`, the
     * palette baked into a row.
     *
     * **Premultiplied**, which is what lets one draw both cover and add. What the palette gives is the light
     * a texel puts out and how much of the sky behind it hides, so a black disc that hides everything and a
     * glow that hides nothing come from the same pass.
     */
    private val RECOLOURED_BODY_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/recoloured_body"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_tex"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "recoloured_body"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("Sampler1", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_TEX)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * The curtain's own pipeline. Additive, like the stars, because an aurora is light laid on the sky
     * rather than a sheet hung in front of it; and depth is left alone, so it sits in the sky pass and the
     * terrain drawn afterwards hides whatever stands in front of it.
     */
    private val AURORA_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/aurora"))
        .withVertexShader(Identifier.fromNamespaceAndPath(NAMESPACE, "aurora"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "aurora"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withUniform("AuroraInfo", UniformType.UNIFORM_BUFFER)
                // The colour ramp, built per ramp rather than shipped — see [rampOf].
                .withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.OVERLAY))
        // The viewer is inside the band, and the grid below promises no winding.
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_TEX)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * The curtain's canvas: a flat unit grid, standing in three dimensions by the vertex shader.
     *
     * **The mesh carries no world position at all**, which is what lets one static buffer serve every
     * curtain at every distance and lets the fold cost no rebuild. Where a sheet stands — how far off, how
     * long, how high — is uniforms, and `aurora.vsh` puts it there.
     *
     * **A sheet at a real distance, not a band painted on the dome.** A curtain is a thin vertical wall
     * standing between 100 and 300 kilometres up and tens to hundreds of kilometres away, and drawing it as
     * one buys three things a dome band cannot have at any price: an arc that runs from horizon to horizon
     * through however much sky its distance gives it; the foreshortening that makes a far arc a low ribbon
     * and a near one fill the view; and the **corona** — parallel rays along near-vertical field lines,
     * converging overhead by nothing but perspective, the way railway lines do.
     */
    private const val AURORA_ALONG = 96
    private const val AURORA_UP = 10
    private const val AURORA_QUADS = AURORA_ALONG * AURORA_UP
    private const val AURORA_INDICES = AURORA_QUADS * QUAD_INDICES

    /**
     * Where the light is made, in kilometres.
     *
     * Measured, not chosen: green oxygen emits between 100 and 150km and red oxygen between 200 and 300,
     * and the sharp lower border of an auroral form sits at about 105. So a sheet from 100 to 300 is the
     * real extent, and it is why the ramp's green belongs low and its red high.
     */
    private const val LOWEST_KM = 100.0f

    /**
     * How far the tallest rays reach.
     *
     * Red oxygen emits to 300km and beyond in a strong display, and the point of going to the top of that
     * range is that the height is the whole illusion: a sheet that only reaches 300 looks like a ribbon
     * somebody hung, where one climbing past 400 reads as something hundreds of kilometres tall.
     */
    private const val HIGHEST_KM = 430.0f

    /** Half the length of an arc, in kilometres, before [Aurora.breadth] scales it. */
    private const val LONGEST_ARC_KM = 900.0f

    /**
     * How far off the nearest and furthest curtains stand, in kilometres.
     *
     * **This is what spreads them over the whole sky.** Distance is what decides how high an arc rides:
     * one at 40km is nearly overhead and one at 800km lies along the horizon, so a display at several
     * distances fills the dome from the zenith down — which is how a real one is arranged, arcs stacked in
     * the poleward direction rather than fanned around the compass.
     */
    private const val NEAREST_ARC_KM = 35.0f
    private const val FURTHEST_ARC_KM = 700.0f

    /** How far a sheet snakes sideways, in kilometres. Real folds are bends in the ground track. */
    private const val SNAKE_KM = 85.0f

    /**
     * How far the crown leans past the hem, in kilometres.
     *
     * The field lines a curtain stands along dip about seventy-eight degrees from horizontal up here, so
     * three hundred kilometres of height carries the top some seventy sideways. It is the difference
     * between a sheet and a flat extrusion of a curve.
     */
    private const val LEAN_KM = 70.0f

    /**
     * Where time wraps, in the units the shaders read it in.
     *
     * **A round thousand rather than a multiple of π**, and that is the whole difference between waves and
     * noise. Sines wanted a period that completed a whole number of turns; a tiling noise field wants one
     * that is a whole number of *cells* at every rate anything walks through it. Every rate in
     * `aurora.vsh` and `aurora.fsh` is a thousandth, so all of them divide this exactly and the field comes
     * round seamlessly — where a field that did not tile would snap the fold on the wrap.
     */
    private const val AURORA_TIME_WRAP = 1000.0

    /** How fast the fold travels. Slow: an aurora moves at the pace of something very far away. */
    private const val AURORA_DRIFT = 0.02

    /**
     * How fast a column's own brightness surges and dies, against everything else.
     *
     * **Much faster, and deliberately.** The rest of this moves the *shape*, so the whole form slid about
     * like one object however finely it was folded. A real display flickers where it stands, and it is that
     * rather than the drift which makes it look alive (Jonah, 2026-08-30, walked).
     */
    private const val AURORA_FLARE_RATE = 0.4f

    /** How fine the vertical rays are. Higher is more of them. */
    private const val AURORA_RAY_FINENESS = 220.0f

    /**
     * How far apart two curtains are dealt in phase, in radians.
     *
     * Not a fraction of a turn, so no two of them ever come round to breathe together however long anybody
     * watches.
     */
    private const val CURTAINS_APART = 2.1

    /** The rates the curtains swell at, in hundredths that share no factor, so the two seldom swell together. */
    private const val SLOW_SWELL = 0.03
    private const val SLOWER_SWELL = 0.07

    /** Above 1, so a curtain spends more of its time faint than bright and the sky is rarely full. */
    private const val SWELL_PEAKINESS = 1.7

    /**
     * How far apart their bearings lean, in degrees.
     *
     * Small: real arcs are very nearly parallel, being circles about one distant pole. Enough only that
     * several of them are not one ruled line repeated.
     */
    private const val BETWEEN_CURTAINS = 4.0f

    /** How many more curtains an agitated display hangs at full agitation, and the most it ever hangs. */
    private const val AGITATED_EXTRA_CURTAINS = 10
    private const val MOST_AGITATED_CURTAINS = Aurora.MOST_CURTAINS + AGITATED_EXTRA_CURTAINS

    /** How agitated a display is by the time its last extra curtain has come in. */
    private const val ALL_EXTRAS_IN_BY = 0.6f

    /** The planet's radius, in kilometres, whose curve sinks an agitated display's furthest curtains: Earth's. */
    private const val PLANET_RADIUS_KM = 6371.0f

    /** How much further off an agitated display's furthest curtain stands, and how much longer its arcs run for it. */
    private const val AGITATED_FARTHER = 1.0f
    private const val LONGER_WITH_DISTANCE = 1.0f

    /** How much of a curtain's dying away an agitated display takes back, so more of the sky stays lit. */
    private const val AGITATED_STEADINESS = 0.6f

    /** How much harder an agitated display's curtains snake, and how much longer they run, at full agitation. */
    private const val AGITATED_SNAKING = 1.5f
    private const val AGITATED_LENGTHENING = 1.5f

    /**
     * How fast the streaks of an agitated display fall, against the fold's clock. **A whole number**, so the fall
     * wraps exactly where the fold does and `aurora.fsh`'s field tiles across it.
     */
    private const val FALL_RATE = 2.0

    /** How much shorter a later arc may be than the first, so they are not clones. */
    private const val CURTAIN_VARIANCE = 0.35f

    /** An irrational-ish step, so the variation does not repeat every few curtains. */
    private const val CURTAIN_STRIDE = 0.618f

    /** Four `vec4`s, matching `AuroraInfo` in the shaders. */
    private const val AURORA_INFO_BYTES = 5 * 4 * Float.SIZE_BYTES

    /**
     * How many steps the ramp is baked into.
     *
     * **Interpolated here rather than by the sampler**, which is what makes any number of colours free: the
     * stops are blended into this many pixels on the way in, so the shader takes one fetch and never loops,
     * and nothing depends on how a `GpuSampler` was configured.
     */
    private const val RAMP_STEPS = 128

    /**
     * Ramps already baked, keyed by the colours they were baked from.
     *
     * Never cleared, on the same argument as [starfields]: a ramp is one small texture, a player visits a
     * bounded number of levels, and eviction bookkeeping would cost more than the memory it saves. Unlike
     * [bodyQuads] there is nothing here to go stale — a ramp is built from the level's own data rather than
     * cut from an atlas that a resource reload re-stitches.
     */
    private val ramps = mutableMapOf<List<Rgba>, DynamicTexture>()

    /** Palettes already baked, on [ramps]' argument. */
    private val paletteRamps = mutableMapOf<Palette, DynamicTexture>()

    /**
     * How many brightnesses a palette is baked at: one per level a texel's channel can hold, so every
     * colour of a sprite lands on a step of its own.
     */
    private const val PALETTE_STEPS = 256

    /**
     * **One ring per curtain**, each turned once a curtain is drawn. A ring is vanilla's three buffers, and a single
     * ring turned per curtain came back round on a buffer the same frame had written once a display showed more than
     * three curtains, which the GPU refuses to wait on. A ring per curtain holds a whole display a frame, and a second
     * one drawn over it, such as another mod's.
     */
    private val auroraInfo: List<MappableRingBuffer> by lazy {
        List(MOST_AGITATED_CURTAINS) { curtain ->
            MappableRingBuffer(
                { "Ephemeris aurora UBO, curtain $curtain" },
                GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_MAP_WRITE,
                AURORA_INFO_BYTES,
            )
        }
    }

    private var curtainBuffer: GpuBuffer? = null

    /** Said once. A frame that cannot draw is very likely every frame, and a log per frame helps nobody. */
    private var saidTheTargetWasEmpty = false

    /** Half the slab's width. Beyond this the deck simply ends, which is why it is walled. */
    private const val DECK_RADIUS = 512.0f

    /** See the note in [drawCloudDeck]: half a block, to keep a deck out of a block face's plane. */
    private const val DECK_LIFT = 0.5

    /**
     * Where the drift may wrap without jumping: the roil's four sines have time coefficients 1, 0.9, 1.4
     * and 0.7, and `20π` is the smallest period all of them complete together.
     */
    private const val ROIL_PERIOD = 20.0 * Math.PI

    /** Six faces, so the slab is closed rather than a pair of floating sheets. */
    private const val SLAB_QUADS = 6
    private const val SLAB_INDICES = SLAB_QUADS * QUAD_INDICES

    /** Vanilla's own cloud shading: the top lit, the underside darkest, the walls between. */
    private const val TOP_BRIGHTNESS = 1.0f
    private const val BOTTOM_BRIGHTNESS = 0.72f
    private const val SIDE_BRIGHTNESS = 0.84f

    private val deckInfo: MappableRingBuffer by lazy {
        MappableRingBuffer(
            { "Ephemeris cloud deck UBO" },
            GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_MAP_WRITE,
            DECK_INFO_BYTES,
        )
    }

    /** Four `vec4`s, matching `DeckInfo` in the shaders. */
    private const val DECK_INFO_BYTES = 5 * 4 * Float.SIZE_BYTES

    private var slabBuffer: GpuBuffer? = null

    override fun drawDome(tint: Rgba) =
        drawDisc(skyDisc(), tint, lift = 0.0f, label = "Ephemeris sky dome")

    // **Lifted, and that is vanilla's own oddity rather than a rounding of ours.** The disc is built at -16
    // and then translated 12 back up, which leaves it four blocks under the eye — near enough to read as
    // "the world ends here" and far enough not to clip the camera.
    override fun drawUnderside(tint: Rgba) =
        drawDisc(voidDisc(), tint, lift = VOID_DISC_LIFT, label = "Ephemeris sky underside")

    /**
     * One of the two discs, tinted through the transform uniform.
     *
     * The colour rides in `DynamicTransforms` rather than in the vertices, which is what lets one buffer
     * serve every sky: the mesh is positions and nothing else, and a level's colour is a uniform write.
     */
    private fun drawDisc(mesh: GpuBuffer, tint: Rgba, lift: Float, label: String) {
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        if (lift != 0.0f) modelViewStack.translate(0.0f, lift, 0.0f)
        // `modelViewNow` rather than the live stack — see there for what sharing a slice costs.
        val transforms = RenderSystem.getDynamicUniforms()
            .writeTransform(modelViewNow(), Vector4f(tint.red, tint.green, tint.blue, tint.alpha))
        renderPass(label)?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.SKY))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, mesh.slice())
            pass.draw(DOME_VERTICES, ONE_INSTANCE, FROM_THE_FIRST_VERTEX, FROM_THE_FIRST_INSTANCE)
        }
        modelViewStack.popMatrix()
    }

    private fun skyDisc(): GpuBuffer = overheadDisc ?: buildDisc(DOME_HEIGHT, "Ephemeris sky disc").also {
        overheadDisc = it
    }

    private fun voidDisc(): GpuBuffer = undersideDisc ?: buildDisc(-DOME_HEIGHT, "Ephemeris void disc").also {
        undersideDisc = it
    }

    /**
     * A disc at [y]: its centre, then a ring of rim vertices, as a triangle fan. Vanilla's `buildSkyDisc`,
     * rebuilt because its buffers are private to `SkyRenderer`.
     *
     * **The radius takes the sign of [y], which is not decoration.** It mirrors the rim in x, reversing the
     * fan's winding, so the disc below faces down as the disc above faces up — one builder for both, where
     * writing the loop twice would have been two chances to get a facing wrong.
     *
     * Built once and kept: nothing about it depends on the frame.
     */
    private fun buildDisc(y: Float, label: String): GpuBuffer {
        val vertexSize = DefaultVertexFormat.POSITION.vertexSize
        ByteBufferBuilder.exactlySized(DOME_VERTICES * vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.TRIANGLE_FAN, DefaultVertexFormat.POSITION)
            val radius = Math.signum(y) * DOME_RADIUS
            builder.addVertex(0.0f, y, 0.0f)
            var degrees = -HALF_TURN_DEGREES
            while (degrees <= HALF_TURN_DEGREES) {
                val radians = (degrees * Mth.DEG_TO_RAD).toDouble()
                builder.addVertex(radius * Mth.cos(radians), y, DOME_RADIUS * Mth.sin(radians))
                degrees += DOME_SEGMENT_DEGREES
            }
            builder.buildOrThrow().use { mesh ->
                return RenderSystem.getDevice()
                    .createBuffer({ label }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    private var overheadDisc: GpuBuffer? = null
    private var undersideDisc: GpuBuffer? = null

    /** Vanilla's own numbers for the two discs, which is why they are not round. */
    private const val DOME_RADIUS = 512.0f
    private const val DOME_HEIGHT = 16.0f
    private const val VOID_DISC_LIFT = 12.0f
    private const val DOME_SEGMENT_DEGREES = 45
    private const val HALF_TURN_DEGREES = 180

    /** The centre, plus a rim vertex every [DOME_SEGMENT_DEGREES] from -180 to 180 inclusive. */
    private const val DOME_VERTICES = 1 + (2 * HALF_TURN_DEGREES / DOME_SEGMENT_DEGREES) + 1

    override fun drawHorizonGlow(bearingDegrees: Float, tint: Rgba) {
        if (tint.alpha <= FAINTEST_GLOW) return

        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        // Vanilla's own sequence, with one substitution: it stands the fan up out of the ground and then
        // turns it to face the light. The turn is `HorizonFan.turnFor`, which is *not* the bearing — see
        // there for why standing the fan up carries its centre to the far side, and what it looks like when
        // that is missed.
        modelViewStack.rotate(Quaternionf().rotateX(Math.toRadians(HorizonFan.STAND_IT_UP.toDouble()).toFloat()))
        modelViewStack.rotate(
            Quaternionf().rotateZ(Math.toRadians(HorizonFan.turnFor(bearingDegrees).toDouble()).toFloat()),
        )
        // Vanilla flattens the fan by its own alpha so a weak glow is a thin band rather than a faint wide
        // one. Keeping that means a distant sun's light hugs the horizon instead of washing the whole sky.
        // And as tall as the level is told it stands, as vanilla's own fan is — see `LevelRendering.horizonHeight`.
        val height = LevelRendering.horizonHeightFor(
            OffscreenLevelRender.levelBeingDrawn(),
            OffscreenLevelRender.cameraBeingDrawnFrom(),
        )
        modelViewStack.scale(1.0f, 1.0f, tint.alpha * height)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(tint.red, tint.green, tint.blue, tint.alpha),
            Vector3f(),
            Matrix4f(),
        )

        renderPass("Ephemeris horizon glow")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.SUNRISE_SUNSET))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, horizonFan().slice())
            pass.draw(GLOW_FAN_VERTICES, ONE_INSTANCE, FROM_THE_FIRST_VERTEX, FROM_THE_FIRST_INSTANCE)
        }
        modelViewStack.popMatrix()
    }

    /**
     * The glow's mesh: a bright point overhead of the horizon with a ring of transparent vertices around it,
     * as a triangle fan — vanilla's own shape, rebuilt because its buffer is private to its `SkyRenderer`.
     *
     * Built once and kept. The colour lives in the transform uniform rather than the vertices, which is what
     * lets one buffer serve every sun in the sky.
     */
    private fun horizonFan(): GpuBuffer = glowFan ?: buildGlowFan().also { glowFan = it }

    private fun buildGlowFan(): GpuBuffer {
        val vertexSize = DefaultVertexFormat.POSITION_COLOR.vertexSize
        ByteBufferBuilder.exactlySized(GLOW_FAN_VERTICES * vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.TRIANGLE_FAN, DefaultVertexFormat.POSITION_COLOR)
            builder.addVertex(0.0f, GLOW_CENTRE_HEIGHT, 0.0f).setColor(-1)
            for (step in 0..GLOW_FAN_STEPS) {
                val angle = step * (Math.PI * 2.0).toFloat() / GLOW_FAN_STEPS
                val sin = Math.sin(angle.toDouble()).toFloat()
                val cos = Math.cos(angle.toDouble()).toFloat()
                builder.addVertex(sin * GLOW_RADIUS, cos * GLOW_RADIUS, -cos * GLOW_DEPTH).setColor(0x00FFFFFF)
            }
            builder.buildOrThrow().use { mesh ->
                return RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris horizon glow fan" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    private var glowFan: GpuBuffer? = null

    /** Vanilla's own numbers for the fan, which is why they are not round. */
    private const val GLOW_FAN_STEPS = 16
    private const val GLOW_FAN_VERTICES = 18
    private const val GLOW_CENTRE_HEIGHT = 100.0f
    private const val GLOW_RADIUS = 120.0f
    private const val GLOW_DEPTH = 40.0f


    /** Below this a glow is not worth a draw call; vanilla declines at the same point. */
    private const val FAINTEST_GLOW = 0.001f

    override fun drawBody(
        shape: Identifier,
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        tint: Rgba,
        veil: Rgba,
        emitsOwnLight: Boolean,
        palette: Palette?,
        glowStrength: Float,
    ) {
        // A palette maps the sprite's black to nothing, so the whole sprite is drawn and nothing is cropped.
        if (palette != null) {
            drawRecolouredQuad(shape, palette, orientation, distance, angularSize, tint.alpha, glowStrength)
            if (veil.alpha > VEIL_WORTH_DRAWING) {
                drawVeilQuad(WHOLE_SPRITE, orientation, distance, angularSize, veil)
            }
            return
        }
        val kept = keptOf(shape)
        // **A cropped body is drawn twice, because its two parts are different things.** Vanilla paints a
        // glow around its moon, radially, out to three times the disc's own radius — light, which adds. The
        // disc is a body, which covers. Cropping alone would throw the glow away and leave a small hard
        // moon; adding alone cannot hide a sun behind it.
        //
        // The glow goes first and the disc lands on top, so the disc's own brightness is not counted twice
        // and whatever was behind it — a sun, another moon — is hidden by the pass that covers.
        if (!emitsOwnLight && kept != WHOLE_SPRITE) {
            drawOneQuad(shape, WHOLE_SPRITE, orientation, distance, angularSize, tint.dimmed(GLOWS), true)
        }
        drawOneQuad(shape, kept, orientation, distance, angularSize, tint, emitsOwnLight)
        // **And the air's own light on top of it**, which is what pales a covering body by day without
        // making it see-through. A plain quad the body's size, added: `RenderPipelines.STARS` is exactly
        // that shader — a position in and `ColorModulator` out — so no pipeline of ours is needed.
        if (veil.alpha > VEIL_WORTH_DRAWING) {
            drawVeilQuad(kept, orientation, distance, angularSize, veil)
        }
    }

    /** Below this the air over a body is not worth a draw of its own. */
    private const val VEIL_WORTH_DRAWING = 0.002f

    /**
     * A bare quad of light, which is [drawVeilQuad]'s geometry on an **adding** pipeline.
     *
     * The two are nearly the same draw and mean opposite things, which is the whole reason this exists
     * separately: a veil is light laid *over* something and blends, where this is light with nothing
     * behind it and must **add**. Drawn on `RenderPipelines.STARS` it came out looking mixed into the sky
     * rather than shining out of it (Jonah, walked) — `BlendFunction.OVERLAY` cannot make anything
     * brighter than what it is drawn against, which is what "glowing" means.
     *
     * **A core and a halo**, because one quad reads as a shape and two read as a light. The halo is much
     * wider and much fainter, and adding puts the two together into a falloff rather than a disc with a
     * ring round it.
     */
    override fun drawGlow(orientation: Quaternionf, distance: Float, angularSize: Float, tint: Rgba) {
        if (tint.alpha <= VEIL_WORTH_DRAWING) return
        drawGlowQuad(orientation, distance, angularSize * HALO_SPREAD, tint.dimmed(HALO_STRENGTH))
        drawGlowQuad(orientation, distance, angularSize, tint)
    }

    /**
     * The same shape a great many times over, in one pass.
     *
     * The colour moves from the transform uniform into the vertices, which is the whole difference: a
     * uniform is per draw, so a hundred differently-lit glows would be a hundred draws. Everything else —
     * the core, the halo, the adding — is [drawGlow]'s.
     */
    override fun drawGlows(glows: List<Glow>) {
        val worthDrawing = glows.filter { it.tint.alpha > VEIL_WORTH_DRAWING }
        if (worthDrawing.isEmpty()) return
        val format = DefaultVertexFormat.POSITION_COLOR
        val quads = worthDrawing.size * QUADS_PER_GLOW
        ByteBufferBuilder.exactlySized(quads * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            for (glow in worthDrawing) {
                addGlowQuad(builder, glow, glow.angularSize * HALO_SPREAD, glow.tint.dimmed(HALO_STRENGTH))
                addGlowQuad(builder, glow, glow.angularSize, glow.tint)
            }
            builder.buildOrThrow().use { mesh ->
                // **Closed here, where the immediate buffer it replaces was vanilla's to recycle.** 26.2
                // took the upload off `VertexFormat`, and what stands in its place allocates, so a glow
                // drawn every frame would leak a buffer a frame without this.
                RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris glow mesh" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
                    .use { vertices -> drawGlowMesh(vertices, quads * QUAD_INDICES) }
            }
        }
    }

    /**
     * The caller's own quads, in one submission: every corner pushed out to [SHAPE_DISTANCE] along its direction,
     * coloured by its own colour except through the starfield, which reads none.
     */
    override fun drawShapes(quads: List<SkyQuad>, blend: SkyBlend) {
        val mesh = shapeMeshOf(quads, blend) ?: return
        mesh.use { renderPass("Ephemeris sky shapes")?.use { pass -> drawShapeMesh(pass, it) } }
    }

    /**
     * Uploads [groups] now, while no pass is open, for [drawStagedShapes] to draw into one that may be —
     * vanilla's own sky pass, which it opens before its bodies and hands nobody.
     */
    fun stageShapes(groups: List<SkyShapes>) {
        releaseStagedShapes()
        groups.mapNotNullTo(staged) { shapeMeshOf(it.quads, it.blend) }
    }

    /** Draws what [stageShapes] uploaded, into the pass lent (see [lending]) or one of its own. */
    fun drawStagedShapes() {
        if (staged.isEmpty()) return
        val lent = lentPass
        if (lent != null) {
            staged.forEach { drawShapeMesh(lent, it) }
            return
        }
        renderPass("Ephemeris sky backdrop")?.use { pass -> staged.forEach { drawShapeMesh(pass, it) } }
    }

    fun releaseStagedShapes() {
        staged.forEach { it.close() }
        staged.clear()
    }

    private val staged = mutableListOf<ShapeMesh>()

    /** Shapes uploaded and waiting to be drawn: their vertices, how many indices they take, and their blend. */
    private class ShapeMesh(val vertices: GpuBuffer, val indices: Int, val blend: SkyBlend) : AutoCloseable {
        override fun close() = vertices.close()
    }

    /**
     * [quads] uploaded, every corner pushed out to [SHAPE_DISTANCE] along its direction and coloured by its own
     * colour except through the starfield, which reads none. Null for no quads.
     */
    private fun shapeMeshOf(quads: List<SkyQuad>, blend: SkyBlend): ShapeMesh? {
        if (quads.isEmpty()) return null
        // As `readyCloudDeck` does: a texture not yet loaded is uploaded on first ask, which a pass forbids.
        if (blend == SkyBlend.STARFIELD) starfieldTextures()
        val coloured = blend != SkyBlend.STARFIELD
        val format = if (coloured) DefaultVertexFormat.POSITION_COLOR else DefaultVertexFormat.POSITION
        return ByteBufferBuilder.exactlySized(quads.size * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            val at = Vector3f()
            for (quad in quads) {
                for (corner in quad.corners) {
                    corner.direction.normalize(SHAPE_DISTANCE, at)
                    val vertex = builder.addVertex(at.x, at.y, at.z)
                    if (coloured) vertex.setColor(corner.colour.red, corner.colour.green, corner.colour.blue, corner.colour.alpha)
                }
            }
            builder.buildOrThrow().use { mesh ->
                // Closed by whoever holds the mesh, for the reason `drawGlows` gives: what stands in for
                // vanilla's upload allocates.
                val vertices = RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris sky shapes" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
                ShapeMesh(vertices, quads.size * QUAD_INDICES, blend)
            }
        }
    }

    private fun drawShapeMesh(pass: RenderPass, mesh: ShapeMesh) {
        val transforms = RenderSystem.getDynamicUniforms().writeTransform(modelViewNow(), UNTOUCHED, Vector3f(), Matrix4f())
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        val pipeline = when (mesh.blend) {
            SkyBlend.LIGHT -> GLOWS_PIPELINE
            SkyBlend.SHADE -> SHADE_PIPELINE
            SkyBlend.STARFIELD -> PORTAL_PIPELINE
        }
        pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline))
        RenderSystem.bindDefaultUniforms(pass)
        pass.setUniform("DynamicTransforms", transforms)
        if (mesh.blend == SkyBlend.STARFIELD) {
            val (sky, portal) = starfieldTextures()
            pass.setUniform("Sampler0", sky.textureView, sky.sampler)
            pass.setUniform("Sampler1", portal.textureView, portal.sampler)
        }
        pass.setVertexBuffer(ONLY_VERTEX_BINDING, mesh.vertices.slice())
        pass.setIndexBuffer(quadIndices.getBuffer(mesh.indices), quadIndices.type())
        pass.drawIndexed(mesh.indices, ONE_INSTANCE, FROM_THE_FIRST_INDEX, NO_VERTEX_OFFSET, FROM_THE_FIRST_INSTANCE)
    }

    /** The End's sky and portal pictures the starfield is drawn from, loaded on first ask. */
    private fun starfieldTextures(): Pair<AbstractTexture, AbstractTexture> {
        val textures = Minecraft.getInstance().textureManager
        return textures.getTexture(END_SKY) to textures.getTexture(END_PORTAL)
    }

    /** How far off a caller's shapes hang — where the sky's bodies do. */
    private const val SHAPE_DISTANCE = 100.0f

    private val END_SKY = Identifier.withDefaultNamespace("textures/environment/end_sky.png")
    private val END_PORTAL = Identifier.withDefaultNamespace("textures/entity/end_portal/end_portal.png")

    /** [GLOWS_PIPELINE] laid over the sky by alpha rather than added to it, so a shape can darken what is behind. */
    private val SHADE_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/sky_shade"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_color"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/position_color"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT))
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * Vanilla's End portal — its own shaders, layers and textures, read in screen space so any shape shows the same
     * field — **without its depth**, which would leave a hole in the sky that hid the land beyond it.
     */
    private val PORTAL_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/sky_portal"))
        .withBindGroupLayout(BindGroupLayouts.GLOBALS)
        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        .withBindGroupLayout(BindGroupLayouts.FOG)
        .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER1)
        .withVertexShader(Identifier.withDefaultNamespace("core/rendertype_end_portal"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/rendertype_end_portal"))
        .withShaderDefine("PORTAL_LAYERS", VANILLAS_PORTAL_LAYERS)
        .withColorTargetState(ColorTargetState.DEFAULT)
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /** As many layers as vanilla's End portal draws. */
    private const val VANILLAS_PORTAL_LAYERS = 15

    /**
     * Each streamer a thin wedge in the body's own plane, from just inside the rim out to its length,
     * [colour] at its root and nothing at its tip, in one submission.
     */
    override fun drawCorona(
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        rays: List<Corona.Ray>,
        colour: Rgba,
        fade: Float,
    ) {
        val worthDrawing = rays.filter { it.strength * fade > VEIL_WORTH_DRAWING }
        if (worthDrawing.isEmpty()) return
        val format = DefaultVertexFormat.POSITION_COLOR
        ByteBufferBuilder.exactlySized(worthDrawing.size * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            for (ray in worthDrawing) {
                // Premultiplied, so the hiding fades with the light.
                val strength = ray.strength * fade
                val root = Rgba(colour.red * strength, colour.green * strength, colour.blue * strength, colour.alpha * strength)
                addRay(builder, orientation, distance, angularSize, ray, root)
            }
            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris corona mesh" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
                    .use { vertices -> drawCoronaMesh(vertices, worthDrawing.size * QUAD_INDICES) }
            }
        }
    }

    /** One ray: two corners at its root either side of its bearing, and both of the others at its tip. */
    private fun addRay(
        builder: BufferBuilder,
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        ray: Corona.Ray,
        root: Rgba,
    ) {
        val bearing = ray.turn * FULL_TURN_RADIANS
        val halfWidth = RAY_HALF_WIDTH / RAY_ROOT
        fun corner(radius: Float, aside: Float, tint: Rgba) {
            val angle = bearing + aside
            val across = cos(angle) * radius * angularSize
            val along = sin(angle) * radius * angularSize
            val at = orientation.transform(Vector3f(across, distance, along))
            builder.addVertex(at.x, at.y, at.z).setColor(tint.red, tint.green, tint.blue, tint.alpha)
        }
        val tip = RAY_ROOT + ray.length
        corner(RAY_ROOT, -halfWidth, root)
        corner(RAY_ROOT, halfWidth, root)
        corner(tip, 0.0f, Rgba.CLEAR)
        corner(tip, 0.0f, Rgba.CLEAR)
    }

    private fun drawCoronaMesh(vertices: GpuBuffer, indices: Int) {
        val transforms = RenderSystem.getDynamicUniforms().writeTransform(modelViewNow(), UNTOUCHED, Vector3f(), Matrix4f())
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        renderPass("Ephemeris corona")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(CORONA_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, vertices.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(indices), quadIndices.type())
            pass.drawIndexed(indices, ONE_INSTANCE, FROM_THE_FIRST_INDEX, NO_VERTEX_OFFSET, FROM_THE_FIRST_INSTANCE)
        }
    }

    /**
     * [GLOWS_PIPELINE] with the blend premultiplied, so a corona whose colour hides the sky darkens it, and
     * a fragment shader of ours: vanilla's discards at zero alpha, which is every pixel of a streamer that
     * is light alone.
     */
    private val CORONA_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/corona"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_color"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "corona"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * Where a ray's root sits, in the body's half-widths: just inside the rim of vanilla's sun, whose disc
     * is ten of its sprite's thirty-two pixels across.
     */
    private const val RAY_ROOT = 0.28f

    /** How wide a ray is at its root, in the same half-widths. */
    private const val RAY_HALF_WIDTH = 0.035f

    private const val FULL_TURN_RADIANS = (2.0 * Math.PI).toFloat()

    private fun addGlowQuad(builder: BufferBuilder, glow: Glow, angularSize: Float, tint: Rgba) {
        fun corner(acrossBy: Float, alongBy: Float) {
            val at = glow.orientation.transform(Vector3f(acrossBy * angularSize, glow.distance, alongBy * angularSize))
            builder.addVertex(at.x, at.y, at.z).setColor(tint.red, tint.green, tint.blue, tint.alpha)
        }
        corner(-ONE_WHOLE, -ONE_WHOLE)
        corner(ONE_WHOLE, -ONE_WHOLE)
        corner(ONE_WHOLE, ONE_WHOLE)
        corner(-ONE_WHOLE, ONE_WHOLE)
    }

    private fun drawGlowMesh(vertices: GpuBuffer, indices: Int) {
        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            UNTOUCHED,
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        renderPass("Ephemeris sky glows")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(GLOWS_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, vertices.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(indices), quadIndices.type())
            pass.drawIndexed(
                indices,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }
    }

    /** A core and a halo, which is what one glow is. */
    private const val QUADS_PER_GLOW = 2

    /** The colour is in the vertices here, so the modulator must leave it alone. */
    private val UNTOUCHED = Vector4f(1.0f, 1.0f, 1.0f, 1.0f)

    private const val ONE_WHOLE = 1.0f

    override fun drawEclipseCorona(
        orientation: Quaternionf,
        distance: Float,
        discSize: Float,
        colour: Rgba,
        strength: Float,
        seed: Long,
        reach: Float,
    ) {
        if (strength <= NOTHING_TO_DRAW) return
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        modelViewStack.rotate(orientation)
        modelViewStack.translate(0.0f, distance, 0.0f)
        val halfWidth = discSize * ECLIPSE_CORONA_SPAN * reach
        modelViewStack.scale(halfWidth, 1.0f, halfWidth)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(colour.red, colour.green, colour.blue, ONE_WHOLE),
            Vector3f(),
            Matrix4f(),
        )
        val ownPlace = wrapped(seed * CORONA_SEED_STRIDE, CORONA_NOISE_SPAN)
        val equator = wrapped(seed * GOLDEN_TURN, FULL_TURN) * FULL_TURN_RADIANS
        coronaInfo.currentBuffer().map(false, true).use { view ->
            Std140Builder.intoBuffer(view.data())
                .putVec4(ONE_WHOLE / (ECLIPSE_CORONA_SPAN * reach), strength, ownPlace, equator)
                .putVec4(reach, 0.0f, 0.0f, 0.0f)
        }
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris eclipse corona")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(ECLIPSE_CORONA_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("CoronaInfo", coronaInfo.currentBuffer())
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, coronaQuad().slice())
            pass.setIndexBuffer(quadIndices.getBuffer(QUAD_INDICES), quadIndices.type())
            pass.drawIndexed(QUAD_INDICES, ONE_INSTANCE, FROM_THE_FIRST_INDEX, NO_VERTEX_OFFSET, FROM_THE_FIRST_INSTANCE)
        }
        coronaInfo.rotate()

        modelViewStack.popMatrix()
    }

    /**
     * The eclipse's corona, worked out per pixel by `eclipse_corona.fsh` on one quad: light added to the sky, as
     * the stars and the aurora are.
     */
    private val ECLIPSE_CORONA_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/eclipse_corona"))
        .withVertexShader(Identifier.fromNamespaceAndPath(NAMESPACE, "eclipse_corona"))
        .withFragmentShader(Identifier.fromNamespaceAndPath(NAMESPACE, "eclipse_corona"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withUniform("CoronaInfo", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.OVERLAY))
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_TEX)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /** How far out the corona's quad reaches, in the disc's radii. The light has faded to nothing well before. */
    private const val ECLIPSE_CORONA_SPAN = 7.0f

    /** Two `vec4`s, matching `CoronaInfo` in the shader. */
    private const val CORONA_INFO_BYTES = 8 * Float.SIZE_BYTES

    /** How far apart in the noise one eclipse's corona is read from the next, and the span that wraps in. */
    private const val CORONA_SEED_STRIDE = 37.3
    private const val CORONA_NOISE_SPAN = 4096.0

    /** A golden share of a turn, so one eclipse's equator lies well away from the last's. */
    private const val GOLDEN_TURN = 0.618034
    private const val FULL_TURN = 1.0

    private val coronaInfo: MappableRingBuffer by lazy {
        MappableRingBuffer({ "Ephemeris eclipse corona UBO" }, GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_MAP_WRITE, CORONA_INFO_BYTES)
    }

    private var coronaQuadBuffer: GpuBuffer? = null

    /** A unit quad across the body's plane, `-1..1`, with its corners' place on it, `0..1`. Built once and kept. */
    private fun coronaQuad(): GpuBuffer = coronaQuadBuffer ?: buildCoronaQuad().also { coronaQuadBuffer = it }

    private fun buildCoronaQuad(): GpuBuffer {
        val format = DefaultVertexFormat.POSITION_TEX
        return ByteBufferBuilder.exactlySized(QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            builder.addVertex(-1.0f, 0.0f, -1.0f).setUv(0.0f, 0.0f)
            builder.addVertex(1.0f, 0.0f, -1.0f).setUv(1.0f, 0.0f)
            builder.addVertex(1.0f, 0.0f, 1.0f).setUv(1.0f, 1.0f)
            builder.addVertex(-1.0f, 0.0f, 1.0f).setUv(0.0f, 1.0f)
            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris eclipse corona quad" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    /** [GLOW_PIPELINE] with the colour moved into the vertices. */
    private val GLOWS_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/glows"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_color"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/position_color"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.ADDITIVE))
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    /**
     * How much wider than its core a glow's halo reaches, and how much of the colour it keeps.
     *
     * **Tight, because the halo is most of what a caller sees.** A wide one turns a point of light into a
     * soft disc — asked for a star, a caller got something read as the moon (Jonah, walked) — and a caller
     * sizing its core against anything real has to be able to predict the apparent size from it.
     */
    private const val HALO_SPREAD = 1.9f
    private const val HALO_STRENGTH = 0.38f

    /**
     * `RenderPipelines.STARS`' own arrangement — a position in, one flat colour out — with the blend
     * swapped for one that adds. Nothing else about it differs, which is why it borrows the stars' shaders
     * rather than carrying any of its own. Not `core/position`, which applies fog and needs its uniform bound.
     */
    private val GLOW_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/glow"))
        .withVertexShader(Identifier.withDefaultNamespace("core/stars"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/stars"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.ADDITIVE))
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    private fun drawGlowQuad(orientation: Quaternionf, distance: Float, angularSize: Float, tint: Rgba) {
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        modelViewStack.rotate(orientation)
        modelViewStack.translate(0.0f, distance, 0.0f)
        modelViewStack.scale(angularSize, 1.0f, angularSize)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(tint.red, tint.green, tint.blue, tint.alpha),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris sky glow")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(GLOW_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, veilQuadOf(WHOLE_SPRITE).slice())
            pass.setIndexBuffer(quadIndices.getBuffer(QUAD_INDICES), quadIndices.type())
            pass.drawIndexed(
                QUAD_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }

        modelViewStack.popMatrix()
    }

    private fun drawVeilQuad(
        kept: Kept,
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        veil: Rgba,
    ) {
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        modelViewStack.rotate(orientation)
        modelViewStack.translate(0.0f, distance, 0.0f)
        modelViewStack.scale(angularSize, 1.0f, angularSize)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(veil.red, veil.green, veil.blue, veil.alpha),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris sky body veil")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.STARS))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, veilQuadOf(kept).slice())
            pass.setIndexBuffer(quadIndices.getBuffer(QUAD_INDICES), quadIndices.type())
            pass.drawIndexed(
                QUAD_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }

        modelViewStack.popMatrix()
    }

    /**
     * A textureless quad the size of a body's, for the light the air lays over it. Two ever exist — one for
     * a whole sprite and one for vanilla's cropped moon — and neither depends on the atlas, so unlike
     * [bodyQuadOf] these are never rebuilt.
     */
    private val veilQuads = mutableMapOf<Kept, GpuBuffer>()

    private fun veilQuadOf(kept: Kept): GpuBuffer = veilQuads.getOrPut(kept) {
        val reach = kept.to - kept.from
        val format = DefaultVertexFormat.POSITION
        ByteBufferBuilder.exactlySized(QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            builder.addVertex(-reach, 0.0f, -reach)
            builder.addVertex(reach, 0.0f, -reach)
            builder.addVertex(reach, 0.0f, reach)
            builder.addVertex(-reach, 0.0f, reach)
            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris sky veil quad" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    /** How much of a cropped body's glow is added around it. Its own dimming, as a luminous body gets. */
    private const val GLOWS = 0.55f

    private fun drawOneQuad(
        shape: Identifier,
        kept: Kept,
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        tint: Rgba,
        emitsOwnLight: Boolean,
    ) {
        val atlas = celestialsAtlas()
        val quad = bodyQuadOf(atlas, shape, kept)
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        // Vanilla's own sequence for its sun. The quad lies in the XZ plane, so the scale leaves Y alone.
        modelViewStack.rotate(orientation)
        modelViewStack.translate(0.0f, distance, 0.0f)
        modelViewStack.scale(angularSize, 1.0f, angularSize)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(tint.red, tint.green, tint.blue, tint.alpha),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris sky body")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipelineFor(shape, emitsOwnLight)))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("Sampler0", atlas.textureView, atlas.sampler)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, quad.buffer.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(QUAD_INDICES), quadIndices.type())
            pass.drawIndexed(
                QUAD_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }

        modelViewStack.popMatrix()
    }

    /** The whole of [shape]'s sprite drawn through [palette], faded to [fade] of itself, its glow to [glow]. */
    private fun drawRecolouredQuad(
        shape: Identifier,
        palette: Palette,
        orientation: Quaternionf,
        distance: Float,
        angularSize: Float,
        fade: Float,
        glow: Float,
    ) {
        val atlas = celestialsAtlas()
        val quad = bodyQuadOf(atlas, shape, WHOLE_SPRITE)
        val ramp = rampOf(palette)
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        modelViewStack.rotate(orientation)
        modelViewStack.translate(0.0f, distance, 0.0f)
        modelViewStack.scale(angularSize, 1.0f, angularSize)

        // The modulator carries the glow's strength in its colour and the fade in its alpha, which is how
        // `recoloured_body.fsh` reads it: the glow pulses and the disc does not.
        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(glow, glow, glow, fade),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris recoloured sky body")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(RECOLOURED_BODY_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("Sampler0", atlas.textureView, atlas.sampler)
            pass.setUniform("Sampler1", ramp.textureView, ramp.sampler)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, quad.buffer.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(QUAD_INDICES), quadIndices.type())
            pass.drawIndexed(
                QUAD_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }

        modelViewStack.popMatrix()
    }

    /**
     * Which pipeline draws [shape].
     *
     * Adding needs nothing special — dark contributes nothing to a sum, which is exactly why vanilla's
     * sprites can get away with having no alpha. Covering is drawn plainly, the sky painted around vanilla's
     * moon having already been cropped away by [keptOf] rather than shaded away here. There is no cut
     * *shader*: cropping is exact where a luminance test has to guess, and it gets the new moon right.
     *
     * A texture that needs a rule of its own — a chroma key, a mask in another channel, a rim that should
     * glow — registers a pipeline through [SpriteCuts].
     */
    private fun pipelineFor(shape: Identifier, emitsOwnLight: Boolean): RenderPipeline {
        if (emitsOwnLight) return RenderPipelines.CELESTIAL
        return SpriteCuts.of(shape) ?: OCCLUDING_BODY_PIPELINE
    }

    override fun drawStarfield(
        seed: Long,
        count: Int,
        orientation: Quaternionf,
        brightness: Float,
        timeTicks: Long,
        tint: Rgba,
        starSize: Float,
    ) {
        if (count <= 0) return
        val field = starfieldOf(seed, count, starSize)
        if (field.indexCount == 0) return

        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        modelViewStack.rotate(orientation)

        // The field's overall brightness and colour; each star's own tint and twinkle ride on its vertices.
        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(brightness * tint.red, brightness * tint.green, brightness * tint.blue, brightness),
            Vector3f(),
            Matrix4f(),
        )
        writeStarfieldInfo(timeTicks)
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        renderPass("Ephemeris sky stars")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(STARFIELD_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("StarfieldInfo", starfieldInfo.currentBuffer())
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, field.buffer.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(field.indexCount), quadIndices.type())
            pass.drawIndexed(
                field.indexCount,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }
        starfieldInfo.rotate()

        modelViewStack.popMatrix()
    }

    private fun writeStarfieldInfo(timeTicks: Long) {
        starfieldInfo.currentBuffer().map(false, true)
            .use { view ->
                Std140Builder.intoBuffer(view.data())
                    .putVec4(wrapped(timeTicks.toDouble(), TWINKLE_PERIOD), STAR_TWINKLE_DIP, 0.0f, 0.0f)
            }
    }

    override fun drawCloudDeck(deck: CloudDeck, eye: Vec3, timeTicks: Double) {
        // Looked up before the stack is touched, so nothing can return between a push and its pop.
        val picture = cloudTexture(deck.texture ?: CloudDeck.VANILLA_CLOUDS)
        // **Readied, or not drawn.** The uniforms are written in `readyCloudDeck`, where no pass is open;
        // a deck nothing prepared this frame has no block to bind and is left alone rather than guessed at.
        val uniforms = readiedDecks[deck] ?: return

        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        // Half a block up: a deck at a whole Y is coplanar with that block's face and z-fights as you move.
        modelViewStack.translate(0.0f, (deck.height + DECK_LIFT - eye.y).toFloat(), 0.0f)
        modelViewStack.scale(DECK_RADIUS, deck.halfThickness, DECK_RADIUS)

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(1.0f, 1.0f, 1.0f, 1.0f),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        // **Bound whether or not it is read.** A pipeline declaring a sampler needs one, so a solid deck
        // binds vanilla's picture too and the shader is told to ignore it — which is cheaper than a second
        // pipeline and a second copy of the roil to keep in step with this one.
        onCloudPass { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(CLOUD_DECK_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("DeckInfo", uniforms)
            pass.setUniform("Sampler0", picture.textureView, picture.sampler)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, slab().slice())
            pass.setIndexBuffer(quadIndices.getBuffer(SLAB_INDICES), quadIndices.type())
            pass.drawIndexed(
                SLAB_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }
        modelViewStack.popMatrix()
    }

    /**
     * Every curtain this aurora hangs, each on its own clock.
     *
     * **They come and go independently**, which is the whole of why an aurora is a count rather than one
     * wide band: a real display is several arcs that brighten and die out of step with each other, so the
     * sky fills and empties through a night. One curtain held all night reads as scenery.
     *
     * Each stands at its own distance, which is what spreads a display over the sky rather than crowding it
     * into one quarter — and gets its own phase, lean and length besides, so what is drawn several times is
     * never the same curtain twice.
     */
    override fun drawAurora(
        aurora: Aurora,
        strength: Float,
        timeTicks: Long,
        turned: Turned,
        agitation: Float,
        streaksFrom: Vector3fc?,
    ) {
        if (strength <= NOTHING_TO_DRAW) return
        val ramp = rampOf(aurora.ramp)
        val drifted = wrapped(timeTicks.toDouble() * AURORA_DRIFT, AURORA_TIME_WRAP)
        val agitated = agitation.coerceIn(0.0f, 1.0f)
        val many = aurora.curtains.coerceIn(1, Aurora.MOST_CURTAINS)
        fun showingOf(curtain: Int): Float {
            val swelling = swellOf(curtain, drifted)
            return strength * (swelling + (1.0f - swelling) * agitated * AGITATED_STEADINESS)
        }
        for (curtain in 0..<many) {
            val showing = showingOf(curtain)
            if (showing <= NOTHING_TO_DRAW) continue
            drawOneCurtain(aurora, curtain, standingOff(curtain, many), showing, drifted, ramp, turned, agitated, streaksFrom)
        }
        // **An agitated display's extra curtains each have a place of their own**, coming in one after another as it
        // grows more agitated, so none that is already showing ever moves to make room for the next.
        for (extra in 0..<AGITATED_EXTRA_CURTAINS) {
            val comesIn = (agitated / ALL_EXTRAS_IN_BY * AGITATED_EXTRA_CURTAINS - extra).coerceIn(0.0f, 1.0f)
            val curtain = Aurora.MOST_CURTAINS + extra
            val showing = showingOf(curtain) * comesIn
            if (showing <= NOTHING_TO_DRAW) continue
            drawOneCurtain(aurora, curtain, extraStandingOff(extra), showing, drifted, ramp, turned, agitated, streaksFrom)
        }
    }

    /**
     * How far this curtain has swelled just now, `0..1` — nought for one that has died away entirely.
     *
     * Two slow waves at coprime rates, raised to a power so it spends more of its time faint than bright:
     * a sky where every curtain sits at half strength is a sky where nothing is happening. The phase offset
     * is not a fraction of a turn, so no two curtains ever come to breathe together.
     */
    private fun swellOf(curtain: Int, drifted: Float): Float {
        val phase = curtain * CURTAINS_APART
        val slow = Math.sin(drifted * SLOW_SWELL + phase)
        val slower = Math.sin(drifted * SLOWER_SWELL - phase * 1.7)
        val together = ((slow * 0.6 + slower * 0.4) + 1.0) / 2.0
        return Math.pow(together, SWELL_PEAKINESS).toFloat()
    }

    /** One curtain of several, with everything that makes it its own. */
    private fun drawOneCurtain(
        aurora: Aurora,
        curtain: Int,
        standingOffKm: Float,
        showing: Float,
        drifted: Float,
        ramp: DynamicTexture,
        turned: Turned,
        agitation: Float,
        streaksFrom: Vector3fc?,
    ) {
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        // **Negated, because a bearing and a turn about Y count opposite ways.** The band is built centred
        // on north, and JOML's `rotateY` carries north toward the *west* as its angle grows where a bearing
        // counts clockwise toward the east. Rotating by the bearing itself puts a north-crossing curtain in
        // the south-west and looks, from inside, like a curtain that is merely somewhere else.
        // Each curtain crosses at its own slight angle to the last, so several arcs do not read as one
        // thick one — real ones are near-parallel rather than parallel.
        // An agitated display's extra curtains lean as the ordinary ones do, so the whole of it stays near parallel.
        val leaning = aurora.bearingDegrees + (curtain % Aurora.MOST_CURTAINS) * BETWEEN_CURTAINS
        modelViewStack.rotate(Quaternionf().rotateY(Math.toRadians(-leaning.toDouble()).toFloat()))

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(1.0f, 1.0f, 1.0f, 1.0f),
            Vector3f(),
            Matrix4f(),
        )
        writeAuroraInfo(aurora, curtain, standingOffKm, showing, drifted, turned, agitation, streakingIn(leaning, streaksFrom))
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)

        val pass = renderPass("Ephemeris aurora")
        // **A null pass draws nothing and says nothing**, which is the one silent failure left in this
        // path: every other way an aurora can fail to appear is a number somebody can ask for.
        if (pass == null && !saidTheTargetWasEmpty) {
            saidTheTargetWasEmpty = true
            RuntimeLevelLog.warn("An aurora had no colour attachment to draw onto, so none was drawn")
        }
        pass?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(AURORA_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setUniform("AuroraInfo", auroraInfo[curtain].currentBuffer())
            pass.setUniform("Sampler0", ramp.textureView, ramp.sampler)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, curtain().slice())
            pass.setIndexBuffer(quadIndices.getBuffer(AURORA_INDICES), quadIndices.type())
            pass.drawIndexed(
                AURORA_INDICES,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }
        auroraInfo[curtain].rotate()

        modelViewStack.popMatrix()
    }

    /**
     * One curtain's parameters, laid out to match `AuroraInfo` in the shaders.
     *
     * **Distance is what spreads a display over the sky**, and it is spread *geometrically* rather than
     * evenly: how high an arc rides falls away with distance, so equal steps in kilometres would pile every
     * curtain but the first down near the horizon. Equal steps in ratio put them at even heights, which is
     * what the eye reads as a sky filling up.
     */
    private fun writeAuroraInfo(
        aurora: Aurora,
        curtain: Int,
        standingOffKm: Float,
        showing: Float,
        drifted: Float,
        turned: Turned,
        agitation: Float,
        streaking: Vector2f,
    ) {
        val phase = curtain * CURTAINS_APART.toFloat()
        val varied = 1.0f - CURTAIN_VARIANCE * ((curtain * CURTAIN_STRIDE) % 1.0f)
        val away = standingOffKm * ELEVATION_REACH.pow(-aurora.elevation.coerceIn(-1.0f, 1.0f))
        // A taller display reaches higher rather than starting lower: where the light *begins* is where the
        // air stops the electrons, which is not a thing a writer moves. Never stubby — the floor is high
        // because a short curtain reads as a ribbon rather than as a modest aurora.
        val reaches = LOWEST_KM + (HIGHEST_KM - LOWEST_KM) * aurora.height.coerceIn(0.5f, 1.0f)
        val snakes = SNAKE_KM * varied * (1.0f + agitation * AGITATED_SNAKING)
        // An agitated display's further arcs run longer, so they still cross the whole horizon however far off.
        val further = abs(away) / FURTHEST_ARC_KM
        val halfLength = LONGEST_ARC_KM * varied * (1.0f + agitation * (AGITATED_LENGTHENING + further * LONGER_WITH_DISTANCE))
        // How far the streaks have fallen, off the same folded clock as everything else, so a display whose agitation
        // eases up or down sees them fall no faster for it — only brighter.
        val fallen = wrapped(drifted.toDouble() * FALL_RATE, AURORA_TIME_WRAP * FALL_RATE)
        // An agitated display reaches far enough that the planet's curve takes the feet of its furthest curtains below
        // the horizon, so they rise out of it rather than all ending along one line.
        val sunk = agitation * away * away / (2.0f * PLANET_RADIUS_KM)
        auroraInfo[curtain].currentBuffer().map(false, true)
            .use { view ->
                Std140Builder.intoBuffer(view.data())
                    .putVec4(showing, drifted, aurora.breadth.coerceIn(0.05f, 1.0f), agitation.coerceAtMost(1.0f))
                    .putVec4(snakes, AURORA_RAY_FINENESS, phase, AURORA_FLARE_RATE)
                    .putVec4(away, halfLength, LOWEST_KM - sunk, reaches - sunk)
                    .putVec4(LEAN_KM * varied, turned.turn, turned.tinge, fallen)
                    .putVec4(streaking.x, streaking.y, 0.0f, 0.0f)
            }
    }

    /**
     * How far off the [curtain]th of [many] stands, in kilometres — geometric, so they ride at even heights.
     */
    private fun standingOff(curtain: Int, many: Int): Float {
        if (many <= 1) return NEAREST_ARC_KM * MIDDLE_DISTANCE
        val share = curtain.toFloat() / (many - 1)
        val away = NEAREST_ARC_KM *
            Math.pow((FURTHEST_ARC_KM / NEAREST_ARC_KM).toDouble(), share.toDouble()).toFloat()
        // **Every other one stands on the far side**, which is what puts a display in more than one quarter
        // of the sky. Dealing them all off one bearing put every arc but the nearest into the same corner —
        // correct for somebody watching the oval from outside it, and not what standing *underneath* one
        // looks like. Inside, arcs run past you on both hands (Jonah, 2026-08-30, walked).
        return if (curtain % 2 == 0) away else -away
    }

    /**
     * Which way across a curtain leaning [leaningDegrees] its streaks point toward [from], as a unit direction in the
     * sheet, along it and up it: the direction in the sky laid onto the sheet's own plane. Straight up — so falling
     * straight down — where none is given, or where it looks straight through the sheet.
     */
    private fun streakingIn(leaningDegrees: Float, from: Vector3fc?): Vector2f {
        if (from == null) return Vector2f(0.0f, 1.0f)
        val alongTheSheet = Vector3f(1.0f, 0.0f, 0.0f).rotateY(Math.toRadians(-leaningDegrees.toDouble()).toFloat())
        val inTheSheet = Vector2f(from.dot(alongTheSheet), from.y())
        return if (inTheSheet.lengthSquared() < STRAIGHT_THROUGH) Vector2f(0.0f, 1.0f) else inTheSheet.normalize()
    }

    /** How small a direction laid onto a sheet may be before it is taken as looking straight through it. */
    private const val STRAIGHT_THROUGH = 1e-4f

    /**
     * How far off an agitated display's [extra]th extra curtain stands, in kilometres: spread from near overhead out past
     * the furthest ordinary one, geometrically, in between the ordinary ones' places and on alternating sides.
     */
    private fun extraStandingOff(extra: Int): Float {
        val share = (extra + 0.5f) / AGITATED_EXTRA_CURTAINS
        val furthest = FURTHEST_ARC_KM * (1.0f + AGITATED_FARTHER)
        val away = NEAREST_ARC_KM * Math.pow((furthest / NEAREST_ARC_KM).toDouble(), share.toDouble()).toFloat()
        return if (extra % 2 == 0) -away else away
    }

    /**
     * How many times nearer an aurora drawn fully overhead stands, and further one lying fully along the horizon
     * ([Aurora.elevation]).
     */
    private const val ELEVATION_REACH = 2.5f

    /** Where a lone curtain stands, as a multiple of the nearest — well up the sky but not overhead. */
    private const val MIDDLE_DISTANCE = 3.0f

    /** This ramp as a texture, baked on first use and kept. */
    /**
     * The bow's own pipeline. Additive like the curtain's and for the same reason — a rainbow is light
     * scattered toward the viewer rather than a sheet hung in front of the sky — and depth is left alone,
     * so it sits in the sky pass and the terrain drawn afterwards cuts off whatever stands before it.
     *
     * **Vanilla's own `position_color`, and nothing of ours.** The whole of a bow's appearance is a colour
     * that varies across the band, which the vertices already carry; there is nothing left for a shader of
     * our own to say, and the aurora's is only there because noise cannot be baked into a static mesh.
     */
    private val RAINBOW_PIPELINE: RenderPipeline = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath(NAMESPACE, "pipeline/rainbow"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_color"))
        .withFragmentShader(Identifier.withDefaultNamespace("core/position_color"))
        .withBindGroupLayout(
            BindGroupLayout.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .build(),
        )
        .withColorTargetState(ColorTargetState(BlendFunction.OVERLAY))
        // The viewer stands under the arc, and a ring laid out by angle promises no winding.
        .withCull(false)
        .withVertexBinding(ONLY_VERTEX_BINDING, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .build()

    override fun drawRainbow(
        rainbow: Rainbow,
        lightAltitudeDegrees: Float,
        lightBearingDegrees: Float,
        strength: Float,
    ) {
        val showing = strength * rainbow.glow
        if (showing <= FAINTEST_BOW) return
        val arc = bowFor(rainbow)
        val mesh = arc.buffer ?: return

        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        // **The antisolar point, which is the whole of where a bow is** — half a turn round the compass
        // from its light, and as far below the horizon as the light stands above it. Turning the mesh to
        // the light's *own* bearing put the bow round the sun (Jonah, 2026-08-30, walked), which is the one
        // place in the sky it can never be.
        val awayFromIt = lightBearingDegrees + HALF_TURN
        // Negated for the curtain's reason: `rotateY` carries north toward the west as its angle grows,
        // where a bearing counts clockwise toward the east.
        modelViewStack.rotate(Quaternionf().rotateY(Math.toRadians(-awayFromIt.toDouble()).toFloat()))
        // And tipped under the horizon by however high the light stands. Turned here rather than built in,
        // so the arc follows a climbing sun smoothly instead of stepping between a mesh per two degrees.
        modelViewStack.rotate(Quaternionf().rotateX(Math.toRadians(-lightAltitudeDegrees.toDouble()).toFloat()))

        val transforms = RenderSystem.getDynamicUniforms().writeTransform(
            modelViewNow(),
            Vector4f(1.0f, 1.0f, 1.0f, showing.coerceAtMost(1.0f)),
            Vector3f(),
            Matrix4f(),
        )
        val quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        renderPass("Ephemeris rainbow")?.use { pass ->
            pass.setPipeline(RenderSystem.getCompiledPipeline(RAINBOW_PIPELINE))
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("DynamicTransforms", transforms)
            pass.setVertexBuffer(ONLY_VERTEX_BINDING, mesh.slice())
            pass.setIndexBuffer(quadIndices.getBuffer(arc.indices), quadIndices.type())
            pass.drawIndexed(
                arc.indices,
                ONE_INSTANCE,
                FROM_THE_FIRST_INDEX,
                NO_VERTEX_OFFSET,
                FROM_THE_FIRST_INSTANCE,
            )
        }
        modelViewStack.popMatrix()
    }

    /** One bow's geometry: the quads left after the ground took the rest. Null where it took them all. */
    private class BowArc(val buffer: GpuBuffer?, val indices: Int)

    /**
     * **One mesh per bow, with nothing about the light built into it.** It was keyed on the light's height
     * once, so that the ground could be cut out at build time — which cost a mesh every couple of degrees
     * and made the arc jump as the sun climbed through them (Jonah, 2026-08-30, walked). Both the cut and
     * the keying are gone: the whole circle is built once and the light is two turns at the draw.
     */
    private val bows = mutableMapOf<Rainbow, BowArc>()

    private fun bowFor(rainbow: Rainbow): BowArc = bows.getOrPut(rainbow) { buildBow(rainbow) }

    /**
     * The bow, as quads on a sphere about the antisolar point.
     *
     * **Nothing here draws a circle on the dome.** Every vertex is a real direction — the antisolar axis
     * swung out by the band's angular radius and around by the ring angle — so the arc comes out the shape
     * a circle at that angular distance actually is seen from underneath, and the second bow lands where
     * the geometry puts it rather than where a hand-drawn one would.
     *
     * **The whole circle, and the ground is left to hide what it hides.** The underground half used to be
     * cut away at build time, which read as a bow whose legs stopped in mid-air the moment you flew high
     * enough to see under the horizon (Jonah, 2026-08-30, walked). A bow *is* a full circle — that is what
     * one looks like from an aeroplane — and the terrain drawn after this pass covers whatever part of it
     * is below the ground without being asked to.
     */
    private fun buildBow(rainbow: Rainbow): BowArc {
        // Due north and level. Where the light actually stands is two turns at the draw.
        val axis = Vector3f(0.0f, 0.0f, -1.0f)
        val sideways = Vector3f(1.0f, 0.0f, 0.0f)
        val over = Vector3f(0.0f, 1.0f, 0.0f)

        val vertexSize = DefaultVertexFormat.POSITION_COLOR.vertexSize
        val most = BOW_RING_STEPS * BOW_RADIAL_STEPS * VERTICES_PER_QUAD * BOWS_AT_MOST
        ByteBufferBuilder.exactlySized(most * vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_COLOR)
            var written = layBand(
                builder, rainbow.band, axis, sideways, over,
                rainbow.radiusDegrees, rainbow.widthDegrees, 1.0f,
            )
            if (rainbow.secondary) {
                // Reversed, which is the whole of what makes it a second bow: the light is twice reflected
                // inside the drop, so the band comes back the other way up.
                written += layBand(
                    builder, rainbow.band.reversed(), axis, sideways, over,
                    rainbow.secondaryRadiusDegrees, rainbow.secondaryWidthDegrees, Rainbow.SECONDARY_KEEPS,
                )
            }
            if (written == 0) return BowArc(null, 0)
            builder.buildOrThrow().use { mesh ->
                val buffer = RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris rainbow arc" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
                return BowArc(buffer, written / VERTICES_PER_QUAD * QUAD_INDICES)
            }
        }
    }

    /**
     * One band of colour laid around [axis], answering how many vertices it wrote.
     *
     * [band] is read outermost inward, so its first colour lands on the outside of the arc — and a second
     * bow, handed the same list reversed, comes out reversed with nothing here knowing which it is drawing.
     */
    private fun layBand(
        builder: BufferBuilder,
        band: List<Rgba>,
        axis: Vector3f,
        sideways: Vector3f,
        over: Vector3f,
        radiusDegrees: Float,
        widthDegrees: Float,
        keeps: Float,
    ): Int {
        fun towards(ring: Int, across: Int): Vector3f {
            val around = ring.toDouble() / BOW_RING_STEPS * Math.PI * 2.0
            val out = radiusDegrees + widthDegrees * (HALF - across.toFloat() / BOW_RADIAL_STEPS)
            val swung = Math.toRadians(out.toDouble())
            val along = Vector3f(sideways).mul(Math.cos(around).toFloat())
                .fma(Math.sin(around).toFloat(), over)
            return Vector3f(axis).mul(Math.cos(swung).toFloat()).fma(Math.sin(swung).toFloat(), along)
        }

        val corners = BOW_RADIAL_STEPS + 1
        val places = Array((BOW_RING_STEPS + 1) * corners) { at -> towards(at / corners, at % corners) }
        fun placeOf(ring: Int, across: Int) = places[ring * corners + across]

        var written = 0
        for (ring in 0..<BOW_RING_STEPS) {
            for (across in 0..<BOW_RADIAL_STEPS) {
                val cell = listOf(
                    ring to across,
                    ring + 1 to across,
                    ring + 1 to across + 1,
                    ring to across + 1,
                )
                for ((atRing, atAcross) in cell) {
                    val place = placeOf(atRing, atAcross)
                    val across01 = atAcross.toFloat() / BOW_RADIAL_STEPS
                    // Nothing at either edge and full in the middle, so a band has no cut sides.
                    val profile = Math.sin(across01 * Math.PI).toFloat()
                    val tint = colourAcross(band, across01)
                        .copy(alpha = profile * keeps * BOW_ADDS)
                    builder.addVertex(place.x * BOW_DISTANCE, place.y * BOW_DISTANCE, place.z * BOW_DISTANCE)
                        .setColor(tint.packed())
                }
                written += VERTICES_PER_QUAD
            }
        }
        return written
    }

    /** [band] read as a ramp, [across] of the way through it from the outside in. */
    private fun colourAcross(band: List<Rgba>, across: Float): Rgba {
        if (band.size == 1) return band[0]
        val place = across.coerceIn(0.0f, 1.0f) * (band.size - 1)
        val below = place.toInt().coerceAtMost(band.size - 2)
        return band[below].lerp(band[below + 1], place - below)
    }

    /** Below this a bow is not worth a draw call, as below `FAINTEST_GLOW` a sunrise is not. */
    private const val FAINTEST_BOW = 0.004f

    /** Vanilla's own sky radius, which is where every other body is drawn. */
    private const val BOW_DISTANCE = 100.0f

    /** Segments the whole way round. The arc is a shallow curve, so this is finer than it sounds. */
    private const val BOW_RING_STEPS = 96

    /** Steps across the band. Enough that vertex colours read as a gradient rather than as stripes. */
    private const val BOW_RADIAL_STEPS = 6

    /**
     * How much of its colour a bow adds — **the lever, exactly as `SkyPainter.LUMINOUS_ADDS` is for a body**.
     *
     * Additive blending sums onto the sky rather than covering it, so a band at full alpha drives its
     * strongest channel to one while the sky's other two are already high, and the arc comes out white
     * (Jonah, 2026-08-30, walked). Adding less of a *more* saturated band is what buys a colour that reads
     * as one: the hue survives where the brightness would have clipped.
     */
    private const val BOW_ADDS = 0.30f

    /** A primary and a secondary, which is as many as one light casts. */
    private const val BOWS_AT_MOST = 2

    private const val VERTICES_PER_QUAD = 4

    private const val HALF = 0.5f

    private const val HALF_TURN = 180.0f

    private fun rampOf(colours: List<Rgba>): DynamicTexture = ramps.getOrPut(colours) { bakeRamp(colours) }

    private fun rampOf(palette: Palette): DynamicTexture = paletteRamps.getOrPut(palette) { bakePalette(palette) }

    /** The palette as one row of pixels, black at the left: pixel `n` is what a texel `n/255` bright becomes. */
    private fun bakePalette(palette: Palette): DynamicTexture {
        val image = NativeImage(PALETTE_STEPS, 1, false)
        for (step in 0..<PALETTE_STEPS) {
            val brightness = step.toFloat() / (PALETTE_STEPS - 1).toFloat()
            image.setPixelABGR(step, 0, packedAbgr(palette.at(brightness)))
        }
        return DynamicTexture({ "Ephemeris body palette" }, image).also { it.upload() }
    }

    /**
     * The ramp as one row of pixels, **crown at the left**, with the stops already blended between.
     *
     * The order is the one the colours were written in, all the way from the sentence to the fetch, so the
     * only place it is reversed is the one line in `aurora.fsh` that turns "how far up the curtain" into
     * "how far down the ramp" — and that line says so.
     */
    private fun bakeRamp(colours: List<Rgba>): DynamicTexture {
        val image = NativeImage(RAMP_STEPS, 1, false)
        for (step in 0..<RAMP_STEPS) {
            val down = step.toFloat() / (RAMP_STEPS - 1).toFloat()
            image.setPixelABGR(step, 0, packedAbgr(rampAt(colours, down)))
        }
        return DynamicTexture({ "Ephemeris aurora ramp" }, image).also { it.upload() }
    }

    /** The colour [down] of the way from crown to hem, `0..1`. */
    private fun rampAt(colours: List<Rgba>, down: Float): Rgba {
        if (colours.size == 1) return colours.first()
        val scaled = down * (colours.size - 1)
        val above = scaled.toInt().coerceIn(0, colours.size - 2)
        return colours[above].lerp(colours[above + 1], scaled - above)
    }

    /** `NativeImage`'s own channel order, which is not [Rgba.packed]'s. */
    private fun packedAbgr(colour: Rgba): Int {
        fun channel(value: Float) = (value.coerceIn(0.0f, 1.0f) * FULL_CHANNEL).toInt()
        return (channel(colour.alpha) shl 24) or (channel(colour.blue) shl 16) or
            (channel(colour.green) shl 8) or channel(colour.red)
    }

    private const val FULL_CHANNEL = 255.0f

    private const val NOTHING_TO_DRAW = 0.0f

    /** The sheet's grid, built once and kept. */
    private fun curtain(): GpuBuffer = curtainBuffer ?: buildCurtain().also { curtainBuffer = it }

    /**
     * A flat unit grid — **no world position at all**, which is the point.
     *
     * Every vertex carries only where on the sheet it is, `0..1` along and `0..1` up. `aurora.vsh` turns
     * that into a place in the sky from the arc's distance, length and altitudes, so one buffer serves every
     * curtain of every display and a fold that moves every frame rebuilds nothing.
     */
    private fun buildCurtain(): GpuBuffer {
        val format = DefaultVertexFormat.POSITION_TEX
        return ByteBufferBuilder.exactlySized(AURORA_QUADS * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)

            fun corner(along: Int, up: Int) {
                val alongSheet = along.toFloat() / AURORA_ALONG
                val upSheet = up.toFloat() / AURORA_UP
                builder.addVertex(alongSheet, upSheet, 0.0f).setUv(alongSheet, upSheet)
            }

            for (along in 0..<AURORA_ALONG) {
                for (up in 0..<AURORA_UP) {
                    corner(along, up)
                    corner(along + 1, up)
                    corner(along + 1, up + 1)
                    corner(along, up + 1)
                }
            }

            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris aurora sheet" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    /** The deck's parameters, laid out to match `DeckInfo` in the shaders. */
    /**
     * The modelview as it stands, **copied** — never the stack itself.
     *
     * `DynamicUniforms` keeps the last uniform it wrote and hands the *same slice* back to the next caller
     * whose uniform equals it, holding the matrix **by reference**. Given the live stack it therefore ends
     * up comparing against a matrix the drawing method is about to pop, so the next draw whose matrix
     * matches the restored one is handed *this* draw's block instead of its own — and inherits whatever
     * turn or scale was in it. Vanilla passes `getModelViewMatrixCopy()` at every one of its own call
     * sites, which is what this is.
     */
    private fun modelViewNow(): Matrix4f = RenderSystem.getModelViewMatrixCopy()

    private fun writeDeckInfo(deck: CloudDeck, eye: Vec3, timeTicks: Double, carried: CloudCarry.Carried) {
        deckInfo.currentBuffer().map(false, true).use { view ->
            Std140Builder.intoBuffer(view.data())
                .putVec4(deck.low.red, deck.low.green, deck.low.blue, deck.low.alpha)
                .putVec4(deck.high.red, deck.high.green, deck.high.blue, deck.high.alpha)
                .putVec4(
                    (eye.x + deck.noiseOffsetX).toFloat(),
                    (eye.z + deck.noiseOffsetZ).toFloat(),
                    driftedTime(timeTicks, deck.driftSpeed),
                    deck.contrast,
                )
                .putVec4(
                    DECK_RADIUS,
                    CloudDeck.CELL_BLOCKS,
                    if (deck.texture == null) 0.0f else 1.0f,
                    0.0f,
                )
                .putVec4(carried.x.toFloat(), carried.z.toFloat(), 0.0f, 0.0f)
        }
    }

    /**
     * The picture a deck is cut from.
     *
     * Vanilla's texture manager owns it, so a resource pack that retextures the overworld's clouds
     * retextures every deck cut from them — which is the right answer and costs nothing. **It never
     * answers null**: a miss registers the texture rather than declining, which is why the caller has no
     * branch for one.
     */
    private fun cloudTexture(texture: Identifier) =
        Minecraft.getInstance().textureManager.getTexture(texture)

    override fun readyCloudDeck(deck: CloudDeck, eye: Vec3, timeTicks: Double, carried: CloudCarry.Carried?) {
        // The picture first: a texture vanilla has not loaded is *uploaded* on first ask, and an upload is
        // one of the things a pass forbids.
        cloudTexture(deck.texture ?: CloudDeck.VANILLA_CLOUDS)
        writeDeckInfo(deck, eye, timeTicks, carried ?: CloudCarry.Carried(-cloudScroll(timeTicks), 0.0))
        readiedDecks[deck] = deckInfo.currentBuffer().slice()
        // Per deck, not per frame: each draw needs its own copy of the uniforms to survive until it runs.
        deckInfo.rotate()
    }

    /**
     * What each deck readied this frame will bind, written afresh every frame.
     *
     * A deck a level has stopped asking for keeps an entry here and is never bound again, the painter
     * iterating the level's *current* decks — so the staleness cannot reach a frame.
     */
    private val readiedDecks = mutableMapOf<CloudDeck, com.mojang.renderpearl.api.buffers.GpuBufferSlice>()


    /**
     * How far the cloud picture has slid, in blocks, wrapped so the float never grows coarse.
     *
     * Vanilla's own rate. Kept separate from the roil's drift on purpose: one moves the *clouds* and the
     * other stirs their *tone*, and a deck reading one number for both could not have a still sky with a
     * churning surface, or racing clouds with an even one.
     */
    private fun cloudScroll(timeTicks: Double): Double =
        wrapped(timeTicks * VANILLA_BLOCKS_PER_TICK, SCROLL_WRAP).toDouble()

    /** Vanilla's `BLOCKS_PER_SECOND = 0.6`, per tick. */
    private const val VANILLA_BLOCKS_PER_TICK = 0.6 / 20.0

    /** A whole number of vanilla cells, so the picture wraps where it repeats and the seam is invisible. */
    private const val SCROLL_WRAP = 256.0 * 12.0

    /** How far the roil has drifted, wrapped at [ROIL_PERIOD]. */
    private fun driftedTime(timeTicks: Double, driftSpeed: Float): Float =
        wrapped(timeTicks * driftSpeed, ROIL_PERIOD)

    /**
     * [value] brought back into `0..period`. The shaders read time as a float and game time does not stop,
     * so an unwrapped one eventually quantises the animation into visible steps.
     */
    private fun wrapped(value: Double, period: Double): Float =
        (value - Math.floor(value / period) * period).toFloat()

    /** A pass onto the main render target, which is where the sky pass is already drawing. */
    /**
     * **Where a pass goes is [OffscreenLevelRender]'s to say, not `Minecraft`'s.** A canvas is a singleton
     * shared by every level, so it cannot hold a target of its own; the scope is what a portal, a mirror or
     * a preview panel sets so that this draws into their frame instead of the window's.
     */
    private fun renderPass(label: String): RenderPass? =
        passOnto(label, OffscreenLevelRender.targetBeingDrawnOnto())

    /**
     * A pass for the cloud deck — **vanilla's own where one has been lent, and ours where none has.**
     *
     * The sky is drawn where no pass is open, so everything else here opens its own. The clouds are not:
     * since 26.3 they are drawn inside the transparency pass, which `LevelRenderer` opens and hands down,
     * and a pass cannot be opened inside a pass — the encoder says so outright ("Close the existing render
     * pass before creating a new one!"). So for that one draw the pass arrives from outside.
     *
     * [lending] is how it arrives, and the borrowed one is **never closed here**: it belongs to whoever
     * lent it and has more to draw after us.
     */
    private fun onCloudPass(draw: (RenderPass) -> Unit) {
        val lent = lentPass
        if (lent != null) {
            draw(lent)
            return
        }
        passOnto("Ephemeris cloud deck", OffscreenLevelRender.cloudTargetBeingDrawnOnto())?.use(draw)
    }

    /**
     * Draws [work] with [pass] lent to whatever asks for one, and takes it back afterwards.
     *
     * Restores rather than clears, so a nested lend cannot leave the outer one holding nothing — which
     * costs a line here and takes a whole class of "it worked until something else drew too" away.
     */
    fun <T> lending(pass: RenderPass, work: () -> T): T {
        val held = lentPass
        lentPass = pass
        try {
            return work()
        } finally {
            lentPass = held
        }
    }

    private var lentPass: RenderPass? = null

    /** Null when the target has no colour attachment, which nothing can be drawn into. */
    private fun passOnto(label: String, target: RenderTarget): RenderPass? {
        val colorAttachment = target.colorTextureView ?: return null
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            { label },
            colorAttachment,
            // A clear colour is a vector in 26.2 rather than a packed int; empty still means "do not clear".
            Optional.empty<Vector4fc>(),
            target.depthTextureView,
            OptionalDouble.empty(),
        )
    }

    private fun celestialsAtlas(): TextureAtlas =
        Minecraft.getInstance().atlasManager.getAtlasOrThrow(AtlasIds.CELESTIALS)

    /**
     * This shape's quad, built on first use and rebuilt if the atlas has re-stitched since.
     */
    private fun bodyQuadOf(atlas: TextureAtlas, shape: Identifier, kept: Kept): BodyQuad {
        val sprite = atlas.getSprite(shape)
        val cached = bodyQuads[shape to kept]
        if (cached != null && cached.wasBakedFrom(sprite)) return cached

        cached?.buffer?.close()
        val u0 = Mth.lerp(kept.from, sprite.u0, sprite.u1)
        val u1 = Mth.lerp(kept.to, sprite.u0, sprite.u1)
        val v0 = Mth.lerp(kept.from, sprite.v0, sprite.v1)
        val v1 = Mth.lerp(kept.to, sprite.v0, sprite.v1)
        // The quad shrinks with the window, so cropping changes what is drawn and not how big it looks:
        // `angularSize` still means what it meant when the whole sprite was drawn.
        val reach = kept.to - kept.from

        val format = DefaultVertexFormat.POSITION_TEX
        val built = ByteBufferBuilder.exactlySized(QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            // Vanilla's own corner and UV order, so a body on a one-day orbit is indistinguishable from
            // vanilla's sun rather than mirrored or upside down.
            builder.addVertex(-reach, 0.0f, -reach).setUv(u0, v0)
            builder.addVertex(reach, 0.0f, -reach).setUv(u1, v0)
            builder.addVertex(reach, 0.0f, reach).setUv(u1, v1)
            builder.addVertex(-reach, 0.0f, reach).setUv(u0, v1)
            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice().createBuffer({ "Ephemeris sky body quad" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
        return BodyQuad(built, sprite.u0, sprite.v0, sprite.u1, sprite.v1)
            .also { bodyQuads[shape to kept] = it }
    }

    /**
     * Which part of [shape] is the body — **all of it, unless we know better**.
     *
     * Vanilla's moon sprites have the sky painted around them: a 32 by 32 picture whose moon occupies the
     * middle 8 by 8 and whose surround is a dark blue night-sky gradient. That is invisible drawn additively,
     * where dark adds nothing, and an enormous dark square drawn covering. Cropping to the middle is exact —
     * every phase, including the new moon's faint disc, lies inside it, and nothing else does — where any
     * test on the *colours* has to guess where scenery stops and the body starts, and gets the new moon
     * wrong.
     *
     * **Vanilla's sun is deliberately not cropped.** What surrounds it is not sky but its own glow, a yellow
     * ramp reaching the sprite's edges, and cropping that would throw the corona away.
     *
     * A consumer's own texture is never cropped either: it is presumed to be drawn as it wants to be seen.
     */
    private fun keptOf(shape: Identifier): Kept =
        if (shape.namespace == Identifier.DEFAULT_NAMESPACE && shape.path.startsWith(VANILLAS_MOON_FOLDER)) {
            VANILLAS_MOON
        } else {
            WHOLE_SPRITE
        }

    /** A window into a sprite, as a fraction of it in both axes. */
    private data class Kept(val from: Float, val to: Float)

    private val WHOLE_SPRITE = Kept(0.0f, 1.0f)

    /**
     * The middle 8 by 8 of vanilla's 32 by 32 moon sprites — measured, not guessed. Every phase's content
     * lies within `x 12..19, y 12..19` and none outside it; `CelestialTextureCheck` holds that.
     */
    private val VANILLAS_MOON = Kept(12.0f / 32.0f, 20.0f / 32.0f)

    private const val VANILLAS_MOON_FOLDER = "moon/"

    /**
     * The unit slab every deck is drawn from, built once and shared. Corners are `±1`; [drawCloudDeck]
     * scales them to the deck's width and thickness, and the only per-vertex datum is a face brightness
     * in the colour's red channel.
     *
     * No interior subdivision, because the roil is read per fragment rather than per vertex.
     */
    private fun slab(): GpuBuffer = slabBuffer ?: buildSlab().also { slabBuffer = it }

    private fun buildSlab(): GpuBuffer {
        val format = DefaultVertexFormat.POSITION_COLOR
        return ByteBufferBuilder.exactlySized(SLAB_QUADS * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)

            fun corner(x: Float, y: Float, z: Float, brightness: Float) {
                builder.addVertex(x, y, z).setColor(brightness, brightness, brightness, 1.0f)
            }

            fun quad(brightness: Float, corners: List<Triple<Float, Float, Float>>) {
                for ((x, y, z) in corners) corner(x, y, z, brightness)
            }

            // Winding is irrelevant; the pipeline draws both faces.
            quad(TOP_BRIGHTNESS, listOf(t(-1, 1, -1), t(-1, 1, 1), t(1, 1, 1), t(1, 1, -1)))
            quad(BOTTOM_BRIGHTNESS, listOf(t(-1, -1, -1), t(1, -1, -1), t(1, -1, 1), t(-1, -1, 1)))
            quad(SIDE_BRIGHTNESS, listOf(t(1, 1, -1), t(1, 1, 1), t(1, -1, 1), t(1, -1, -1)))
            quad(SIDE_BRIGHTNESS, listOf(t(-1, 1, 1), t(-1, 1, -1), t(-1, -1, -1), t(-1, -1, 1)))
            quad(SIDE_BRIGHTNESS, listOf(t(1, 1, 1), t(-1, 1, 1), t(-1, -1, 1), t(1, -1, 1)))
            quad(SIDE_BRIGHTNESS, listOf(t(-1, 1, -1), t(1, 1, -1), t(1, -1, -1), t(-1, -1, -1)))

            builder.buildOrThrow().use { mesh ->
                RenderSystem.getDevice().createBuffer({ "Ephemeris cloud slab" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
            }
        }
    }

    /** Just to keep the corner tables above readable as coordinates rather than as float noise. */
    private fun t(x: Int, y: Int, z: Int) = Triple(x.toFloat(), y.toFloat(), z.toFloat())

    /** This level's stars, built once and kept. */
    private fun starfieldOf(seed: Long, count: Int, starSize: Float): Starfield = starfields.getOrPut(Triple(seed, count, starSize)) {
        buildStarfield(seed, count, starSize)
    }

    /**
     * Places [count] stars on the sky sphere, each a small quad lying flat against it, carrying its own
     * tint and twinkle.
     *
     * Placed rather than rejected, unlike vanilla's — it samples a cube and drops what falls outside, so
     * "1500" is an attempt rather than a count. A writer asking for a number of stars should get it.
     */
    private fun buildStarfield(seed: Long, count: Int, starSize: Float): Starfield {
        val random = Random(seed)
        val starSphere = Sphere(STAR_DISTANCE)
        val format = DefaultVertexFormat.POSITION_TEX_COLOR
        return ByteBufferBuilder.exactlySized(count * QUAD_VERTICES * format.vertexSize).use { bytes ->
            val builder = BufferBuilder(bytes, PrimitiveTopology.QUADS, format)
            repeat(count) {
                val center = starSphere.randomSurfacePoint(random)
                val halfSize = (MIN_STAR_SIZE + random.nextDouble() * STAR_SIZE_VARIATION) * starSize
                val spin = random.nextDouble() * FULL_CIRCLE_RADIANS
                val tint = WARM_STAR.lerp(COOL_STAR, random.nextFloat())
                val phase = (random.nextDouble() * FULL_CIRCLE_RADIANS).toFloat()
                val rate = SLOWEST_TWINKLE_RATE * (1 + random.nextInt(TWINKLE_RATES))
                for (corner in starSphere.tangentQuad(center, halfSize, spin)) {
                    builder.addVertex(corner.x.toFloat(), corner.y.toFloat(), corner.z.toFloat())
                        .setUv(phase, rate)
                        .setColor(tint.red, tint.green, tint.blue, tint.alpha)
                }
            }
            builder.buildOrThrow().use { mesh ->
                val buffer = RenderSystem.getDevice()
                    .createBuffer({ "Ephemeris starfield" }, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer())
                Starfield(buffer, mesh.drawState().indexCount())
            }
        }
    }
}
