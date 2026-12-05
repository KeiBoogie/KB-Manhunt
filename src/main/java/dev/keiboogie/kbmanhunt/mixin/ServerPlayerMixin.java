package dev.keiboogie.kbmanhunt.mixin;

import dev.keiboogie.kbmanhunt.KBManhunt;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
	/** Someone who's out respawns where they died instead of at their bed or the world spawn (which is left as it was). */
	@Inject(method = "findRespawnPositionAndUseSpawnBlock", at = @At("HEAD"), cancellable = true)
	private void kbmanhunt$respawnWhereTheyDied(boolean consumeSpawnBlock, TeleportTransition.PostTeleportTransition after, CallbackInfoReturnable<TeleportTransition> cir) {
		TeleportTransition there = KBManhunt.respawnAt((ServerPlayer) (Object) this, after);

		if (there != null) {
			cir.setReturnValue(there);
		}
	}
}
