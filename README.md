# Ephemeris

Dimensions made after the server has started, on **Fabric and NeoForge from one codebase** — and the seams
to decide what they look like once they exist.

An ephemeris is a table of where the sky's bodies will be. These worlds do not outlast the save.

Minecraft **26.1.2**. CC0 (public domain).

## What it does

```kotlin
val level = RuntimeLevels.open(
    server,
    Identifier.fromNamespaceAndPath("yourmod", "somewhere"),
    RuntimeLevelConfig(dimensionType, generator, seed),
)
```

That is the whole of creating one. It is idempotent, so re-opening a level after a restart is the same call
that made it — there is no "create" that fails on the second boot and no "load" that fails on the first.
`RuntimeLevels.delete` closes one and discards its saved chunks, fenced so it can only ever reach a
dimension folder inside the world it was given.

**Nothing persists these for you.** Vanilla does not write them to `level.dat` and will not rebuild them at
boot, and that is the right place for the decision: whatever decided a level should exist knows how to
describe it. Re-opening is `open` again with the same id.

**A runtime level's saved data is written on threads of Ephemeris's own** (`RuntimeLevelSaving`). Vanilla's I/O
pool starts a thread on the server thread for each write that finds none idle, which with a couple of hundred
levels held every save for seconds. Levels Ephemeris did not open keep vanilla's pool, so their saves never
wait behind a runtime level's.

**A runtime level nothing is using can rest** (`RuntimeLevelResting`): it is not ticked at all, and its clock,
weather and everything else wait where they were. One rests only once it has had no player, no chunk ticket and
no chunk loaded for ten seconds, and only past the `keepAwake` most recently used, which a caller sets from its
own config and which keeps every level awake by default. Asking for a chunk in a resting level wakes it on the
next tick. Between ticks the server asks every level for chunk work, once for each task it runs, and a resting one is
left out of that too, or a couple of hundred empty levels would slow every chunk loaded anywhere. `isResting` lets a caller skip its own per-level work for one.

### How it works, and why that matters

Vanilla already builds levels exactly this way — just earlier. `MinecraftServer` constructs every
non-overworld level from `(executor, storageSource, DerivedLevelData(…), dimension, stem)` and puts it in
its `levels` map. Ephemeris does the same thing later. The cost is **four access-widener lines and no
Mixin at all** for the level itself.

The `LevelStem` registry is deliberately untouched, and that is the finding the whole approach rests on:
`ServerLevel`'s constructor takes a stem *directly*, and every vanilla reader of `Registries.LEVEL_STEM` is
a startup or world-creation path — the boot loop, the datapack loader, the world-select screen, the
optimise-world tool. Nothing reads it during play. So a runtime level needs no registry surgery, and is
invisible to exactly the machinery that has no business creating it.

## Attachment points

```kotlin
RuntimeLevelEvents.whenOpened { level -> … }   // however it came to exist, including a replay on boot
RuntimeLevelEvents.whenClosing { level -> … }  // while it is still usable
```

Registered once, called for every runtime level. This exists because using a library that only *returns*
the level means anything that has to know later gets wired by hand at every call site — which works until
there are three of them.

`LevelWeather.source { level -> … }` gives a level a weather schedule of its own. 26.1 keeps one
`WeatherData` on the server and every dimension computes from it; hand a level its own and vanilla does the
rest — the cycle, the timers, `isRainingAt`, mob spawning, snow and ice, `/weather`, and **the client needs
nothing at all**.

`ephemeris:daytime` is an item model property that makes a clock item read the hour a level is lit as, and
spin where there is no sun to read. Vanilla's `clock.json` falls through to a random spin outside the
overworld; point its fallback at this property.

## Appearance

Three rungs, and the convenient road is the same road as the escape hatch.

**Say what a level looks like** and every client that needs to know is told, now and on every future join:

```kotlin
LevelAppearance.give(level, LevelLook(SkySpec.drawn(suns = 2, moons = 0, …), air, corners))
```

There is deliberately no separate "send" — sending *is* what changing means, so there is no call to forget
and no way for a client to disagree with the server about a place. Delivery is eager by default and should
stay that way for almost everyone; `lazily()` exists for the thousands-of-levels case, and comes with a
watchdog that names any route which forgot to call `expecting` rather than letting the wrong sky be silent.

`SkyRules`, carried in the same object, decides two things vanilla never had to answer. **When is it day**
in a sky with several suns — while any is up, while one named one is, or leave vanilla's clock alone and let
the visuals disagree. And **how the horizon is painted** when more than one sun is near it: each paints its
own band at its own bearing in its own colour, added, shared out, or nearest only. Under `auto`, whatever
day and night settle to reaches hostile spawning, phantoms, sleeping, daylight sensors and the block
lighting, because 26.1 derives all of them from one number.

**A level can repaint what grows in it** — `Look.grass`, `Look.foliage`, `Look.dryFoliage`, on the level as
a whole or on any one biome through `corners`. Vanilla resolves those three off the biome, so the obvious
route is to write a colour onto `minecraft:forest` — and that repaints every forest in every world,
including the overworld's. These are answered *per level* instead and the biome registry is never touched,
which is the same reasoning that keeps a runtime dimension out of `LevelStem`.

Grass keeps the biome's own `grass_color_modifier` where that modifier reads the colour it is handed — a
dark forest stays darkened — and skips it where it does not, because vanilla's swamp modifier ignores its
base outright and would throw your colour away. Leaves are answered by wrapping the tint *source* rather than
by hooking a renderer — Fabric's Indigo brings its own and a renderer hook is a bet on which is installed —
because vanilla's leaves are three different things: oak and its kin ask the biome, spruce and birch
carry a *constant* that never does, and cherry and pale oak carry no tint source at all. All of them follow
a level that repaints its foliage. **Azalea does not and cannot** — its model is built on `cube_all`, whose
faces carry no `tintindex`, so no tint is ever multiplied into them however it is arrived at. The colour is baked into the chunk mesh
when a section compiles, so changing one after the fact means dropping what was baked — `LevelLooks.whenTold`
fires for that, and `GroundTints.forget` is what the built-in client hangs off it. Water is deliberately not
here: it is a fluid tint and a different problem.

`Orbit.liftDegrees` carries a body off its great circle so it can stop setting at all. A great circle
centred on the observer is half above the horizon by construction, so nothing else can produce a midnight
sun; lay a path flat and lift it, and the sun circles at exactly that height all day.

Cloud decks are cut from a **texture**, read the way vanilla reads its own `clouds.png` — a grid of
12-block cells, cloud wherever a pixel is opaque. So the silhouette is vanilla's, at any height you like,
and a deck wanting thinner or thicker cover supplies a different picture rather than asking for a number.
`CloudDeck.solid(...)` is the other kind: an unbroken ceiling, with the roil as its only relief.

**The texture decides where there is cloud; the roil decides the tone of the cloud that is there.** Two
separate things, and worth keeping separate — one moves the clouds, the other stirs their surface.

A level can have a **wind** (`LevelLook.wind`): a bearing, a strength, and a swing of a few degrees either way
from one day to the next, all drawn from a seed so every client reads the same air. Clouds, vanilla's and
decks alike, are carried along it, faster the harder it blows, and rain and snow lean with it. The light
particles (smoke, ash, leaves, spores, snow and dust) drift downwind, and past half its strength the wind lifts
debris off the ground around the player, dust the colour of what it blew off. `LevelWind.now` answers which way
it blows on either side, for anything of a consumer's own that should drift with it, and `LevelWind.blowInstead`
lays a wind of the consumer's own over the level's for as long as it keeps saying so, as a storm brings its own.

A body **adds** to the sky or **covers** it — `Blending`. Vanilla adds both its sun and its moon, because
its celestial sprites carry no alpha at all: they are indexed colour with no `tRNS`, and vanilla's moon has
a night-sky gradient painted around it. Ephemeris crops that away — a moon sprite is 32 by 32 with the moon
in the middle 8 by 8 — so a body can cover, which is how a moon eclipses a sun, something vanilla cannot do.

**An eclipse is answered, not only drawn.** `Eclipse.of(spec, time)` says how much of each sun a nearer
covering body hides, by their discs rather than their sprites, and `Eclipse.passagesBetween` finds every one
coming. Under `auto`, the day under an eclipse darkens with it, to night's own at totality, so hostile spawning
follows; on the client the light, sky, fog and clouds go with it, and a corona, the diamond ring and a sunset on
every side show near totality. A phase cycle marked `lit_by_sun` takes its shape from where the moon stands
against the first sun, so a moon crossing one is new.

The crop is **vanilla's moon only**. Its sun is left whole, because what surrounds *it* is not sky but its
own corona; and a texture of yours is left whole because it is presumed drawn as you want it seen.
`SpriteCuts.register(shape, pipeline)` is there for one that needs a rule of its own.

**A sprite's colours can be drawn as others** — a `Palette` on `Appearance.Sprite`, keyed by how bright each
texel is. Each entry is premultiplied: its colour is the light it gives and its alpha how much of the sky it
hides, so one body can cover with its disc and add with its glow. That is the only way to draw a dark sun,
since adding a dark colour adds next to nothing. `Palette.ofVanillaSun(centre, ring, rim, glow)` keys
vanilla's sun by its own four colours; a palette replaces the tint in the drawing.

**Keep the vocabulary, bring your own transport** — `LevelLooks.remember(dimension, look)` on the client,
filled from your own packet, config, or rule.

**Or draw it yourself.** `LevelRendering.sky { moment -> … }`, `.clouds { … }`, `.horizon { … }`,
`.environment { … }`. A
renderer decides for itself whether it applies, because the interesting cases are dynamic and a
registration keyed by dimension cannot express them. Return `false` and the next renderer is asked; if none
claims it, vanilla draws its own.

**Or bend what is drawn without claiming it.** `.environment { level, layers -> … }` lays attribute layers over
a level's air, and `.horizonHeight { level, camera -> … }` stands the sunrise fan taller or lower — a multiple
of vanilla's height, applied to vanilla's fan and to this library's own alike. Neither claims: every one
registered is applied, so two mods that each tint the fog or stretch the glow compose.

**Or hang something in the sky without claiming it.** `.skyOverlay { moment -> … }` draws over the sun, moon and
stars; `.skyBackdrop { moment -> listOf(SkyShapes(quads, blend)) }` hangs shapes of your own *behind* them, on
vanilla's sky as well as one of this library's, and `moment.starTurn` carries a point fixed among the stars to
where it stands this frame. A backdrop answers with data rather than drawing, because on vanilla's sky its
shapes go into the pass vanilla already has open, and are uploaded before it is.

This rung exists because 26.1 closed every other one: `DimensionSpecialEffects` is gone, Fabric API dropped
`DimensionRenderingRegistry`, and a dimension type still cannot carry appearance to the client. Every mod
that wants a sky of its own writes the same two Mixins, and two mods that do fight over the same seam.

### Creatures wrapped in a swirl

**Say which creatures are drawn in a charged creeper's swirl**, an entity at a time, and every living renderer
draws it — a player's, a modded creature's — over the creature's own model:

```kotlin
EntitySwirls.drawWhere { entity -> entity.uuid in charged }
```

Each loader has half of this and neither the whole: a layer for every renderer is an event on both, but carrying a
flag from an entity to its render state is an event on NeoForge only. One Mixin on `LivingEntityRenderer` does both
on either.

### The view shaken

**Say how hard the view shakes**, asked every frame, and the hardest of everything that says so shakes it — the
picture only, never where the player looks or aims, and as much as the screen effects slider allows:

```kotlin
CameraShake.shakenBy { if (somethingLandedClose) 0.8f else 0.0f }
```

Neither loader has the whole of this: NeoForge's camera-angles event turns the player's own view, and Fabric has
nothing. One injection at the end of vanilla's hurt tilt does it on either.

### Rendering a level that is not the player's

Portals, mirrors, camera feeds and preview panels all draw a level into a target that is not the window,
and **nothing in the client renderer says which level a frame is for**:
`SkyRenderer.renderSunMoonAndStars` takes angles and no level, `LevelRenderer.renderLevel` reaches
`Minecraft.getMainRenderTarget()` for itself, and `gameRenderer.mainCamera` is the player's wherever you
read it. Code hanging off those seams asks `Minecraft.getInstance()` and is right only while there is one
of everything — so a second level breaks all of it at once, and *silently*, drawing the player's sky into
somebody else's window.

Declare the missing context and everything downstream follows it:

```kotlin
OffscreenLevelRender.drawing(previewLevel, onto = panelTarget, from = orbitCamera) {
    previewRenderer.renderLevel(…)
}
```

Renderers registered above never need it. **Every moment carries the level being drawn, the target being
drawn onto, and the camera it is seen through** — read those rather than reaching for `Minecraft` and your
renderer works off-screen for free, with nothing to remember and nothing to revisit when the next one is
written. The scope is only for what cannot be reached that way: deciding which level a moment is *for*, and
giving a shared singleton canvas somewhere to draw.

**The level is lit by its own lightmap inside the scope**, its sky and ambient light read from the camera it is
seen through rather than from where the player stands — so a daylit level seen from a cave is daylit. Brightness,
night vision and darkness stay the player's, being the viewer's eyes. Open the scope where no render pass is open.

Render thread only, and it nests. **One known gap:** block colours are asked for during section
compilation, on a worker thread, so a leaf in an off-screen level is tinted for the player's level instead.
That wants the level threaded through section compilation, which is vanilla's to give and does not.

## Using it

Ephemeris is **a mod, not a plain library**, on both loaders — because on NeoForge a nested library jar
lives outside the game module layer and cannot see the Kotlin standard library that Kotlin For Forge
provides. Declare it as a dependency; do not bundle it.

Written in Kotlin, callable from Java (`RuntimeLevels.INSTANCE`, and the `fun interface`s are SAM types).

## Notes

`notes/day-and-night.md` is how a sky decides the day, and the record of everything built into one.
`notes/renderer-compatibility.md` is an open audit: which of the client hooks stand on a seam every
renderer shares and which are bets on vanilla's own, after Fabric's Indigo cost three walks on a leaf.
`notes/sky-limits.md` is what a per-level sky can and cannot change, and why.

## Building

Java 25 (`.sdkmanrc` pins `25.0.4-tem`). Always the wrapper.

```bash
./gradlew build          # both loaders
./gradlew :common:test   # the checks
```
