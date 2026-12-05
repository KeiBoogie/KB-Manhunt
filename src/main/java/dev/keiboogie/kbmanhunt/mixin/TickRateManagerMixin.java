package dev.keiboogie.kbmanhunt.mixin;

import dev.keiboogie.kbmanhunt.KBManhunt;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TickRateManager.class)
public abstract class TickRateManagerMixin {
	/**
	 * A frozen world still ticks anything a player is riding. When every rider is being held by the hunt, the
	 * boat, minecart or mount is held too.
	 */
	@Inject(method = "isEntityFrozen", at = @At("HEAD"), cancellable = true)
	private void kbmanhunt$holdRiddenVehicles(Entity entity, CallbackInfoReturnable<Boolean> cir) {
		if (!(entity instanceof Player) && !entity.level().isClientSide() && KBManhunt.holdsVehicle(entity)) {
			cir.setReturnValue(true);
		}
	}
}
