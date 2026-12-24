package co.voik.ephemeris.mixin;

import co.voik.ephemeris.RuntimeLevelResting;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Leaves a resting level out of the server's search for chunk work.
 *
 * <p>Between ticks the server asks every level in turn for a task, again for each task it runs, and an empty level
 * costs nearly as much to ask as a busy one. A chunk asked for in a resting level is not held up by this: a caller that
 * waits on one runs the level's tasks itself, a task sent from another thread still counts as pending here, and a
 * ticket wakes the level on the next tick. Neither loader has an event for it.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    public abstract int getPendingTasksCount();

    @Inject(method = "pollTask", at = @At("HEAD"), cancellable = true)
    private void ephemeris$nothingToDoWhileResting(CallbackInfoReturnable<Boolean> callback) {
        if (RuntimeLevelResting.INSTANCE.isResting(this.level) && this.getPendingTasksCount() == 0) {
            callback.setReturnValue(false);
        }
    }
}
