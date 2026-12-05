package dev.keiboogie.kbmanhunt;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.portal.TeleportTransition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KBManhunt implements ModInitializer {
	public static final String MOD_ID = "kbmanhunt";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	private static volatile Hunt hunt;

	public static Hunt hunt() {
		return hunt;
	}

	static boolean frozen(Player player) {
		Hunt h = hunt;
		return h != null && player instanceof ServerPlayer sp && h.isFrozen(sp);
	}

	/** Server thread only. Held in place by the hunt (paused, or a hunter in the head start). */
	public static boolean held(ServerPlayer player) {
		Hunt h = hunt;
		return h != null && h.isFrozen(player);
	}

	/** Server thread only. The hunt is paused and this player's own clock is stopped with it. */
	public static boolean suspended(ServerPlayer player) {
		Hunt h = hunt;
		return h != null && h.isSuspended(player);
	}

	/** Server thread only. A vehicle whose riders are all held. */
	public static boolean holdsVehicle(Entity vehicle) {
		Hunt h = hunt;
		return h != null && h.holdsVehicle(vehicle);
	}

	/** Server thread only. Where a dead player respawns if the hunt wants them back where they died; null for the usual spot. */
	public static TeleportTransition respawnAt(ServerPlayer player, TeleportTransition.PostTeleportTransition after) {
		Hunt h = hunt;
		return h == null ? null : h.respawnAt(player, after);
	}

	@Override
	public void onInitialize() {
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			hunt = new Hunt(server);
			hunt.load();
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			if (hunt != null) {
				hunt.onServerStopping();
			}
		});
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			if (hunt != null) {
				hunt.save();
			}

			hunt = null;
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			if (hunt != null) {
				hunt.tick();
			}
		});

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			if (hunt != null) {
				hunt.onJoin(handler.player);
			}
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			if (hunt != null) {
				hunt.onDisconnect(handler.player);
			}
		});

		// Nobody takes damage while frozen (paused, or a hunter waiting out the head start).
		ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> !(entity instanceof ServerPlayer p && frozen(p)));
		ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
			if (hunt != null && entity instanceof ServerPlayer p) {
				hunt.onPlayerDeath(p);
			}
		});
		ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
			if (hunt != null) {
				hunt.onRespawn(newPlayer);
			}
		});

		// Frozen players can look around and chat, but can't touch anything.
		UseItemCallback.EVENT.register((player, level, hand) -> {
			if (hunt != null && player instanceof ServerPlayer sp && hunt.onUseTracker(sp, hand)) {
				return InteractionResult.SUCCESS;
			}

			return frozen(player) ? InteractionResult.FAIL : InteractionResult.PASS;
		});
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> frozen(player) ? InteractionResult.FAIL : InteractionResult.PASS);
		UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> frozen(player) ? InteractionResult.FAIL : InteractionResult.PASS);
		AttackBlockCallback.EVENT.register((player, level, hand, pos, dir) -> frozen(player) ? InteractionResult.FAIL : InteractionResult.PASS);
		AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) -> frozen(player) ? InteractionResult.FAIL : InteractionResult.PASS);
		PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, be) -> !frozen(player));

		CommandRegistrationCallback.EVENT.register((dispatcher, context, selection) -> HuntCommands.register(dispatcher));

		String test = System.getProperty("kbmanhunt.selftest");

		if (test != null) {
			try {
				Class.forName("dev.keiboogie.kbmanhunt.SelfTest").getMethod("register", String.class).invoke(null, test);
			} catch (ReflectiveOperationException e) {
				LOGGER.warn("Self-test not available", e);
			}
		}
	}
}
