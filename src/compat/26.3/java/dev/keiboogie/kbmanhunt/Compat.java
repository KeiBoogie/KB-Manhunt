package dev.keiboogie.kbmanhunt;

import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.world.phys.Vec3;

/** The few calls whose names differ between game versions. This copy is for 26.3. */
public final class Compat {
	private Compat() {
	}

	/** Where the rider's game says the vehicle now is. */
	public static Vec3 vehicleTarget(ServerboundMoveVehiclePacket packet) {
		return packet.movingTo().position();
	}
}
