package dev.keiboogie.kbmanhunt.mixin;

import dev.keiboogie.kbmanhunt.Compat;
import dev.keiboogie.kbmanhunt.KBManhunt;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin {
	@Shadow
	public ServerPlayer player;

	/**
	 * The game already skips this whole method while a singleplayer world is paused. Do the same for everyone
	 * in a paused hunt, so potion timers, hunger, healing, fire, air and portals all wait.
	 */
	@Inject(method = "tickPlayer", at = @At("HEAD"), cancellable = true)
	private void kbmanhunt$skipWhilePaused(CallbackInfoReturnable<Boolean> cir) {
		if (KBManhunt.suspended(this.player)) {
			cir.setReturnValue(false);
		}
	}

	@Unique
	private int kbmanhunt$lastCorrectionTick = -1;

	/** Boats and mounts are steered by the rider's own game. A held rider's steering is refused and put back. */
	@Inject(method = "handleMoveVehicle", at = @At("HEAD"), cancellable = true)
	private void kbmanhunt$holdVehicle(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
		MinecraftServer server = this.player.level().getServer();

		// The first call arrives on the network thread and is re-run on the server thread; only act there.
		if (!server.isSameThread() || !KBManhunt.held(this.player)) {
			return;
		}

		Entity vehicle = this.player.getRootVehicle();

		if (vehicle != this.player) {
			// The rider's game answers every correction with another move packet. So only correct a packet that
			// really tries to move the vehicle, and at most once a tick: the two can never ping-pong.
			int tick = server.getTickCount();

			if (tick != this.kbmanhunt$lastCorrectionTick && Compat.vehicleTarget(packet).distanceToSqr(vehicle.position()) > 1.0E-8) {
				this.kbmanhunt$lastCorrectionTick = tick;
				// Put it back, and throw away the speed the rider's game is building up by holding a key.
				vehicle.setDeltaMovement(Vec3.ZERO);
				this.player.connection.send(new ClientboundSetEntityMotionPacket(vehicle));
				this.player.connection.send(ClientboundMoveVehiclePacket.fromEntity(vehicle));
			}
		}

		ci.cancel();
	}
}
