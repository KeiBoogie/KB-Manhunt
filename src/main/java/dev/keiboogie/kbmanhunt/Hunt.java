package dev.keiboogie.kbmanhunt;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** One hunt per world. Lives as long as the server (or the singleplayer world) is running. */
public final class Hunt {
	public enum Role {
		RUNNER, HUNTER
	}

	public enum Winner {
		RUNNERS, HUNTERS, NONE
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final String TRACKER_TAG = "kbmanhunt_tracker";
	/** What tracker compasses were tagged with before the mod was renamed from PauseHunt; some are still in inventories. */
	private static final String OLD_TRACKER_TAG = "pausehunt_tracker";
	private static final Identifier FREEZE_SPEED = Identifier.fromNamespaceAndPath(KBManhunt.MOD_ID, "freeze_speed");
	private static final Identifier FREEZE_JUMP = Identifier.fromNamespaceAndPath(KBManhunt.MOD_ID, "freeze_jump");
	private static final Identifier FREEZE_GRAVITY = Identifier.fromNamespaceAndPath(KBManhunt.MOD_ID, "freeze_gravity");

	private record Anchor(ResourceKey<Level> dim, double x, double y, double z, double fallDistance) {
	}

	private record Target(UUID runner, GlobalPos pos, Component text) {
	}

	private final MinecraftServer server;
	private final Path file;
	HuntState s = new HuntState();
	private boolean dirty;
	private long ticks;
	private int resumeTicksLeft = -1;
	private final Map<UUID, Anchor> anchors = new HashMap<>();
	private int pausedTicks;
	private long watchedGameTime = -1;
	private boolean freezeWarned;
	/** Wins across every world, kept in the config folder. */
	final Wins wins;

	/** Who is online. Swapped out by the development self-test. */
	Function<UUID, ServerPlayer> lookup;
	Supplier<Collection<ServerPlayer>> onlinePlayers;

	Hunt(MinecraftServer server) {
		this.server = server;
		this.file = server.getWorldPath(LevelResource.ROOT).resolve("kbmanhunt.json");
		// Worlds and wins from when the mod was called PauseHunt carry on under the new names.
		adoptOldFile(file.resolveSibling("pausehunt.json"), file);
		this.lookup = id -> server.getPlayerList().getPlayer(id);
		this.onlinePlayers = () -> new ArrayList<>(server.getPlayerList().getPlayers());
		Path winsFile = FabricLoader.getInstance().getConfigDir().resolve("kbmanhunt-wins.json");
		adoptOldFile(winsFile.resolveSibling("pausehunt-wins.json"), winsFile);
		this.wins = Wins.load(winsFile);
	}

	// ------------------------------------------------------------------ saving

	/** Moves a file saved under the mod's old name to the new one, unless the new one already exists. */
	static void adoptOldFile(Path old, Path now) {
		if (Files.exists(old) && !Files.exists(now)) {
			try {
				Files.move(old, now);
				KBManhunt.LOGGER.info("Carried {} over to {}", old.getFileName(), now.getFileName());
			} catch (Exception e) {
				KBManhunt.LOGGER.warn("Could not carry {} over to {}: {}", old, now, e.toString());
			}
		}
	}

	void load() {
		HuntState loaded = null;

		if (Files.exists(file)) {
			try (Reader r = Files.newBufferedReader(file)) {
				loaded = GSON.fromJson(r, HuntState.class);
			} catch (Exception e) {
				KBManhunt.LOGGER.warn("Could not read {}: {}", file, e.toString());
			}
		}

		s = loaded == null ? new HuntState() : loaded;
		s.fillMissing();

		// A hunt that was running when the world closed comes back paused, waiting for everyone.
		if (s.phase == HuntState.Phase.RUNNING) {
			s.phase = HuntState.Phase.PAUSED;
			s.pausedByHost = false;
			s.pauseReason = "the world was reloaded";
		}

		resumeTicksLeft = -1;
		applyWorldFreeze();
		Wins.removeLegacy(server);

		if (s.phase == HuntState.Phase.PAUSED) {
			KBManhunt.LOGGER.info("Manhunt is paused ({}). It resumes when every hunter and runner is back.", s.pauseReason);
		}

		save();
	}

	void save() {
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");

			try (Writer w = Files.newBufferedWriter(tmp)) {
				GSON.toJson(s, w);
			}

			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			dirty = false;
		} catch (Exception e) {
			try {
				try (Writer w = Files.newBufferedWriter(file)) {
					GSON.toJson(s, w);
				}

				dirty = false;
			} catch (Exception e2) {
				KBManhunt.LOGGER.warn("Could not save {}: {}", file, e2.toString());
			}
		}
	}

	void onServerStopping() {
		if (s.phase == HuntState.Phase.RUNNING) {
			s.phase = HuntState.Phase.PAUSED;
			s.pausedByHost = false;
			s.pauseReason = "the world was closed";
		}

		resumeTicksLeft = -1;
		save();
	}

	// ------------------------------------------------------------------ roles

	static UUID uuid(String id) {
		try {
			return UUID.fromString(id);
		} catch (Exception e) {
			return null;
		}
	}

	boolean isRunner(UUID id) {
		return s.runners.containsKey(id.toString());
	}

	boolean isHunter(UUID id) {
		return s.hunters.containsKey(id.toString());
	}

	boolean isEliminated(UUID id) {
		return s.eliminated.contains(id.toString());
	}

	/** Runners still in the game, plus every hunter. These are the people the hunt waits for. */
	boolean isActive(UUID id) {
		return (isRunner(id) && !isEliminated(id)) || isHunter(id);
	}

	List<UUID> activeIds() {
		List<UUID> out = new ArrayList<>();

		for (String id : s.runners.keySet()) {
			if (!s.eliminated.contains(id)) {
				UUID u = uuid(id);

				if (u != null) {
					out.add(u);
				}
			}
		}

		for (String id : s.hunters.keySet()) {
			UUID u = uuid(id);

			if (u != null) {
				out.add(u);
			}
		}

		return out;
	}

	List<UUID> livingRunners() {
		List<UUID> out = new ArrayList<>();

		for (String id : s.runners.keySet()) {
			UUID u = uuid(id);

			if (u != null && !s.eliminated.contains(id)) {
				out.add(u);
			}
		}

		return out;
	}

	String nameOf(UUID id) {
		String n = s.runners.get(id.toString());

		if (n == null) {
			n = s.hunters.get(id.toString());
		}

		return n == null ? id.toString() : n;
	}

	List<String> missingNames() {
		List<String> out = new ArrayList<>();

		for (UUID id : activeIds()) {
			if (lookup.apply(id) == null) {
				out.add(nameOf(id));
			}
		}

		return out;
	}

	Component assign(ServerPlayer p, Role role) {
		String id = p.getUUID().toString();
		String name = p.getScoreboardName();
		s.runners.remove(id);
		s.hunters.remove(id);
		s.targets.remove(id);

		if (role == Role.RUNNER) {
			s.runners.put(id, name);

			if (s.phase != HuntState.Phase.IDLE) {
				s.eliminated.remove(id);
				s.livesLeft.putIfAbsent(id, s.runnerLives);
			}
		} else {
			s.hunters.put(id, name);
		}

		save();
		return Component.literal(name + " is now a " + (role == Role.RUNNER ? "runner" : "hunter") + ".");
	}

	/** Removes someone by name, online or not. Returns null if nobody matched. */
	Component remove(String name) {
		String found = null;

		for (Map<String, String> map : List.of(s.runners, s.hunters)) {
			for (Map.Entry<String, String> e : map.entrySet()) {
				if (e.getValue().equalsIgnoreCase(name)) {
					found = e.getKey();
				}
			}
		}

		if (found == null) {
			return null;
		}

		String shown = s.runners.containsKey(found) ? s.runners.get(found) : s.hunters.get(found);
		s.runners.remove(found);
		s.hunters.remove(found);
		s.targets.remove(found);
		s.livesLeft.remove(found);
		s.eliminated.remove(found);
		UUID u = uuid(found);

		if (u != null) {
			ServerPlayer p = lookup.apply(u);

			if (p != null) {
				release(p);
			}
		}

		save();

		if (s.phase != HuntState.Phase.IDLE && livingRunners().isEmpty()) {
			end(Winner.NONE, "no runners are left in the hunt");
		}

		return Component.literal(shown + " is out of the hunt and won't be waited for.");
	}

	List<String> roleNames() {
		List<String> out = new ArrayList<>(s.runners.values());
		out.addAll(s.hunters.values());
		return out;
	}

	List<String> runnerNames() {
		List<String> out = new ArrayList<>();

		for (UUID id : livingRunners()) {
			out.add(nameOf(id));
		}

		return out;
	}

	// ------------------------------------------------------------------ match flow

	/** Returns an error message, or null when the hunt started. */
	String start(int headStartOverride) {
		if (s.phase != HuntState.Phase.IDLE) {
			return "A hunt is already going. Use /manhunt stop first.";
		}

		if (s.runners.isEmpty() || s.hunters.isEmpty()) {
			return "Pick at least one runner and one hunter first: /manhunt runner <player> and /manhunt hunter <player>.";
		}

		s.eliminated.clear();
		List<String> missing = missingNames();

		if (!missing.isEmpty()) {
			return "Waiting for " + String.join(", ", missing) + " to join. Use /manhunt remove <name> to play without them.";
		}

		s.livesLeft.clear();

		for (String id : s.runners.keySet()) {
			s.livesLeft.put(id, s.runnerLives);
		}

		s.targets.clear();
		s.lastSeen.clear();
		s.elapsedTicks = 0;
		int headStart = headStartOverride >= 0 ? headStartOverride : s.headStartSeconds;
		s.headStartTicksLeft = headStart * 20;
		s.pauseReason = "";
		s.pausedByHost = false;
		s.lastResult = "";
		s.spectateAt.clear();
		s.spectateOnJoin.clear();
		resumeTicksLeft = -1;
		anchors.clear();

		for (UUID id : activeIds()) {
			ServerPlayer p = lookup.apply(id);

			if (p == null) {
				continue;
			}

			if (p.gameMode() == GameType.SPECTATOR) {
				p.setGameMode(GameType.SURVIVAL);
			}

			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5.0F);
			p.clearFire();

			if (isRunner(id)) {
				title(p, Component.literal("Run!").withStyle(ChatFormatting.GREEN),
						Component.literal(s.runnerLives > 1 ? "Kill the dragon. You have " + s.runnerLives + " lives." : "Kill the dragon. Don't die."));
			} else {
				title(p, Component.literal("Hunt!").withStyle(ChatFormatting.RED),
						Component.literal(headStart > 0 ? "Head start: " + headStart + " seconds" : "Stop the runners"));
			}
		}

		s.phase = HuntState.Phase.RUNNING;
		applyWorldFreeze();
		maintainCompasses();
		broadcast(Component.literal("The hunt is on! Runners: " + String.join(", ", s.runners.values()) + ". Hunters: "
				+ String.join(", ", s.hunters.values()) + (headStart > 0 ? ". Hunters wait " + headStart + "s." : ".")));
		save();
		return null;
	}

	/** Pauses a running hunt. */
	void pause(String reason, boolean byHost) {
		if (s.phase == HuntState.Phase.IDLE) {
			return;
		}

		boolean wasRunning = s.phase == HuntState.Phase.RUNNING;
		boolean wasCountingDown = resumeTicksLeft >= 0;
		s.phase = HuntState.Phase.PAUSED;
		s.pausedByHost = s.pausedByHost || byHost;
		s.pauseReason = reason;
		resumeTicksLeft = -1;
		pausedTicks = 0;
		watchedGameTime = -1;
		freezeWarned = false;
		applyWorldFreeze();

		// Like the pause menu in singleplayer: any open chest, furnace or trade screen closes.
		for (ServerPlayer p : onlinePlayers.get()) {
			if (isActive(p.getUUID()) && p.containerMenu != p.inventoryMenu) {
				p.closeContainer();
			}
		}

		if (wasRunning || wasCountingDown) {
			for (ServerPlayer p : onlinePlayers.get()) {
				if (isActive(p.getUUID())) {
					title(p, Component.literal("Paused").withStyle(ChatFormatting.YELLOW), Component.literal(capitalise(reason)));
				}
			}
		}

		broadcast(Component.literal("Paused: " + reason + "."
				+ (s.pausedByHost ? " The host can /manhunt resume." : " It resumes when everyone is back.")));
		save();
	}

	/** Starts the resume countdown, whoever is missing. */
	void resume() {
		if (s.phase != HuntState.Phase.PAUSED) {
			return;
		}

		s.pausedByHost = false;
		startCountdown();
	}

	private void startCountdown() {
		resumeTicksLeft = s.resumeCountdownSeconds * 20;
		List<String> missing = missingNames();
		broadcast(Component.literal((missing.isEmpty() ? "Everyone's here. " : "Resuming without " + String.join(", ", missing) + ". ")
				+ "Back on in " + s.resumeCountdownSeconds + " seconds."));
	}

	private void resumeNow() {
		s.phase = HuntState.Phase.RUNNING;
		s.pauseReason = "";
		s.pausedByHost = false;
		resumeTicksLeft = -1;
		applyWorldFreeze();
		leavePause();

		for (ServerPlayer p : onlinePlayers.get()) {
			if (isActive(p.getUUID())) {
				title(p, Component.literal("Go!").withStyle(ChatFormatting.GREEN), Component.empty());
			}
		}

		save();
	}

	/** Releases everyone who was suspended and refreshes what their client shows (potion timers, inventory). */
	private void leavePause() {
		for (ServerPlayer p : onlinePlayers.get()) {
			if (!anchors.containsKey(p.getUUID())) {
				continue;
			}

			release(p);

			for (MobEffectInstance effect : p.getActiveEffects()) {
				p.connection.send(new ClientboundUpdateMobEffectPacket(p.getId(), effect, false));
			}

			p.containerMenu.sendAllDataToRemote();
		}
	}

	void end(Winner winner, String why) {
		if (s.phase == HuntState.Phase.IDLE) {
			return;
		}

		boolean wasPaused = s.phase == HuntState.Phase.PAUSED;
		s.phase = HuntState.Phase.IDLE;
		s.headStartTicksLeft = 0;
		s.pausedByHost = false;
		s.pauseReason = "";
		resumeTicksLeft = -1;
		applyWorldFreeze();

		if (wasPaused) {
			leavePause();
		}

		for (ServerPlayer p : onlinePlayers.get()) {
			release(p);
		}

		anchors.clear();
		String time = formatTime(s.elapsedTicks);
		Component head = switch (winner) {
			case RUNNERS -> Component.literal("Runners win!").withStyle(ChatFormatting.GREEN);
			case HUNTERS -> Component.literal("Hunters win!").withStyle(ChatFormatting.RED);
			case NONE -> Component.literal("Hunt over").withStyle(ChatFormatting.YELLOW);
		};

		for (ServerPlayer p : onlinePlayers.get()) {
			title(p, head, Component.literal(time));
		}

		s.lastResult = winner.name() + " " + time + " (" + why + ")";
		broadcast(head.copy().append(Component.literal(" " + capitalise(why) + ". Time: " + time + " (pauses not counted).").withStyle(ChatFormatting.WHITE)));

		if (winner != Winner.NONE) {
			// The whole winning team gets the win, including runners who were already out.
			wins.addWins(winner == Winner.HUNTERS ? s.hunters : s.runners, winner == Winner.HUNTERS);
			wins.save();
			wins.refreshViewers(server);
			spectateAfterWin();
		}

		maintainCompasses();
		save();
	}

	/** Game over: everyone in the hunt watches as a spectator, from wherever they are (or where they died). */
	private void spectateAfterWin() {
		List<String> everyone = new ArrayList<>(s.runners.keySet());
		everyone.addAll(s.hunters.keySet());

		for (String key : everyone) {
			UUID id = uuid(key);
			ServerPlayer p = id == null ? null : lookup.apply(id);

			if (p == null) {
				s.spectateOnJoin.add(key);
			} else if (p.isDeadOrDying()) {
				// Still on the death screen: they come back where they died (see respawnAt), then onRespawn makes them a spectator.
				s.spectateAt.putIfAbsent(key, spotOf(p));
			} else {
				p.setGameMode(GameType.SPECTATOR);
			}
		}
	}

	static HuntState.Spot spotOf(ServerPlayer p) {
		HuntState.Spot spot = new HuntState.Spot();
		spot.dim = p.level().dimension().identifier().toString();
		spot.x = p.getX();
		spot.y = p.getY();
		spot.z = p.getZ();
		spot.yRot = p.getYRot();
		spot.xRot = p.getXRot();
		return spot;
	}

	/**
	 * Where a dead player comes back when they press Respawn: where they died, if they're out. Null means the usual
	 * spawn point (bed, anchor or world spawn).
	 */
	TeleportTransition respawnAt(ServerPlayer p, TeleportTransition.PostTeleportTransition after) {
		HuntState.Spot spot = s.spectateAt.get(p.getUUID().toString());

		if (spot == null || !p.isDeadOrDying()) {
			return null;
		}

		Identifier dimId = Identifier.tryParse(spot.dim);
		ServerLevel level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));

		if (level == null) {
			return null;
		}

		// Died in the void or above the build limit: still somewhere to watch from.
		double y = Math.max(level.getMinY(), Math.min(level.getMaxY(), spot.y));
		return new TeleportTransition(level, new Vec3(spot.x, y, spot.z), Vec3.ZERO, spot.yRot, spot.xRot, after);
	}

	public void onDragonKilled() {
		if (s.phase != HuntState.Phase.IDLE) {
			end(Winner.RUNNERS, "the dragon is dead");
		}
	}

	void onPlayerDeath(ServerPlayer p) {
		UUID id = p.getUUID();

		if (s.phase == HuntState.Phase.IDLE || !isRunner(id) || isEliminated(id)) {
			return;
		}

		String key = id.toString();
		int left = s.livesLeft.getOrDefault(key, 1) - 1;
		s.livesLeft.put(key, Math.max(0, left));

		if (left > 0) {
			broadcast(Component.literal(p.getScoreboardName() + " died. " + left + (left == 1 ? " life" : " lives") + " left."));
			save();
			return;
		}

		s.eliminated.add(key);
		anchors.remove(id);
		// They watch the rest from where they died, as a spectator.
		s.spectateAt.put(key, spotOf(p));
		broadcast(Component.literal(p.getScoreboardName() + " is out!"));
		save();

		if (livingRunners().isEmpty()) {
			end(Winner.HUNTERS, "every runner is out");
		}
	}

	void onRespawn(ServerPlayer p) {
		// Hold a respawned player where they respawned, not where they died.
		anchors.remove(p.getUUID());

		// Out, or dead when the hunt was won: back where they died (respawnAt put them there), as a spectator.
		if (s.spectateAt.remove(p.getUUID().toString()) != null) {
			p.setGameMode(GameType.SPECTATOR);
			save();
			return;
		}

		if (s.phase != HuntState.Phase.IDLE && isRunner(p.getUUID()) && isEliminated(p.getUUID())) {
			p.setGameMode(GameType.SPECTATOR);
		}
	}

	void onJoin(ServerPlayer p) {
		UUID id = p.getUUID();
		String key = id.toString();

		// Keep names fresh (Bedrock players can change gamertag).
		if (s.runners.containsKey(key)) {
			s.runners.put(key, p.getScoreboardName());
		}

		if (s.hunters.containsKey(key)) {
			s.hunters.put(key, p.getScoreboardName());
		}

		if (s.phase != HuntState.Phase.IDLE && isRunner(id) && isEliminated(id)) {
			p.setGameMode(GameType.SPECTATOR);
		}

		// Missed the end of a hunt that was won: a spectator like everyone else.
		if (s.phase == HuntState.Phase.IDLE && s.spectateOnJoin.remove(key) && !p.isDeadOrDying()) {
			p.setGameMode(GameType.SPECTATOR);
		}

		// Everyone who has ever been in a world with the mod gets a row on the win board.
		if (wins.seen(id, p.getScoreboardName())) {
			wins.save();
			wins.refreshViewers(server);
		}

		if (s.phase == HuntState.Phase.PAUSED && isActive(id)) {
			List<String> missing = missingNames();
			p.sendSystemMessage(prefix(Component.literal("The hunt is paused"
					+ (missing.isEmpty() ? "." : ". Still waiting for " + String.join(", ", missing) + "."))));
		}

		dirty = true;
	}

	void onDisconnect(ServerPlayer p) {
		UUID id = p.getUUID();
		release(p);
		wins.stopViewing(id);

		if (s.phase == HuntState.Phase.IDLE || !isActive(id)) {
			return;
		}

		if (s.phase == HuntState.Phase.RUNNING || resumeTicksLeft >= 0) {
			pause(p.getScoreboardName() + " left the game", false);
		} else {
			broadcast(Component.literal(p.getScoreboardName() + " left. Still paused."));
		}
	}

	// ------------------------------------------------------------------ ticking

	void tick() {
		ticks++;

		switch (s.phase) {
			case IDLE -> freeze(Set.of());
			case RUNNING -> tickRunning();
			case PAUSED -> tickPaused();
		}

		if (ticks % 20 == 0) {
			maintainCompasses();

			if (dirty) {
				save();
			}
		}
	}

	private void tickRunning() {
		s.elapsedTicks++;
		Set<UUID> frozen = Set.of();

		if (s.headStartTicksLeft > 0) {
			s.headStartTicksLeft--;
			frozen = new HashSet<>();

			for (String id : s.hunters.keySet()) {
				UUID u = uuid(id);

				if (u != null) {
					frozen.add(u);
				}
			}

			if (s.headStartTicksLeft % 20 == 0) {
				int sec = s.headStartTicksLeft / 20;

				for (ServerPlayer p : onlinePlayers.get()) {
					if (isHunter(p.getUUID())) {
						if (sec > 0) {
							p.sendSystemMessage(Component.literal("Head start: " + sec + "s").withStyle(ChatFormatting.YELLOW), true);
						} else {
							title(p, Component.literal("Go get them!").withStyle(ChatFormatting.RED), Component.empty());
						}
					}
				}

				if (sec == 0) {
					broadcast(Component.literal("Hunters are free!"));
				}
			}
		}

		freeze(frozen);

		if (ticks % 10 == 0) {
			recordLastSeen();
			updateTrackers();
		}

		if (ticks % 20 == 0) {
			dirty = true;
		}
	}

	private void tickPaused() {
		pausedTicks++;
		keepWorldFrozen();
		freeze(new HashSet<>(activeIds()));

		if (resumeTicksLeft >= 0) {
			if (resumeTicksLeft % 20 == 0 && resumeTicksLeft > 0) {
				int sec = resumeTicksLeft / 20;

				for (ServerPlayer p : onlinePlayers.get()) {
					if (isActive(p.getUUID())) {
						title(p, Component.literal("Resuming in " + sec).withStyle(ChatFormatting.YELLOW), Component.empty());
					}
				}
			}

			if (resumeTicksLeft == 0) {
				resumeNow();
				return;
			}

			resumeTicksLeft--;
			return;
		}

		List<String> missing = missingNames();

		if (s.autoResume && !s.pausedByHost && missing.isEmpty()) {
			startCountdown();
			return;
		}

		if (ticks % 40 == 0) {
			Component bar = s.pausedByHost
					? Component.literal("Paused by the host").withStyle(ChatFormatting.YELLOW)
					: Component.literal("Paused: waiting for " + (missing.isEmpty() ? "the host" : String.join(", ", missing))).withStyle(ChatFormatting.YELLOW);

			for (ServerPlayer p : onlinePlayers.get()) {
				if (isActive(p.getUUID())) {
					p.sendSystemMessage(bar, true);
				}
			}
		}
	}

	// ------------------------------------------------------------------ freezing

	/** Held in place: either the hunt is paused, or this is a hunter waiting out the head start. */
	public boolean isFrozen(ServerPlayer p) {
		return anchors.containsKey(p.getUUID());
	}

	/**
	 * Paused, and this player is part of the hunt. Nothing about them should change until it resumes:
	 * no potion timers, hunger, healing, burning, drowning or portal trips. The server skips their tick,
	 * exactly as it does for the pause menu in singleplayer.
	 */
	public boolean isSuspended(ServerPlayer p) {
		return s.phase == HuntState.Phase.PAUSED && anchors.containsKey(p.getUUID());
	}

	/** True for a boat, minecart or mount whose riders are all being held, so it must not move either. */
	public boolean holdsVehicle(Entity vehicle) {
		if (anchors.isEmpty() || vehicle.getPassengers().isEmpty()) {
			return false;
		}

		boolean any = false;

		for (Entity passenger : vehicle.getIndirectPassengers()) {
			if (passenger instanceof ServerPlayer sp) {
				if (!anchors.containsKey(sp.getUUID())) {
					return false;
				}

				any = true;
			}
		}

		return any;
	}

	private void freeze(Set<UUID> ids) {
		for (ServerPlayer p : onlinePlayers.get()) {
			if (ids.contains(p.getUUID())) {
				holdInPlace(p);
			} else {
				release(p);
			}
		}

		anchors.keySet().retainAll(ids);
	}

	private void holdInPlace(ServerPlayer p) {
		ResourceKey<Level> dim = p.level().dimension();
		Anchor a = anchors.get(p.getUUID());
		boolean fresh = a == null || a.dim() != dim;

		if (fresh) {
			a = new Anchor(dim, p.getX(), p.getY(), p.getZ(), p.fallDistance);
			anchors.put(p.getUUID(), a);
		}

		// No walking, no jumping, and no gravity, so someone caught mid-jump or mid-fall hangs in the air.
		addModifier(p, Attributes.MOVEMENT_SPEED, FREEZE_SPEED);
		addModifier(p, Attributes.JUMP_STRENGTH, FREEZE_JUMP);
		addModifier(p, Attributes.GRAVITY, FREEZE_GRAVITY);

		if (fresh) {
			// Normally these reach the player's game a tick later, which is long enough to start falling again.
			// Send them now, ahead of the position below.
			List<AttributeInstance> changed = new ArrayList<>();

			for (Holder<Attribute> attribute : List.of(Attributes.MOVEMENT_SPEED, Attributes.JUMP_STRENGTH, Attributes.GRAVITY)) {
				AttributeInstance inst = p.getAttribute(attribute);

				if (inst != null) {
					changed.add(inst);
				}
			}

			p.connection.send(new ClientboundUpdateAttributesPacket(p.getId(), changed));
		}

		if (p.isPassenger()) {
			// Riding: the boat, minecart or mount is what gets held (see holdsVehicle). Kill its momentum once.
			if (fresh) {
				stopVehicle(p);
			}

			return;
		}

		if (fresh || p.distanceToSqr(a.x(), a.y(), a.z()) > 0.04) {
			// Exact spot, zero momentum, and the view direction is left alone.
			p.connection.teleport(new PositionMoveRotation(new Vec3(a.x(), a.y(), a.z()), Vec3.ZERO, 0.0F, 0.0F), Set.of(Relative.Y_ROT, Relative.X_ROT));
		}

		p.setDeltaMovement(Vec3.ZERO);
	}

	private void release(ServerPlayer p) {
		Anchor a = anchors.remove(p.getUUID());
		removeModifier(p, Attributes.MOVEMENT_SPEED, FREEZE_SPEED);
		removeModifier(p, Attributes.JUMP_STRENGTH, FREEZE_JUMP);
		removeModifier(p, Attributes.GRAVITY, FREEZE_GRAVITY);

		if (a != null) {
			// A fall that was interrupted carries on as the same fall.
			p.fallDistance = a.fallDistance();

			if (p.isPassenger()) {
				// Whatever speed the rider's own game built up by holding a key while held is thrown away.
				stopVehicle(p);
			}
		}
	}

	private static void stopVehicle(ServerPlayer p) {
		Entity vehicle = p.getRootVehicle();
		vehicle.setDeltaMovement(Vec3.ZERO);
		p.connection.send(new ClientboundSetEntityMotionPacket(vehicle));
	}

	private static void addModifier(ServerPlayer p, Holder<Attribute> attribute, Identifier id) {
		AttributeInstance inst = p.getAttribute(attribute);

		if (inst != null && !inst.hasModifier(id)) {
			inst.addTransientModifier(new AttributeModifier(id, -1.0, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
		}
	}

	private static void removeModifier(ServerPlayer p, Holder<Attribute> attribute, Identifier id) {
		AttributeInstance inst = p.getAttribute(attribute);

		if (inst != null && inst.hasModifier(id)) {
			inst.removeModifier(id);
		}
	}

	/**
	 * While paused the whole world is tick-frozen, the same thing /tick freeze does: mobs, projectiles, the
	 * day/night clock, weather, furnaces, crops, water and lava all stop.
	 */
	private void applyWorldFreeze() {
		boolean want = s.phase == HuntState.Phase.PAUSED && s.freezeWorldWhilePaused;

		if (want) {
			freezeWorld();
		} else if (s.worldFrozenByUs) {
			if (server.tickRateManager().isFrozen()) {
				server.tickRateManager().setFrozen(false);
			}

			s.worldFrozenByUs = false;
		}
	}

	private void freezeWorld() {
		ServerTickRateManager ticks = server.tickRateManager();

		if (ticks.isSprinting()) {
			ticks.stopSprinting();
		}

		if (ticks.isSteppingForward()) {
			ticks.stopStepping();
		}

		if (!ticks.isFrozen()) {
			ticks.setFrozen(true);
			s.worldFrozenByUs = true;
		}
	}

	boolean worldIsFrozen() {
		return server.tickRateManager().isFrozen() && !server.tickRateManager().isSteppingForward() && !server.tickRateManager().isSprinting();
	}

	/**
	 * Runs every tick of a pause. Re-freezes the world if a command or another mod un-froze it, and tells the
	 * host if the world still isn't holding still, instead of failing quietly.
	 */
	private void keepWorldFrozen() {
		if (!s.freezeWorldWhilePaused) {
			return;
		}

		if (!worldIsFrozen()) {
			freezeWorld();
		}

		if (pausedTicks % 20 != 0) {
			return;
		}

		long now = server.overworld().getGameTime();

		if (pausedTicks >= 40 && watchedGameTime >= 0 && now - watchedGameTime > 2 && !freezeWarned) {
			freezeWarned = true;
			KBManhunt.LOGGER.warn("The world clock moved {} ticks in one second of a paused hunt. Another mod is overriding tick freezing.", now - watchedGameTime);
			broadcast(Component.literal("Heads up: the world isn't staying frozen during this pause. Another mod is probably overriding /tick freeze.")
					.withStyle(ChatFormatting.RED));
		}

		watchedGameTime = now;
	}

	// ------------------------------------------------------------------ tracking

	static boolean isTracker(ItemStack stack) {
		if (!stack.is(Items.COMPASS)) {
			return false;
		}

		CustomData data = stack.get(DataComponents.CUSTOM_DATA);
		if (data == null) {
			return false;
		}

		CompoundTag tag = data.copyTag();
		return tag.contains(TRACKER_TAG) || tag.contains(OLD_TRACKER_TAG);
	}

	ItemStack makeTracker() {
		ItemStack c = new ItemStack(Items.COMPASS);
		c.set(DataComponents.CUSTOM_NAME, Component.literal("Runner Tracker").withStyle(st -> st.withItalic(false).withColor(ChatFormatting.GOLD)));
		CompoundTag tag = new CompoundTag();
		tag.putBoolean(TRACKER_TAG, true);
		c.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
		// Vanishes on death so runners can't pick one up.
		server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).get(Enchantments.VANISHING_CURSE).ifPresent(h -> c.enchant(h, 1));
		return c;
	}

	/** Hunters always have exactly the trackers they need; nobody else keeps one. */
	void maintainCompasses() {
		for (ServerPlayer p : onlinePlayers.get()) {
			boolean shouldHave = s.phase != HuntState.Phase.IDLE && isHunter(p.getUUID());
			Inventory inv = p.getInventory();
			int found = 0;

			for (int i = 0; i < inv.getContainerSize(); i++) {
				if (isTracker(inv.getItem(i))) {
					if (shouldHave) {
						found++;
					} else {
						inv.setItem(i, ItemStack.EMPTY);
					}
				}
			}

			if (shouldHave && found == 0 && !p.isDeadOrDying()) {
				inv.add(makeTracker());
			}
		}
	}

	private void recordLastSeen() {
		for (UUID id : livingRunners()) {
			ServerPlayer p = lookup.apply(id);

			if (p == null) {
				continue;
			}

			BlockPos pos = p.blockPosition();
			s.lastSeen.computeIfAbsent(id.toString(), k -> new HashMap<>())
					.put(p.level().dimension().identifier().toString(), new int[] {pos.getX(), pos.getY(), pos.getZ()});
		}
	}

	private UUID nearestRunner(ServerPlayer hunter) {
		ResourceKey<Level> dim = hunter.level().dimension();
		UUID best = null;
		double bestDist = Double.MAX_VALUE;

		for (UUID id : livingRunners()) {
			ServerPlayer r = lookup.apply(id);

			if (r != null && r.level().dimension() == dim) {
				double d = r.distanceToSqr(hunter);

				if (d < bestDist) {
					bestDist = d;
					best = id;
				}
			}
		}

		if (best != null) {
			return best;
		}

		String dimId = dim.identifier().toString();

		for (UUID id : livingRunners()) {
			Map<String, int[]> seen = s.lastSeen.get(id.toString());

			if (seen != null && seen.containsKey(dimId)) {
				return id;
			}
		}

		List<UUID> all = livingRunners();
		return all.isEmpty() ? null : all.get(0);
	}

	private Target resolveTarget(ServerPlayer hunter) {
		String chosen = s.targets.get(hunter.getUUID().toString());
		UUID runner = chosen == null ? null : uuid(chosen);

		if (runner == null || !isRunner(runner) || isEliminated(runner)) {
			runner = nearestRunner(hunter);
		}

		if (runner == null) {
			return new Target(null, null, Component.literal("No runners left to track"));
		}

		String name = nameOf(runner);
		ResourceKey<Level> dim = hunter.level().dimension();
		ServerPlayer r = lookup.apply(runner);

		if (r != null && r.level().dimension() == dim) {
			BlockPos pos = r.blockPosition();
			int dist = (int) Math.sqrt(hunter.distanceToSqr(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5));
			return new Target(runner, GlobalPos.of(dim, pos), Component.literal("Tracking " + name + " · " + dist + " blocks"));
		}

		Map<String, int[]> seen = s.lastSeen.get(runner.toString());
		int[] last = seen == null ? null : seen.get(dim.identifier().toString());

		if (last != null) {
			BlockPos pos = new BlockPos(last[0], last[1], last[2]);
			int dist = (int) Math.sqrt(hunter.distanceToSqr(last[0] + 0.5, last[1], last[2] + 0.5));
			String where = r == null ? " is offline" : " is in another dimension";
			return new Target(runner, GlobalPos.of(dim, pos), Component.literal(name + where + " · last seen " + dist + " blocks away"));
		}

		return new Target(runner, null, Component.literal(name + (r == null ? " is offline" : " has not been in this dimension")));
	}

	private void updateTrackers() {
		for (ServerPlayer p : onlinePlayers.get()) {
			if (!isHunter(p.getUUID())) {
				continue;
			}

			Target t = resolveTarget(p);
			LodestoneTracker lt = new LodestoneTracker(Optional.ofNullable(t.pos()), false);
			Inventory inv = p.getInventory();

			for (int i = 0; i < inv.getContainerSize(); i++) {
				ItemStack stack = inv.getItem(i);

				if (isTracker(stack) && !lt.equals(stack.get(DataComponents.LODESTONE_TRACKER))) {
					stack.set(DataComponents.LODESTONE_TRACKER, lt);
				}
			}

			if (isTracker(p.getMainHandItem()) || isTracker(p.getOffhandItem())) {
				p.sendSystemMessage(t.text().copy().withStyle(ChatFormatting.GOLD), true);
			}
		}
	}

	/** Using the tracker cycles through the runners, then back to "nearest". */
	boolean onUseTracker(ServerPlayer p, InteractionHand hand) {
		if (!isTracker(p.getItemInHand(hand)) || !isHunter(p.getUUID()) || s.phase == HuntState.Phase.IDLE) {
			return false;
		}

		List<UUID> runners = livingRunners();
		String key = p.getUUID().toString();
		String current = s.targets.get(key);
		int idx = current == null ? -1 : runners.indexOf(uuid(current));
		int next = idx + 1;

		if (next >= runners.size()) {
			s.targets.remove(key);
			p.sendSystemMessage(Component.literal("Tracking the nearest runner").withStyle(ChatFormatting.GOLD), true);
		} else {
			s.targets.put(key, runners.get(next).toString());
			p.sendSystemMessage(Component.literal("Tracking " + nameOf(runners.get(next))).withStyle(ChatFormatting.GOLD), true);
		}

		dirty = true;
		return true;
	}

	/** Returns an error, or null on success. */
	String track(ServerPlayer hunter, String runnerName) {
		if (!isHunter(hunter.getUUID())) {
			return "Only hunters have a tracker.";
		}

		if (runnerName == null) {
			s.targets.remove(hunter.getUUID().toString());
			dirty = true;
			return null;
		}

		for (UUID id : livingRunners()) {
			if (nameOf(id).equalsIgnoreCase(runnerName)) {
				s.targets.put(hunter.getUUID().toString(), id.toString());
				dirty = true;
				return null;
			}
		}

		return "No runner called " + runnerName + " is still in the hunt.";
	}

	void giveCompass(ServerPlayer p) {
		if (isHunter(p.getUUID()) && s.phase != HuntState.Phase.IDLE) {
			maintainCompasses();
		}
	}

	// ------------------------------------------------------------------ status and messages

	List<Component> status() {
		List<Component> out = new ArrayList<>();
		String phase = switch (s.phase) {
			case IDLE -> "No hunt running" + (s.lastResult.isEmpty() ? "" : " (last: " + s.lastResult + ")");
			case RUNNING -> "Running, " + formatTime(s.elapsedTicks) + (s.headStartTicksLeft > 0 ? ", head start " + (s.headStartTicksLeft / 20) + "s" : "");
			case PAUSED -> "Paused at " + formatTime(s.elapsedTicks) + " (" + s.pauseReason + ")"
					+ (resumeTicksLeft >= 0 ? ", resuming" : s.pausedByHost ? ", waiting for /manhunt resume" : missingNames().isEmpty() ? "" : ", waiting for " + String.join(", ", missingNames()));
		};
		out.add(Component.literal(phase));

		if (s.phase == HuntState.Phase.PAUSED) {
			out.add(Component.literal(worldIsFrozen() ? "World: frozen (mobs, day/night, furnaces, crops, water)" : "World: NOT frozen"));
		}

		List<String> r = new ArrayList<>();

		for (Map.Entry<String, String> e : s.runners.entrySet()) {
			UUID u = uuid(e.getKey());
			String tag = s.eliminated.contains(e.getKey()) ? "out"
					: (u != null && lookup.apply(u) != null ? "online" : "offline")
					+ (s.phase != HuntState.Phase.IDLE ? ", " + s.livesLeft.getOrDefault(e.getKey(), s.runnerLives) + " lives" : "");
			r.add(e.getValue() + " (" + tag + ")");
		}

		List<String> h = new ArrayList<>();

		for (Map.Entry<String, String> e : s.hunters.entrySet()) {
			UUID u = uuid(e.getKey());
			h.add(e.getValue() + " (" + (u != null && lookup.apply(u) != null ? "online" : "offline") + ")");
		}

		out.add(Component.literal("Runners: " + (r.isEmpty() ? "none" : String.join(", ", r))));
		out.add(Component.literal("Hunters: " + (h.isEmpty() ? "none" : String.join(", ", h))));
		out.add(Component.literal("Settings: " + s.runnerLives + (s.runnerLives == 1 ? " life" : " lives") + ", head start " + s.headStartSeconds
				+ "s, auto-resume " + (s.autoResume ? "on" : "off")));
		return out;
	}

	static String formatTime(long ticks) {
		long sec = ticks / 20;
		return String.format("%d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60);
	}

	private static String capitalise(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	static MutableComponent prefix(Component body) {
		return Component.literal("[Manhunt] ").withStyle(ChatFormatting.GOLD).append(body.copy().withStyle(ChatFormatting.WHITE));
	}

	void broadcast(Component body) {
		Component msg = prefix(body);
		KBManhunt.LOGGER.info(msg.getString());

		for (ServerPlayer p : onlinePlayers.get()) {
			p.sendSystemMessage(msg);
		}
	}

	static void title(ServerPlayer p, Component title, Component subtitle) {
		p.connection.send(new ClientboundSetTitlesAnimationPacket(5, 40, 10));
		p.connection.send(new ClientboundSetSubtitleTextPacket(subtitle));
		p.connection.send(new ClientboundSetTitleTextPacket(title));
	}

	// Self-test access
	int resumeTicksLeft() {
		return resumeTicksLeft;
	}
}
