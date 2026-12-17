package co.voik.ephemeris.mixin;

import co.voik.ephemeris.LevelClockManager;
import co.voik.ephemeris.LevelClocks;
import co.voik.ephemeris.LevelWeather;
import co.voik.ephemeris.RuntimeLevelResting;
import co.voik.ephemeris.RuntimeLevelSeeds;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.clock.ServerClockManager;
import net.minecraft.world.level.saveddata.WeatherData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BooleanSupplier;

/**
 * Lets a level keep weather of its own — see {@link LevelWeather} for what that buys and why it is needed.
 *
 * <p><b>Why a Mixin.</b> {@code setRainLevel} and {@code setThunderLevel} are public, so the <i>state</i>
 * could be overwritten every tick without one — but that fights {@code advanceWeatherCycle} on every tick,
 * sends two packets where one would do, and still cannot own the timers, so the natural cycle and
 * {@code /weather} would stay global. No loader event carries which weather data a level uses, and a Mixin
 * on {@code MinecraftServer.getWeatherData} would be broader and would not know the calling level. This
 * method is the narrowest seam there is: two classes in the game read it.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {

    /**
     * The seed a runtime level generates from, where it has one of its own.
     *
     * <p><b>Everything that decides terrain reads this one method.</b> The chunk cache builds its
     * {@code RandomState} from it while this level's constructor is still running, and structure placement
     * asks it ever afterwards — so two levels sharing a world share their terrain unless something answers
     * differently. Vanilla has nowhere to put a second seed; NeoForge added {@code LevelStem}'s
     * {@code neoforge:seed_override} and Fabric has no equivalent, so reaching for that would compile
     * against the merged sources and fail on the loader that never had it.
     *
     * <p>Keyed by dimension because that is settled in {@code Level}'s own constructor, before the body
     * that asks. See {@code RuntimeLevelSeeds}.
     */
    @Inject(method = "getSeed", at = @At("HEAD"), cancellable = true)
    private void ephemeris$ownSeed(CallbackInfoReturnable<Long> callback) {
        Long own = RuntimeLevelSeeds.INSTANCE.of(((ServerLevel) (Object) this).dimension());
        if (own != null) {
            callback.setReturnValue(own);
        }
    }

    @Inject(method = "getWeatherData", at = @At("HEAD"), cancellable = true)
    private void ephemeris$ownWeather(CallbackInfoReturnable<WeatherData> callback) {
        WeatherData own = LevelWeather.INSTANCE.of((ServerLevel) (Object) this);
        if (own != null) {
            callback.setReturnValue(own);
        }
    }

    /**
     * Opens a level under its own weather, where it has some.
     *
     * <p>The constructor sets the rain and thunder a level opens with from the server's schedule rather than from
     * {@code getWeatherData}, so a level of its own weather opened in the overworld's, which then took five seconds to
     * fade into its own.
     */
    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;getWeatherData()Lnet/minecraft/world/level/saveddata/WeatherData;"))
    private WeatherData ephemeris$openUnderOwnWeather(MinecraftServer server) {
        WeatherData own = LevelWeather.INSTANCE.of((ServerLevel) (Object) this);
        return own != null ? own : server.getWeatherData();
    }

    /**
     * Tells only this level's own players that its weather changed.
     *
     * <p><b>Four of the cycle's packets go to everybody, and in vanilla that is right</b>: the start and the
     * stop of rain, and the rain and thunder levels sent after a change, are broadcast without a dimension
     * because every dimension shares one schedule. Once a level has a schedule of its own they are a leak.
     * The client sets its rain level straight from them — zero on a start, one on a stop — and the level
     * those players are in never sends a correction, because nothing about it has changed. An Age's rain
     * beginning or ending therefore left a phantom downpour, or a phantom clear, over a player in another
     * dimension: rain that the server said was not there, with the sound and the drops but no change in
     * the sky.
     *
     * <p>The two level-change packets after them are already scoped to the dimension, which is vanilla
     * saying it which way it meant these to go.
     *
     * <p>NeoForge patches all four into the dimension-scoped call already, so there it finds nothing to redirect.
     */
    @Redirect(
            method = "advanceWeatherCycle",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/players/PlayerList;broadcastAll(Lnet/minecraft/network/protocol/Packet;)V"),
            require = 0)
    private void ephemeris$tellOnlyThisLevel(PlayerList players, Packet<?> packet) {
        players.broadcastAll(packet, ((ServerLevel) (Object) this).dimension());
    }

    /**
     * The level's own clocks, where it keeps a day of its own ({@link LevelClocks}).
     *
     * <p><b>Nearly everything that reads the time asks this method</b> rather than the server: the timelines
     * the attribute system bakes in this level's constructor, the day count villagers restock by, sieges, the
     * loot time check. There is no event on either loader and no data that could say it, the clock registry
     * being frozen at startup.
     */
    @Inject(method = "clockManager", at = @At("HEAD"), cancellable = true)
    private void ephemeris$ownClock(CallbackInfoReturnable<ServerClockManager> callback) {
        LevelClockManager own = LevelClocks.managerFor((ServerLevel) (Object) this);
        if (own != null) {
            callback.setReturnValue(own);
        }
    }

    /**
     * Skips the tick of a level closed since the tick loop began: the loop walks a copy of the levels on both
     * loaders ({@code MinecraftServerMixin} on Fabric, NeoForge's own array), so it can still reach one.
     */
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void ephemeris$notOnceClosed(BooleanSupplier haveTime, CallbackInfo callback) {
        ServerLevel level = (ServerLevel) (Object) this;
        if (level.getServer().getLevel(level.dimension()) != level) {
            callback.cancel();
        }
    }

    /**
     * Skips the tick of a runtime level that is resting — see {@link RuntimeLevelResting} for which and why.
     *
     * <p>At the head, so nothing of the tick happens, Fabric's level-tick events included. NeoForge fires its own
     * around the call to this, outside it, so a NeoForge listener still hears a resting level tick.
     */
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void ephemeris$notWhileResting(BooleanSupplier haveTime, CallbackInfo callback) {
        if (RuntimeLevelResting.rests((ServerLevel) (Object) this)) {
            callback.cancel();
        }
    }

    /** Runs the level's own clock as the level runs its time, so it stops where the tick rate stops it. */
    @Inject(method = "tickTime", at = @At("HEAD"))
    private void ephemeris$tickOwnClock(CallbackInfo callback) {
        LevelClocks.tick((ServerLevel) (Object) this);
    }

    /**
     * Wakes the sleepers into this level's own morning rather than the server's.
     *
     * <p>Vanilla moves the default clock through the server's manager, which for a level sharing the
     * overworld's clock moved the overworld's morning for everybody. Asking the level instead is the same
     * call for a level that keeps no clock of its own.
     */
    @Redirect(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;clockManager()Lnet/minecraft/world/clock/ServerClockManager;"))
    private ServerClockManager ephemeris$wakeIntoThisLevelsMorning(MinecraftServer server) {
        return ((ServerLevel) (Object) this).clockManager();
    }
}
