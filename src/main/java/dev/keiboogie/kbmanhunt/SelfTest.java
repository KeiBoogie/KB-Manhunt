package dev.keiboogie.kbmanhunt;

import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.end.EnderDragonFight;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Dev-only. Drives the hunt through leave/rejoin/death/dragon/restart with stand-in players. Not shipped. */
public final class SelfTest {
	static final UUID RUNNER = UUID.fromString("00000000-0000-0000-0009-01f2a3b4c5d6");
	static final UUID HUNTER = UUID.fromString("5e1f0000-aaaa-4bbb-8ccc-000000000002");
	static int fails;

	public static void register(String phase) {
		if (phase.equals("3")) {
			ServerTickEvents.END_SERVER_TICK.register(new Live()::tick);
			return;
		}

		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			try {
				if (phase.equals("2")) {
					phase2(server);
				} else {
					phase1(server);
				}
			} catch (Throwable t) {
				fails++;
				KBManhunt.LOGGER.error("SELFTEST CRASH", t);
			}

			KBManhunt.LOGGER.info("SELFTEST PHASE {} FINISHED, {} failures", phase, fails);
			server.halt(false);
		});
	}

	static void check(String what, boolean ok) {
		if (!ok) {
			fails++;
		}

		KBManhunt.LOGGER.info("SELFTEST {} {}", ok ? "OK  " : "FAIL", what);
	}

	static void ticks(Hunt h, int n) {
		for (int i = 0; i < n; i++) {
			h.tick();
		}
	}

	static ServerPlayer fake(ServerLevel level, UUID id, String name, double x) {
		ServerPlayer p = FakePlayer.get(level, new GameProfile(id, name));
		p.snapTo(x, 100, 0.5);
		return p;
	}

	static ItemStack tracker(ServerPlayer p) {
		for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
			if (Hunt.isTracker(p.getInventory().getItem(i))) {
				return p.getInventory().getItem(i);
			}
		}

		return ItemStack.EMPTY;
	}

	static boolean worldBoardEmpty(MinecraftServer server) {
		net.minecraft.world.scores.Scoreboard sb = server.getScoreboard();
		return sb.getObjective(Wins.LEGACY_OBJECTIVE) == null && sb.getObjective(Wins.BOARD) == null && sb.getDisplayObjective(DisplaySlot.SIDEBAR) == null;
	}

	private static int[] winsOf(Hunt h, UUID id) {
		Wins.Row r = h.wins.d.players.get(id.toString());
		return r == null ? new int[] {0, 0} : new int[] {r.hunterWins, r.runnerWins};
	}

	/** The board's order: most wins in total first, ties alphabetical; a row for 0 wins too. */
	private static void rankingChecks() {
		Wins w = new Wins(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "kbmanhunt-wins-test.json"));
		String[][] rows = {{"alex", "3", "0"}, {"Sam", "1", "1"}, {"KeiBoogie", "0", "5"}, {"newbie", "0", "0"}, {"Bea", "1", "1"}};

		for (String[] r : rows) {
			UUID id = UUID.nameUUIDFromBytes(r[0].getBytes());
			w.seen(id, r[0]);
			Wins.Row row = w.d.players.get(id.toString());
			row.hunterWins = Integer.parseInt(r[1]);
			row.runnerWins = Integer.parseInt(r[2]);
		}

		List<String> order = w.ranked().stream().map(r -> r.name).toList();
		check("board sorted by total wins, not by name " + order, order.equals(List.of("KeiBoogie", "alex", "Bea", "Sam", "newbie")));
		List<String> table = w.table().stream().map(c -> c.getString()).toList();
		KBManhunt.LOGGER.info("SELFTEST note /manhunt wins prints: {}", table);
		check("/manhunt wins lists every row with both columns", table.size() == 6 && table.get(1).equals("1. KeiBoogie  0 · 5") && table.get(5).equals("5. newbie  0 · 0"));
		check("a renamed player keeps their row", !w.seen(UUID.nameUUIDFromBytes("Sam".getBytes()), "Sam") && w.seen(UUID.nameUUIDFromBytes("Sam".getBytes()), "Samuel")
				&& w.d.players.size() == 5);
	}

	private static int migrated(String json) {
		HuntState st = new com.google.gson.Gson().fromJson(json, HuntState.class);
		st.fillMissing();
		return st.headStartSeconds;
	}

	static void phase1(MinecraftServer server) {
		Hunt h = KBManhunt.hunt();
		ServerLevel level = server.overworld();
		Map<UUID, ServerPlayer> online = new LinkedHashMap<>();
		h.lookup = online::get;
		h.onlinePlayers = () -> java.util.List.copyOf(online.values());
		ServerPlayer runner = fake(level, RUNNER, ".BedrockRunner", 0.5);
		ServerPlayer hunter = fake(level, HUNTER, "JavaHunter", 60.5);
		online.put(RUNNER, runner);
		online.put(HUNTER, hunter);

		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt lives 2");
		check("/manhunt lives 2 sets runner lives", h.s.runnerLives == 2);
		h.assign(runner, Hunt.Role.RUNNER);
		h.assign(hunter, Hunt.Role.HUNTER);
		// The head start defaults to 30 seconds, and old saves still on the old default (0) move up to it.
		check("a new world defaults to a 30s head start", h.s.headStartSeconds == 30);
		check("/manhunt start with no number gives the 30s head start", h.start(-1) == null && h.s.headStartTicksLeft == 600);
		h.end(Hunt.Winner.NONE, "head start check");
		check("old save on the old default 0 becomes 30", migrated("{\"version\":1,\"headStartSeconds\":0}") == 30);
		check("old save with its own head start keeps it", migrated("{\"version\":1,\"headStartSeconds\":45}") == 45);
		check("new save that chose 0 keeps 0", migrated("{\"version\":2,\"headStartSeconds\":0}") == 0);
		check("first hunt starts", h.start(0) == null);
		ticks(h, 20);
		check("hunt is running", h.s.phase == HuntState.Phase.RUNNING);
		ItemStack t = tracker(hunter);
		check("hunter got a tracker compass", !t.isEmpty());
		LodestoneTracker lt = t.get(DataComponents.LODESTONE_TRACKER);
		check("tracker points at the runner (" + lt + ")", lt != null && lt.target().isPresent()
				&& lt.target().get().pos().equals(runner.blockPosition()) && lt.target().get().dimension() == Level.OVERWORLD);
		check("runner has no tracker", tracker(runner).isEmpty());

		// Hunter's connection drops.
		online.remove(HUNTER);
		h.onDisconnect(hunter);
		ticks(h, 2);
		check("disconnect pauses instead of ending", h.s.phase == HuntState.Phase.PAUSED && h.s.pauseReason.contains("JavaHunter"));
		check("world tick is frozen while paused", server.tickRateManager().isFrozen());
		check("runner is frozen", h.isFrozen(runner));
		long frozenAt = h.s.elapsedTicks;
		runner.setPos(20.5, 100, 20.5);
		ticks(h, 1);
		check("runner who tries to walk away is held in place", runner.distanceToSqr(0.5, 100, 0.5) < 0.1);
		boolean damage = ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(runner, level.damageSources().generic(), 5f);
		check("frozen runner can't be hurt", !damage);
		ticks(h, 400);
		check("still paused 20s later while the hunter is gone", h.s.phase == HuntState.Phase.PAUSED && h.resumeTicksLeft() < 0);
		check("runner counts as suspended while paused", h.isSuspended(runner) && h.isFrozen(runner));
		runner.setPos(30.5, 100, 30.5);
		h.onRespawn(runner);
		ticks(h, 2);
		check("a player who respawns mid-pause is held at the respawn point, not dragged back", runner.distanceToSqr(30.5, 100, 30.5) < 0.1);
		runner.fallDistance = 7.5;
		runner.setPos(0.5, 100, 0.5);
		h.onRespawn(runner);
		ticks(h, 2);
		check("paused time isn't counted", h.s.elapsedTicks == frozenAt);

		// Hunter reconnects.
		online.put(HUNTER, hunter);
		h.onJoin(hunter);
		ticks(h, 60);
		check("countdown running, still paused at 3s", h.s.phase == HuntState.Phase.PAUSED && h.resumeTicksLeft() >= 0);
		ticks(h, 50);
		check("resumed after the 5s countdown", h.s.phase == HuntState.Phase.RUNNING);
		check("an interrupted fall keeps its fall distance (" + runner.fallDistance + ")", runner.fallDistance == 7.5);
		check("nobody is suspended once it resumes", !h.isSuspended(runner) && !h.isFrozen(runner));
		runner.fallDistance = 0;
		check("world tick unfrozen", !server.tickRateManager().isFrozen());
		check("runner released", !h.isFrozen(runner));

		// Leaving during the countdown restarts the wait.
		h.pause("test", false);
		ticks(h, 2);
		check("countdown starts when nobody is missing", h.resumeTicksLeft() >= 0);
		online.remove(RUNNER);
		h.onDisconnect(runner);
		ticks(h, 200);
		check("runner leaving mid-countdown keeps it paused", h.s.phase == HuntState.Phase.PAUSED && h.resumeTicksLeft() < 0);
		online.put(RUNNER, runner);
		h.onJoin(runner);
		ticks(h, 110);
		check("resumes once the runner is back", h.s.phase == HuntState.Phase.RUNNING);

		// Host pause doesn't auto-resume.
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt pause");
		ticks(h, 300);
		check("/manhunt pause holds until /manhunt resume", h.s.phase == HuntState.Phase.PAUSED);
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt resume");
		ticks(h, 110);
		check("/manhunt resume resumes", h.s.phase == HuntState.Phase.RUNNING);

		// Forced resume without someone.
		online.remove(HUNTER);
		h.onDisconnect(hunter);
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt resume");
		ticks(h, 110);
		check("host can resume without a missing player", h.s.phase == HuntState.Phase.RUNNING);
		online.put(HUNTER, hunter);
		h.onJoin(hunter);
		ticks(h, 5);
		check("late player just rejoins the running hunt", h.s.phase == HuntState.Phase.RUNNING);

		// Deaths.
		int[] runnerWins0 = winsOf(h, RUNNER);
		int[] hunterWins0 = winsOf(h, HUNTER);
		h.onPlayerDeath(runner);
		check("runner with 2 lives keeps going after one death", h.s.phase == HuntState.Phase.RUNNING && h.s.livesLeft.get(RUNNER.toString()) == 1);
		check("a death that isn't their last doesn't send them back where they died", !h.s.spectateAt.containsKey(RUNNER.toString()));
		check("no win board on anyone's sidebar unless they ask", worldBoardEmpty(server));
		h.onPlayerDeath(runner);
		check("second death: hunters win", h.s.phase == HuntState.Phase.IDLE && h.s.lastResult.startsWith("HUNTERS"));
		check("the hunter got a hunter win, the runner nothing", winsOf(h, HUNTER)[0] == hunterWins0[0] + 1 && winsOf(h, HUNTER)[1] == hunterWins0[1]
				&& winsOf(h, RUNNER)[0] == runnerWins0[0] && winsOf(h, RUNNER)[1] == runnerWins0[1]);
		check("everyone in the hunt is a spectator after the win", runner.gameMode() == GameType.SPECTATOR && hunter.gameMode() == GameType.SPECTATOR);
		check("the runner who died comes back where they died", h.s.spectateAt.containsKey(RUNNER.toString()));
		check("nothing pops up on the sidebar after a win either", worldBoardEmpty(server));
		ticks(h, 20);
		check("tracker removed after the hunt", tracker(hunter).isEmpty());

		// Dragon kill through the real game hook.
		check("second hunt starts", h.start(0) == null);
		ticks(h, 20);
		ServerLevel end = server.getLevel(Level.END);
		EnderDragonFight fight = end == null ? null : end.getDragonFight();

		if (fight != null) {
			EnderDragon dragon = EntityTypes.ENDER_DRAGON.create(end, EntitySpawnReason.COMMAND);

			try {
				fight.setDragonKilled(dragon);
			} catch (Throwable e) {
				KBManhunt.LOGGER.info("SELFTEST note: setDragonKilled threw after the hook ran: {}", e.toString());
			}

			check("dragon kill: runners win", h.s.phase == HuntState.Phase.IDLE && h.s.lastResult.startsWith("RUNNERS"));
			check("the runner got a runner win", winsOf(h, RUNNER)[1] == runnerWins0[1] + 1 && winsOf(h, RUNNER)[0] == runnerWins0[0]);
			check("hunters' total unchanged by the runners' win", winsOf(h, HUNTER)[0] == hunterWins0[0] + 1);
			check("everyone is a spectator after the runners win too", runner.gameMode() == GameType.SPECTATOR && hunter.gameMode() == GameType.SPECTATOR);
		} else {
			check("End dimension has a dragon fight to test with", false);
		}

		// Compasses handed out before the rename (tagged pausehunt_tracker) are still trackers.
		net.minecraft.world.item.ItemStack oldCompass = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COMPASS);
		net.minecraft.nbt.CompoundTag oldTag = new net.minecraft.nbt.CompoundTag();
		oldTag.putBoolean("pausehunt_tracker", true);
		oldCompass.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(oldTag));
		check("tracker compasses from PauseHunt still count as trackers", Hunt.isTracker(oldCompass) && Hunt.isTracker(h.makeTracker())
				&& !Hunt.isTracker(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COMPASS)));

		// Third hunt, then the world closes mid-hunt.
		check("third hunt starts", h.start(0) == null);
		check("starting puts everyone back in survival", runner.gameMode() == GameType.SURVIVAL && hunter.gameMode() == GameType.SURVIVAL);
		check("starting forgets old respawn spots", h.s.spectateAt.isEmpty() && h.s.spectateOnJoin.isEmpty());
		rankingChecks();
		ticks(h, 200);
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt status");
		// Leave behind what 1.3.0 did: the win board on the world's own sidebar. Phase 2 checks it's gone after loading.
		net.minecraft.world.scores.Scoreboard sb = server.getScoreboard();
		net.minecraft.world.scores.Objective legacy = sb.addObjective(Wins.LEGACY_OBJECTIVE, net.minecraft.world.scores.criteria.ObjectiveCriteria.DUMMY,
				net.minecraft.network.chat.Component.literal("Wins"), net.minecraft.world.scores.criteria.ObjectiveCriteria.RenderType.INTEGER, false, null);
		sb.setDisplayObjective(DisplaySlot.SIDEBAR, legacy);
		KBManhunt.LOGGER.info("SELFTEST closing the world mid-hunt at {}", Hunt.formatTime(h.s.elapsedTicks));
	}

	static void phase2(MinecraftServer server) {
		Hunt h = KBManhunt.hunt();
		check("a world saved with 1.3.0's sidebar board loads without it", worldBoardEmpty(server));
		check("wins from before the restart are still there (hunter has " + winsOf(h, HUNTER)[0] + ")", winsOf(h, HUNTER)[0] >= 1 && winsOf(h, RUNNER)[1] >= 1);
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt status");
		check("after reopening, the hunt is paused, not over", h.s.phase == HuntState.Phase.PAUSED);
		check("reason says the world was reloaded/closed (" + h.s.pauseReason + ")", h.s.pauseReason.contains("world"));
		check("roles survived", h.s.runners.containsKey(RUNNER.toString()) && h.s.hunters.containsKey(HUNTER.toString()));
		check("hunt time survived (" + Hunt.formatTime(h.s.elapsedTicks) + ")", h.s.elapsedTicks >= 200);
		check("world is frozen until everyone is back", server.tickRateManager().isFrozen());
		long elapsed = h.s.elapsedTicks;

		ServerLevel level = server.overworld();
		Map<UUID, ServerPlayer> online = new LinkedHashMap<>();
		h.lookup = online::get;
		h.onlinePlayers = () -> java.util.List.copyOf(online.values());
		ticks(h, 300);
		check("nobody back yet: still paused", h.s.phase == HuntState.Phase.PAUSED && h.resumeTicksLeft() < 0);

		ServerPlayer hunter = fake(level, HUNTER, "JavaHunter", 60.5);
		online.put(HUNTER, hunter);
		h.onJoin(hunter);
		ticks(h, 300);
		check("host back but runner missing: still paused", h.s.phase == HuntState.Phase.PAUSED && h.resumeTicksLeft() < 0);

		ServerPlayer runner = fake(level, RUNNER, ".BedrockRunner", 0.5);
		online.put(RUNNER, runner);
		h.onJoin(runner);
		ticks(h, 110);
		check("everyone back: hunt resumes", h.s.phase == HuntState.Phase.RUNNING);
		check("timer carries on from where it stopped", h.s.elapsedTicks > elapsed && h.s.elapsedTicks < elapsed + 40);
		check("world unfrozen", !server.tickRateManager().isFrozen());
		ticks(h, 20);
		check("hunter has a tracker again", !tracker(hunter).isEmpty());
		h.end(Hunt.Winner.NONE, "test over");
	}

	/**
	 * Phase 3: lets the real server loop run and measures what actually stops while the hunt is paused:
	 * the game clock, the day/night clock, mobs, a falling item, flowing water and a burning furnace.
	 */
	static final class Live {
		record Snap(long gameTime, long dayClock, int cow, int zombie, int itemTicks, double itemY, int water, int furnaceLit) {
		}

		int n;
		int base = -1;
		ServerLevel level;
		Hunt h;
		final Map<UUID, ServerPlayer> online = new LinkedHashMap<>();
		ServerPlayer runner;
		ServerPlayer hunter;
		Entity cow;
		Entity zombie;
		Entity item;
		final BlockPos waterTop = new BlockPos(12, 250, 12);
		final BlockPos furnacePos = new BlockPos(8, 201, 8);
		Snap a;
		Snap c;
		Snap e;

		void tick(MinecraftServer server) {
			n++;

			try {
				step(server);
			} catch (Throwable t) {
				fails++;
				KBManhunt.LOGGER.error("SELFTEST CRASH", t);
				finish(server);
			}
		}

		void finish(MinecraftServer server) {
			KBManhunt.LOGGER.info("SELFTEST PHASE 3 FINISHED, {} failures", fails);
			server.halt(false);
		}

		Snap snap() throws Exception {
			int water = 0;
			BlockPos.MutableBlockPos p = waterTop.mutable();

			while (water < 300 && !level.getBlockState(p).getFluidState().isEmpty()) {
				water++;
				p.move(0, -1, 0);
			}

			AbstractFurnaceBlockEntity be = (AbstractFurnaceBlockEntity) level.getBlockEntity(furnacePos);
			Field lit = AbstractFurnaceBlockEntity.class.getDeclaredField("litTimeRemaining");
			lit.setAccessible(true);
			Snap s = new Snap(level.getGameTime(), level.getOverworldClockTime(), cow.tickCount, zombie.tickCount, item.tickCount, item.getY(), water,
					lit.getInt(be));
			KBManhunt.LOGGER.info("SELFTEST snapshot at test tick {}: {}", n - base, s);
			return s;
		}

		void moved(String window, Snap x, Snap y) {
			check(window + ": game clock runs (+" + (y.gameTime - x.gameTime) + ")", y.gameTime > x.gameTime);
			check(window + ": day/night clock runs (+" + (y.dayClock - x.dayClock) + ")", y.dayClock > x.dayClock);
			check(window + ": cow ticks (+" + (y.cow - x.cow) + ")", y.cow > x.cow);
			check(window + ": zombie ticks (+" + (y.zombie - x.zombie) + ")", y.zombie > x.zombie);
			check(window + ": dropped item falls (" + String.format("%.1f", y.itemY - x.itemY) + " blocks)", y.itemY < x.itemY - 1);
			check(window + ": water flows (+" + (y.water - x.water) + " blocks)", y.water > x.water);
			check(window + ": furnace burns (" + (y.furnaceLit - x.furnaceLit) + ")", y.furnaceLit < x.furnaceLit);
		}

		void stopped(String window, Snap x, Snap y) {
			check(window + ": game clock stopped (+" + (y.gameTime - x.gameTime) + ")", y.gameTime == x.gameTime);
			check(window + ": day/night clock stopped (+" + (y.dayClock - x.dayClock) + ")", y.dayClock == x.dayClock);
			check(window + ": cow frozen (+" + (y.cow - x.cow) + " ticks)", y.cow == x.cow);
			check(window + ": zombie frozen (+" + (y.zombie - x.zombie) + " ticks)", y.zombie == x.zombie);
			check(window + ": dropped item hangs in the air (" + String.format("%.2f", y.itemY - x.itemY) + " blocks)", y.itemY == x.itemY && y.itemTicks == x.itemTicks);
			check(window + ": water stopped (+" + (y.water - x.water) + " blocks)", y.water == x.water);
			check(window + ": furnace stopped (" + (y.furnaceLit - x.furnaceLit) + ")", y.furnaceLit == x.furnaceLit);
		}

		void step(MinecraftServer server) throws Exception {
			if (n == 1) {
				level = server.overworld();
				h = KBManhunt.hunt();

				for (int cx = -1; cx <= 2; cx++) {
					for (int cz = -1; cz <= 1; cz++) {
						level.setChunkForced(cx, cz, true);
					}
				}

				return;
			}

			if (base < 0) {
				if (n < 60 || !level.isLoaded(new BlockPos(8, 200, 8)) || !level.isLoaded(new BlockPos(20, 200, 8))) {
					if (n > 1500) {
						throw new IllegalStateException("test chunks never loaded");
					}

					return;
				}

				setup();
				base = n;
				return;
			}

			int t = n - base;

			if (t == 20) {
				a = snap();
			} else if (t == 60) {
				moved("before the hunt", a, snap());
				h.assign(runner, Hunt.Role.RUNNER);
				h.assign(hunter, Hunt.Role.HUNTER);
				check("hunt starts", h.start(0) == null);
			} else if (t == 70) {
				online.remove(HUNTER);
				h.onDisconnect(hunter);
				check("hunter disconnecting pauses the hunt", h.s.phase == HuntState.Phase.PAUSED);
			} else if (t == 75) {
				check("server reports the world as frozen", server.tickRateManager().isFrozen() && !server.tickRateManager().runsNormally());
				c = snap();
			} else if (t == 275) {
				stopped("paused 10s", c, snap());
				online.put(HUNTER, hunter);
				h.onJoin(hunter);
			} else if (t == 330) {
				stopped("resume countdown", c, snap());
			} else if (t == 400) {
				check("hunt resumed after the hunter came back", h.s.phase == HuntState.Phase.RUNNING);
				e = snap();
			} else if (t == 440) {
				moved("after resuming", e, snap());
				server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt pause");
			} else if (t == 445) {
				c = snap();
			} else if (t == 545) {
				stopped("/manhunt pause 5s", c, snap());
				// Something else un-freezes the world mid-pause (another mod, or someone typing /tick unfreeze).
				server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "tick unfreeze");
				check("test un-froze the world by command", !server.tickRateManager().isFrozen());
			} else if (t == 547) {
				check("the pause froze the world again by itself", server.tickRateManager().isFrozen() && !server.tickRateManager().runsNormally());
				c = snap();
			} else if (t == 600) {
				stopped("after re-freezing", c, snap());
				server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "manhunt status");
				h.end(Hunt.Winner.NONE, "test over");
			} else if (t == 605) {
				check("world unfrozen once the hunt is over", !server.tickRateManager().isFrozen() && server.tickRateManager().runsNormally());
				finish(server);
			}
		}

		void setup() {
			for (int x = 5; x <= 11; x++) {
				for (int z = 5; z <= 11; z++) {
					level.setBlockAndUpdate(new BlockPos(x, 200, z), Blocks.STONE.defaultBlockState());
					level.setBlockAndUpdate(new BlockPos(x, 205, z), Blocks.STONE.defaultBlockState());
				}
			}

			cow = EntityTypes.COW.create(level, EntitySpawnReason.COMMAND);
			cow.snapTo(6.5, 201, 6.5);
			level.addFreshEntity(cow);
			zombie = EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND);
			zombie.snapTo(10.5, 201, 10.5);
			((Mob) zombie).setPersistenceRequired();
			level.addFreshEntity(zombie);
			item = new ItemEntity(level, 20.5, 318, 8.5, new ItemStack(Items.DIAMOND), 0, 0, 0);
			level.addFreshEntity(item);
			level.setBlockAndUpdate(waterTop, Blocks.WATER.defaultBlockState());
			level.setBlockAndUpdate(furnacePos, Blocks.FURNACE.defaultBlockState());
			AbstractFurnaceBlockEntity be = (AbstractFurnaceBlockEntity) level.getBlockEntity(furnacePos);
			be.setItem(0, new ItemStack(Items.RAW_IRON, 32));
			be.setItem(1, new ItemStack(Items.COAL, 32));
			runner = fake(level, RUNNER, ".BedrockRunner", 6.5);
			hunter = fake(level, HUNTER, "JavaHunter", 10.5);
			runner.snapTo(6.5, 201, 9.5);
			hunter.snapTo(10.5, 201, 7.5);
			online.put(RUNNER, runner);
			online.put(HUNTER, hunter);
			h.lookup = online::get;
			h.onlinePlayers = () -> List.copyOf(online.values());
			KBManhunt.LOGGER.info("SELFTEST live test set up at server tick {}", n);
		}
	}

	/** Server-side half of the client-hosted (Open to LAN) test. A real host player plus one stand-in hunter. */
	public static final class Probe {
		public static final String[] NAMES = {"game clock", "day/night clock", "cow", "husk", "dropped item", "falling item height", "water", "furnace"};
		static ServerLevel level;
		static ServerPlayer fakeHunter;
		static volatile boolean fakeOnline;
		static Entity cow;
		static Entity husk;
		static Entity item;
		static BlockPos waterTop;
		static BlockPos furnacePos;

		public static void setup(MinecraftServer server, ServerPlayer host) {
			level = host.level();
			BlockPos p = host.blockPosition();
			cow = EntityTypes.COW.create(level, EntitySpawnReason.COMMAND);
			cow.snapTo(p.getX() + 3.5, p.getY(), p.getZ() + 6.5);
			level.addFreshEntity(cow);
			husk = EntityTypes.HUSK.create(level, EntitySpawnReason.COMMAND);
			husk.snapTo(p.getX() - 3.5, p.getY(), p.getZ() + 9.5);
			((Mob) husk).setPersistenceRequired();
			level.addFreshEntity(husk);
			item = new ItemEntity(level, p.getX() + 6.5, 310, p.getZ() + 6.5, new ItemStack(Items.DIAMOND), 0, 0, 0);
			level.addFreshEntity(item);
			waterTop = new BlockPos(p.getX() + 8, p.getY() + 120, p.getZ() + 8);
			level.setBlockAndUpdate(waterTop, Blocks.WATER.defaultBlockState());
			furnacePos = new BlockPos(p.getX() + 2, p.getY(), p.getZ() + 4);
			level.setBlockAndUpdate(furnacePos, Blocks.FURNACE.defaultBlockState());
			AbstractFurnaceBlockEntity be = (AbstractFurnaceBlockEntity) level.getBlockEntity(furnacePos);
			be.setItem(0, new ItemStack(Items.RAW_IRON, 32));
			be.setItem(1, new ItemStack(Items.COAL, 32));
			Hunt h = KBManhunt.hunt();
			fakeHunter = fake(level, HUNTER, "FakeHunter", p.getX() + 2.5);
			fakeHunter.snapTo(p.getX() + 2.5, p.getY(), p.getZ() - 3.5);
			fakeOnline = true;
			h.lookup = id -> id.equals(HUNTER) ? (fakeOnline ? fakeHunter : null) : server.getPlayerList().getPlayer(id);
			h.onlinePlayers = () -> {
				List<ServerPlayer> all = new java.util.ArrayList<>(server.getPlayerList().getPlayers());

				if (fakeOnline) {
					all.add(fakeHunter);
				}

				return all;
			};
			h.assign(host, Hunt.Role.RUNNER);
			h.assign(fakeHunter, Hunt.Role.HUNTER);
		}

		public static long[] snap() {
			int water = 0;
			BlockPos.MutableBlockPos p = waterTop.mutable();

			while (water < 300 && !level.getBlockState(p).getFluidState().isEmpty()) {
				water++;
				p.move(0, -1, 0);
			}

			int litTime;

			try {
				Field lit = AbstractFurnaceBlockEntity.class.getDeclaredField("litTimeRemaining");
				lit.setAccessible(true);
				litTime = lit.getInt(level.getBlockEntity(furnacePos));
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}

			return new long[] {level.getGameTime(), level.getOverworldClockTime(), cow.tickCount, husk.tickCount, item.tickCount, Math.round(item.getY() * 1000), water, litTime};
		}

		public static final String[] HOST_NAMES = {"potion timer", "health", "food", "saturation", "fire timer", "air", "fall distance", "x", "y", "z"};
		static Entity boat;

		public static ServerPlayer host(MinecraftServer server) {
			return server.getPlayerList().getPlayers().get(0);
		}

		/** Hurt, on fire, with a potion running and a furnace open: things that all change from tick to tick. */
		public static void prepareHost(MinecraftServer server) {
			ServerPlayer host = host(server);
			host.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 2400, 0));
			host.setHealth(10.0F);
			host.getFoodData().setFoodLevel(20);
			host.getFoodData().setSaturation(5.0F);
			host.setRemainingFireTicks(600);
			host.openMenu((AbstractFurnaceBlockEntity) level.getBlockEntity(furnacePos));
		}

		public static long[] hostState(MinecraftServer server) {
			ServerPlayer host = host(server);
			MobEffectInstance potion = host.getEffect(MobEffects.FIRE_RESISTANCE);
			return new long[] {potion == null ? -1 : potion.getDuration(), Math.round(host.getHealth() * 1000), host.getFoodData().getFoodLevel(),
					Math.round(host.getFoodData().getSaturationLevel() * 1000), host.getRemainingFireTicks(), host.getAirSupply(), Math.round(host.fallDistance * 1000),
					Math.round(host.getX() * 1000), Math.round(host.getY() * 1000), Math.round(host.getZ() * 1000)};
		}

		public static boolean containerOpen(MinecraftServer server) {
			ServerPlayer host = host(server);
			return host.containerMenu != host.inventoryMenu;
		}

		public static boolean suspended(MinecraftServer server) {
			return KBManhunt.hunt().isSuspended(host(server));
		}

		public static void clearMobs() {
			for (Entity e : new Entity[] {cow, husk, item}) {
				if (e != null) {
					e.discard();
				}
			}
		}

		/** Full health, too hungry to heal, then lifted straight up so the fall damage can be read off exactly. */
		public static void dropHost(MinecraftServer server, double height) {
			ServerPlayer host = host(server);
			host.setHealth(20.0F);
			host.getFoodData().setFoodLevel(10);
			host.getFoodData().setSaturation(0.0F);
			host.clearFire();
			host.removeAllEffects();
			host.connection.teleport(host.getX(), host.getY() + height, host.getZ(), host.getYRot(), host.getXRot());
		}

		public static float hostHealth(MinecraftServer server) {
			return host(server).getHealth();
		}

		/** A boat on a strip of blue ice, with the host in it. */
		public static void rideBoat(MinecraftServer server) {
			ServerPlayer host = host(server);
			ServerLevel lv = host.level();
			BlockPos p = host.blockPosition();

			// A clear lane of ice: earlier parts of the test left blocks standing around here.
			for (int z = 1; z <= 220; z++) {
				for (int x = -2; x <= 2; x++) {
					lv.setBlockAndUpdate(new BlockPos(p.getX() + x, p.getY() - 1, p.getZ() + z), Blocks.BLUE_ICE.defaultBlockState());

					for (int y = 0; y <= 2; y++) {
						lv.setBlockAndUpdate(new BlockPos(p.getX() + x, p.getY() + y, p.getZ() + z), Blocks.AIR.defaultBlockState());
					}
				}
			}

			boat = EntityTypes.OAK_BOAT.create(lv, EntitySpawnReason.COMMAND);
			boat.snapTo(p.getX() + 0.5, p.getY(), p.getZ() + 3.5);
			lv.addFreshEntity(boat);
			host.startRiding(boat, true, false);
		}

		public static long[] boatState(MinecraftServer server) {
			return new long[] {Math.round(boat.getX() * 1000), Math.round(boat.getZ() * 1000), host(server).getVehicle() == boat ? 1 : 0};
		}

		public static int boatId() {
			return boat.getId();
		}

		/** After the world has been closed and opened again: a new server, so the stand-in hunter is rebuilt (offline). */
		public static void rebind(MinecraftServer server) {
			level = server.overworld();
			fakeHunter = fake(level, HUNTER, "FakeHunter", 2.5);
			fakeOnline = false;
			install(server);
		}

		static void install(MinecraftServer server) {
			Hunt h = KBManhunt.hunt();
			h.lookup = id -> id.equals(HUNTER) ? (fakeOnline ? fakeHunter : null) : server.getPlayerList().getPlayer(id);
			h.onlinePlayers = () -> {
				List<ServerPlayer> all = new java.util.ArrayList<>(server.getPlayerList().getPlayers());

				if (fakeOnline) {
					all.add(fakeHunter);
				}

				return all;
			};
		}

		public static long[] clocks(MinecraftServer server) {
			return new long[] {server.overworld().getGameTime(), server.overworld().getOverworldClockTime(), server.tickRateManager().isFrozen() ? 1 : 0};
		}

		public static String pauseReason() {
			return KBManhunt.hunt().s.pauseReason;
		}

		public static String start() {
			return KBManhunt.hunt().start(0);
		}

		public static void fakeLeaves() {
			fakeOnline = false;
			KBManhunt.hunt().onDisconnect(fakeHunter);
		}

		public static void fakeJoins() {
			fakeOnline = true;
			KBManhunt.hunt().onJoin(fakeHunter);
		}

		public static String phase() {
			return KBManhunt.hunt().s.phase.name();
		}

		public static int huskId() {
			return husk.getId();
		}

		public static int cowId() {
			return cow.getId();
		}

		public static String lastResult() {
			return KBManhunt.hunt().s.lastResult;
		}

		/** Hunter and runner wins: host's, then the stand-in hunter's. */
		public static int[] wins(MinecraftServer server) {
			Hunt h = KBManhunt.hunt();
			int[] a = winsOf(h, host(server).getUUID());
			int[] b = winsOf(h, HUNTER);
			return new int[] {a[0], a[1], b[0], b[1]};
		}

		public static List<String> ranking() {
			return KBManhunt.hunt().wins.ranked().stream().map(r -> r.name + " " + r.hunterWins + " · " + r.runnerWins).toList();
		}

		/** A safe little room in the Nether, with the host in it. */
		public static void toNether(MinecraftServer server) {
			ServerLevel nether = server.getLevel(Level.NETHER);

			for (int x = 6; x <= 10; x++) {
				for (int z = 6; z <= 10; z++) {
					nether.setBlockAndUpdate(new BlockPos(x, 100, z), Blocks.OBSIDIAN.defaultBlockState());

					for (int y = 101; y <= 104; y++) {
						nether.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
					}
				}
			}

			server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "execute in minecraft:the_nether run tp " + host(server).getScoreboardName() + " 8.5 101 8.5 90 10");
		}

		/** In the Nether, x, y, z, spectator, dead. */
		public static double[] hostWhere(MinecraftServer server) {
			ServerPlayer p = host(server);
			return new double[] {p.level().dimension() == Level.NETHER ? 1 : 0, p.getX(), p.getY(), p.getZ(), p.gameMode() == GameType.SPECTATOR ? 1 : 0, p.isDeadOrDying() ? 1 : 0};
		}

		public static String modes(MinecraftServer server) {
			return host(server).gameMode().getName() + "/" + fakeHunter.gameMode().getName();
		}

		public static boolean worldBoardEmpty(MinecraftServer server) {
			return SelfTest.worldBoardEmpty(server);
		}

		public static void dragonWin() {
			KBManhunt.hunt().onDragonKilled();
		}
	}
}
