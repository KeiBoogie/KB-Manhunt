package dev.keiboogie.kbmanhunt.mixin;

import dev.keiboogie.kbmanhunt.KBManhunt;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EnderDragonFight.class)
public abstract class EnderDragonFightMixin {
	/** Called once the dragon's death animation finishes. */
	@Inject(method = "setDragonKilled", at = @At("HEAD"))
	private void kbmanhunt$dragonKilled(EnderDragon dragon, CallbackInfo ci) {
		if (KBManhunt.hunt() != null) {
			KBManhunt.hunt().onDragonKilled();
		}
	}
}
