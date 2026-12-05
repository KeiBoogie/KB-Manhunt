package dev.keiboogie.kbmanhunt.test;

import dev.keiboogie.kbmanhunt.SelfTest;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.network.chat.numbers.StyledFormat;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.Scoreboard;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Dev-only: a real game client hosts a world, opens it to LAN and plays the runner while the hunt is paused and
 * resumed. A stand-in second player is the hunter whose connection drops.
 */
public class ManhuntClientTest implements FabricClientGameTest {
	private static final String[] CLIENT_NAMES = {"client knows it is frozen", "client day/night clock", "client game clock", "husk on screen (ticks)", "husk on screen (x)",
			"husk on screen (z)", "cow on screen (ticks)", "my x", "my y", "my z"};
	private int fails;
	private int huskId;
	private int cowId;

	private void check(String what, boolean ok) {
		if (!ok) {
			fails++;
		}

		System.out.println("CLIENTTEST " + (ok ? "OK   " : "FAIL ") + what);
	}

	private void note(String what) {
		System.out.println("CLIENTTEST note " + what);
	}

	private long[] worldSnap(TestServerContext server) {
		return server.computeOnServer(s -> SelfTest.Probe.snap());
	}

	private long[] hostSnap(TestServerContext server) {
		return server.computeOnServer(SelfTest.Probe::hostState);
	}

	private long[] clientSnap(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			Entity husk = mc.level.getEntity(huskId);
			Entity cow = mc.level.getEntity(cowId);
			return new long[] {mc.level.tickRateManager().isFrozen() ? 1 : 0, mc.level.getOverworldClockTime(), mc.level.getGameTime(), husk == null ? -1 : husk.tickCount,
					husk == null ? 0 : Math.round(husk.getX() * 1000), husk == null ? 0 : Math.round(husk.getZ() * 1000), cow == null ? -1 : cow.tickCount,
					Math.round(mc.player.getX() * 1000), Math.round(mc.player.getY() * 1000), Math.round(mc.player.getZ() * 1000)};
		});
	}

	private void moved(String window, String[] names, long[] x, long[] y, int... only) {
		System.out.println("CLIENTTEST " + window + " " + Arrays.toString(x) + " -> " + Arrays.toString(y));

		for (int i : only.length == 0 ? all(x.length) : only) {
			check(window + ": " + names[i] + " keeps going (" + (y[i] - x[i]) + ")", y[i] != x[i]);
		}
	}

	private void stopped(String window, String[] names, long[] x, long[] y, int... only) {
		System.out.println("CLIENTTEST " + window + " " + Arrays.toString(x) + " -> " + Arrays.toString(y));

		for (int i : only.length == 0 ? all(x.length) : only) {
			check(window + ": " + names[i] + " stopped (" + (y[i] - x[i]) + ")", y[i] == x[i]);
		}
	}

	private static int[] all(int n) {
		int[] out = new int[n];

		for (int i = 0; i < n; i++) {
			out[i] = i;
		}

		return out;
	}

	private void clientStopped(String window, long[] x, long[] y) {
		check(window + ": " + CLIENT_NAMES[0], x[0] == 1 && y[0] == 1);
		stopped(window + " (on screen)", CLIENT_NAMES, x, y, 1, 2, 3, 4, 5, 6, 7, 8, 9);
	}

	private String phase(TestServerContext server) {
		return server.computeOnServer(s -> SelfTest.Probe.phase());
	}

	private String screen(ClientGameTestContext context) {
		return context.computeOnClient(mc -> mc.gui.screen() == null ? "none" : mc.gui.screen().getClass().getSimpleName());
	}

	private void boatDiag(ClientGameTestContext context, int boatId, String when) {
		note("BOATDIAG " + when + ": " + context.computeOnClient(mc -> {
			Entity boat = mc.level.getEntity(boatId);

			if (boat == null) {
				return "boat gone";
			}

			return "pos " + boat.position() + " vel " + boat.getDeltaMovement() + " ticks " + boat.tickCount + " authoritative " + boat.isLocalInstanceAuthoritative() + " controller "
					+ (boat.getControllingPassenger() == mc.player) + " controlled " + (mc.player.getControlledVehicle() == boat) + " fwd " + mc.player.input.keyPresses.forward() + " keyDown "
					+ mc.options.keyUp.isDown() + " frozen " + mc.level.tickRateManager().isFrozen() + " entFrozen " + mc.level.tickRateManager().isEntityFrozen(boat) + " screen " + mc.gui.screen()
					+ " paused " + mc.isPaused() + " playerTicks " + mc.player.tickCount;
		}));
	}

	/** What the sidebar shows on this client: objective, title, then each row as it's drawn (most first). */
	private String sidebar(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			Scoreboard board = mc.level.getScoreboard();
			Objective obj = board.getDisplayObjective(DisplaySlot.SIDEBAR);

			if (obj == null) {
				return "none";
			}

			List<PlayerScoreEntry> rows = new ArrayList<>(board.listPlayerScores(obj));
			rows.removeIf(PlayerScoreEntry::isHidden);
			rows.sort(Comparator.comparingInt(PlayerScoreEntry::value).reversed().thenComparing(PlayerScoreEntry::owner, String.CASE_INSENSITIVE_ORDER));
			StringBuilder b = new StringBuilder(obj.getName() + " | " + obj.getDisplayName().getString());

			for (PlayerScoreEntry row : rows) {
				b.append(" | ").append(row.owner()).append(' ').append(row.formatValue(StyledFormat.SIDEBAR_DEFAULT).getString());
			}

			return b.toString();
		});
	}

	private static String sidebarRows(List<String> ranking) {
		StringBuilder b = new StringBuilder();

		for (String row : ranking) {
			b.append(" | ").append(row);
		}

		return b.toString();
	}

	private void typeCommand(ClientGameTestContext context, String command) {
		context.runOnClient(mc -> mc.player.connection.sendCommand(command));
	}

	private void openToLan(ClientGameTestContext context) {
		boolean published = context.computeOnClient(mc -> mc.getSingleplayerServer().publishServer(MinecraftServer.MultiplayerScope.LAN, GameType.SURVIVAL, true, 25599));
		check("world opened to LAN", published && context.computeOnClient(mc -> mc.getSingleplayerServer().isPublished()));
	}

	@Override
	public void runTest(ClientGameTestContext context) {
		TestWorldSave save;

		try (TestSingleplayerContext sp = context.worldBuilder().adjustSettings(state -> {
			state.setGameMode(WorldCreationUiState.SelectedGameMode.SURVIVAL);
			state.setAllowCommands(true);
		}).create()) {
			save = sp.getWorldSave();
			TestServerContext server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			// The framework's flat test world has the clock stopped; turn it back on like a normal world.
			server.runCommand("gamerule advance_time true");
			server.runCommand("time set 1000");
			openToLan(context);
			server.runOnServer(s -> SelfTest.Probe.setup(s, SelfTest.Probe.host(s)));
			huskId = server.computeOnServer(s -> SelfTest.Probe.huskId());
			cowId = server.computeOnServer(s -> SelfTest.Probe.cowId());
			context.waitTicks(20);
			long[] a = worldSnap(server);
			context.waitTicks(40);
			moved("before the hunt, world", SelfTest.Probe.NAMES, a, worldSnap(server));

			// ---- 1. A hunter's connection drops: the world and the host both stop.
			check("hunt starts (host is the runner)", server.computeOnServer(s -> SelfTest.Probe.start()) == null);
			server.runOnServer(SelfTest.Probe::prepareHost);
			context.waitTicks(10);
			check("host has a furnace open before the pause (" + screen(context) + ")", server.computeOnServer(SelfTest.Probe::containerOpen) && screen(context).contains("Furnace"));
			long[] h0 = hostSnap(server);
			context.waitTicks(20);
			moved("running, host", SelfTest.Probe.HOST_NAMES, h0, hostSnap(server), 0, 1, 3, 4);
			server.runOnServer(s -> SelfTest.Probe.fakeLeaves());
			context.waitTicks(5);
			check("a hunter leaving pauses the hunt", phase(server).equals("PAUSED"));
			check("host is suspended", server.computeOnServer(SelfTest.Probe::suspended));
			check("the open furnace was closed by the pause (" + screen(context) + ")", !server.computeOnServer(SelfTest.Probe::containerOpen) && screen(context).equals("none"));
			long[] c = worldSnap(server);
			long[] hc = hostSnap(server);
			long[] cc = clientSnap(context);
			context.takeScreenshot("paused-start");
			context.waitTicks(200);
			stopped("paused 10s, world", SelfTest.Probe.NAMES, c, worldSnap(server));
			stopped("paused 10s, host", SelfTest.Probe.HOST_NAMES, hc, hostSnap(server));
			clientStopped("paused 10s", cc, clientSnap(context));
			context.takeScreenshot("paused-10s-later");

			server.runOnServer(s -> SelfTest.Probe.fakeJoins());
			context.waitTicks(125);
			check("hunt resumes when the hunter is back", phase(server).equals("RUNNING"));
			long[] e = worldSnap(server);
			long[] he = hostSnap(server);
			int clientPotion = context.computeOnClient(mc -> {
				MobEffectInstance potion = mc.player.getEffect(MobEffects.FIRE_RESISTANCE);
				return potion == null ? -1 : potion.getDuration();
			});
			check("potion timer on the host's screen matches the server after resuming (" + clientPotion + " vs " + he[0] + ")", Math.abs(clientPotion - he[0]) <= 3);
			context.waitTicks(40);
			moved("after resuming, world", SelfTest.Probe.NAMES, e, worldSnap(server));
			moved("after resuming, host", SelfTest.Probe.HOST_NAMES, he, hostSnap(server), 0, 4);
			check("client unfrozen after resuming", clientSnap(context)[0] == 0);

			// ---- 2. The host pauses in the middle of a fall.
			server.runOnServer(s -> SelfTest.Probe.clearMobs());
			context.waitTicks(5);
			server.runOnServer(s -> SelfTest.Probe.dropHost(s, 14));
			context.waitTicks(11);
			typeCommand(context, "manhunt pause");
			context.waitTicks(6);
			check("/manhunt pause typed by the host pauses", phase(server).equals("PAUSED"));
			long[] f0 = hostSnap(server);
			check("paused in mid-air (" + f0[6] / 1000.0 + " blocks fallen, " + (f0[8] / 1000.0 + 60) + " above the ground)", f0[6] > 2000 && f0[8] > -58000);
			double minY = Double.MAX_VALUE;
			double maxY = -Double.MAX_VALUE;

			for (int i = 0; i < 40; i++) {
				context.waitTicks(3);
				double y = context.computeOnClient(mc -> mc.player.getY());
				minY = Math.min(minY, y);
				maxY = Math.max(maxY, y);
			}

			check("host hangs still in the air on their own screen (moved " + String.format("%.3f", maxY - minY) + " blocks in 6s)", maxY - minY < 0.01);
			stopped("paused mid-fall, host", SelfTest.Probe.HOST_NAMES, f0, hostSnap(server), 1, 6, 7, 8, 9);
			typeCommand(context, "manhunt resume");
			context.waitTicks(125);
			check("/manhunt resume typed by the host resumes", phase(server).equals("RUNNING"));
			context.waitTicks(40);
			float health = server.computeOnServer(SelfTest.Probe::hostHealth);
			long[] landed = hostSnap(server);
			check("landed after resuming (y " + landed[8] / 1000.0 + ")", landed[8] == -60000);
			check("the whole 14-block fall counted for damage (health " + health + ", expected 9)", health > 0 && health <= 10.5);

			// ---- 3. Pause again, then close the world while it is paused.
			server.runOnServer(s -> SelfTest.Probe.host(s).addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 2400, 0)));
			context.waitTicks(5);
			server.runOnServer(s -> SelfTest.Probe.fakeLeaves());
			context.waitTicks(20);
			check("paused again before closing the world", phase(server).equals("PAUSED"));
		}

		try (TestSingleplayerContext sp = save.open()) {
			TestServerContext server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			server.runOnServer(SelfTest.Probe::rebind);
			context.waitTicks(20);
			check("after reopening the world the hunt is still paused (" + server.computeOnServer(s -> SelfTest.Probe.pauseReason()) + ")", phase(server).equals("PAUSED"));
			check("host is suspended after reopening", server.computeOnServer(SelfTest.Probe::suspended));
			long[] k0 = server.computeOnServer(SelfTest.Probe::clocks);
			long[] hk = hostSnap(server);
			long[] ck = context.computeOnClient(mc -> new long[] {mc.level.tickRateManager().isFrozen() ? 1 : 0, mc.level.getOverworldClockTime(), mc.level.getGameTime()});
			check("server world frozen after reopening", k0[2] == 1);
			check("host's game was told the world is frozen after reopening", ck[0] == 1);
			context.waitTicks(100);
			stopped("reopened and paused, clocks", new String[] {"game clock", "day/night clock", "frozen flag"}, k0, server.computeOnServer(SelfTest.Probe::clocks));
			stopped("reopened and paused, host", SelfTest.Probe.HOST_NAMES, hk, hostSnap(server));
			stopped("reopened and paused, on screen", new String[] {"frozen flag", "client day/night clock", "client game clock"}, ck,
					context.computeOnClient(mc -> new long[] {mc.level.tickRateManager().isFrozen() ? 1 : 0, mc.level.getOverworldClockTime(), mc.level.getGameTime()}));
			server.runCommand("manhunt status");
			openToLan(context);
			server.runOnServer(s -> SelfTest.Probe.fakeJoins());
			context.waitTicks(125);
			check("hunt resumes after the world was reopened and the hunter came back", phase(server).equals("RUNNING"));
			long[] k1 = server.computeOnServer(SelfTest.Probe::clocks);
			context.waitTicks(20);
			moved("resumed after reopening, clocks", new String[] {"game clock", "day/night clock", "frozen flag"}, k1, server.computeOnServer(SelfTest.Probe::clocks), 0, 1);

			// ---- 4. A boat on ice, with the forward key held down the whole time.
			server.runOnServer(SelfTest.Probe::rideBoat);
			int boatId = server.computeOnServer(s -> SelfTest.Probe.boatId());
			context.waitTicks(10);
			long[] b0 = server.computeOnServer(SelfTest.Probe::boatState);
			check("host is in the boat", b0[2] == 1);
			context.getInput().holdKey(options -> options.keyUp);
			context.waitTicks(15);
			long[] b1 = server.computeOnServer(SelfTest.Probe::boatState);
			check("boat moves when steered (" + (b1[1] - b0[1]) / 1000.0 + " blocks)", Math.abs(b1[1] - b0[1]) > 1000 || Math.abs(b1[0] - b0[0]) > 1000);
			boatDiag(context, boatId, "steering before pause");
			typeCommand(context, "manhunt pause");
			context.waitTicks(8);
			check("paused while boating", phase(server).equals("PAUSED"));
			boatDiag(context, boatId, "8 ticks into pause");
			long[] b2 = server.computeOnServer(SelfTest.Probe::boatState);
			double maxOff = 0;

			for (int i = 0; i < 30; i++) {
				context.waitTicks(3);
				double off = context.computeOnClient(mc -> {
					Entity boat = mc.level.getEntity(boatId);
					return boat == null ? 99.0 : Math.sqrt(Math.pow(boat.getX() - b2[0] / 1000.0, 2) + Math.pow(boat.getZ() - b2[1] / 1000.0, 2));
				});
				maxOff = Math.max(maxOff, off);
			}

			long[] b3 = server.computeOnServer(SelfTest.Probe::boatState);
			stopped("paused in a moving boat with forward held", new String[] {"boat x", "boat z", "still riding"}, b2, b3);
			note("on the host's own screen the boat strayed at most " + String.format("%.2f", maxOff) + " blocks while forward was held");
			check("boat stays put on the host's screen too (within 0.5 blocks)", maxOff < 0.5);
			boatDiag(context, boatId, "end of pause");
			typeCommand(context, "manhunt resume");
			int waited = 0;

			while (!phase(server).equals("RUNNING") && waited++ < 200) {
				context.waitTicks(1);
			}

			check("resumed while boating (countdown took " + waited + " ticks)", phase(server).equals("RUNNING"));
			context.waitTicks(5);
			long[] b4 = server.computeOnServer(SelfTest.Probe::boatState);
			boatDiag(context, boatId, "5 ticks after resume");
			check("boat did not launch with stored-up speed at resume (" + (b4[1] - b2[1]) / 1000.0 + " blocks in 5 ticks)", Math.abs(b4[1] - b2[1]) < 3000 && Math.abs(b4[0] - b2[0]) < 3000);
			context.waitTicks(30);
			long[] b5 = server.computeOnServer(SelfTest.Probe::boatState);
			boatDiag(context, boatId, "35 ticks after resume");
			check("boat moves again after resuming (" + (b5[1] - b4[1]) / 1000.0 + " blocks)", Math.abs(b5[1] - b4[1]) > 1000 || Math.abs(b5[0] - b4[0]) > 1000);
			context.getInput().releaseKey(options -> options.keyUp);
			typeCommand(context, "manhunt stop");
			context.waitTicks(10);
			check("/manhunt stop ends the hunt", phase(server).equals("IDLE"));

			// ---- 5. The win board (only when someone asks for it), and watching as a spectator once a hunt is won.
			String hostName = server.computeOnServer(s -> SelfTest.Probe.host(s).getScoreboardName());
			context.waitTicks(5);
			check("no win board on the sidebar by itself (" + sidebar(context) + ")", sidebar(context).equals("none"));
			typeCommand(context, "manhunt scoreboard");
			context.waitTicks(5);
			String board = sidebar(context);
			List<String> ranking = server.computeOnServer(s -> SelfTest.Probe.ranking());
			note("after /manhunt scoreboard: " + board + "; ranking " + ranking);
			check("/manhunt scoreboard puts the win board on the sidebar", board.startsWith("kbmanhunt_board"));
			check("a row for everyone, most wins first", board.endsWith(sidebarRows(ranking)) && board.contains("| " + hostName + " ") && board.contains("| FakeHunter "));
			check("only for whoever asked: the world's own scoreboard has nothing", server.computeOnServer(SelfTest.Probe::worldBoardEmpty));
			typeCommand(context, "manhunt scoreboard");
			context.waitTicks(5);
			check("running it again hides it (" + sidebar(context) + ")", sidebar(context).equals("none"));
			typeCommand(context, "manhunt scoreboard");
			typeCommand(context, "manhunt scoreboard");
			typeCommand(context, "manhunt scoreboard");
			context.waitTicks(5);
			check("toggling it fast doesn't upset anything: up again, still connected", sidebar(context).startsWith("kbmanhunt_board") && context.computeOnClient(mc -> mc.getConnection() != null));
			int[] w0 = server.computeOnServer(SelfTest.Probe::wins);
			check("another hunt starts", server.computeOnServer(s -> SelfTest.Probe.start()) == null);
			context.waitTicks(5);

			// The runner (the host) dies in the Nether, so the hunters win.
			server.runOnServer(SelfTest.Probe::toNether);
			context.waitTicks(60);
			double[] died = server.computeOnServer(SelfTest.Probe::hostWhere);
			check("host is in the Nether, playing", died[0] == 1 && died[4] == 0);
			server.runCommand("kill " + hostName);
			context.waitTicks(10);
			check("the runner's death ends it (" + server.computeOnServer(s -> SelfTest.Probe.lastResult()) + ")",
					phase(server).equals("IDLE") && server.computeOnServer(s -> SelfTest.Probe.lastResult()).startsWith("HUNTERS"));
			check("everyone else is a spectator right away (" + server.computeOnServer(SelfTest.Probe::modes) + ")", server.computeOnServer(SelfTest.Probe::modes).endsWith("/spectator"));
			int[] w1 = server.computeOnServer(SelfTest.Probe::wins);
			check("the hunter got a hunter win " + Arrays.toString(w0) + " -> " + Arrays.toString(w1), w1[2] == w0[2] + 1 && w1[3] == w0[3]);
			check("the runner got nothing", w1[0] == w0[0] && w1[1] == w0[1]);
			check("host is on the death screen (" + screen(context) + ")", screen(context).contains("Death"));
			context.takeScreenshot("dead-in-the-nether");
			context.runOnClient(mc -> mc.player.respawn());
			context.waitTicks(80);
			context.runOnClient(mc -> {
				if (mc.gui.screen() != null) {
					mc.gui.setScreen(null);
				}
			});
			context.waitTicks(5);
			double[] back = server.computeOnServer(SelfTest.Probe::hostWhere);
			double off = Math.sqrt(Math.pow(back[1] - died[1], 2) + Math.pow(back[2] - died[2], 2) + Math.pow(back[3] - died[3], 2));
			note("died at " + Arrays.toString(died) + ", came back at " + Arrays.toString(back));
			check("host came back in the Nether, " + String.format("%.2f", off) + " blocks from where they died", back[0] == 1 && off < 0.6 && back[5] == 0);
			check("as a spectator", back[4] == 1);
			check("their own game agrees: spectator, in the Nether", context.computeOnClient(mc -> mc.gameMode.getPlayerMode() == GameType.SPECTATOR && mc.level.dimension() == Level.NETHER));
			context.takeScreenshot("respawned-where-they-died");
			board = sidebar(context);
			ranking = server.computeOnServer(s -> SelfTest.Probe.ranking());
			note("board after the hunters' win: " + board + "; ranking " + ranking);
			check("the board stayed up through dying and respawning in the Nether, and shows the hunter's new win",
					board.startsWith("kbmanhunt_board") && board.endsWith(sidebarRows(ranking)) && board.contains("| FakeHunter " + w1[2] + " · " + w1[3]));
			typeCommand(context, "manhunt scoreboard");
			context.waitTicks(5);
			check("hidden again", sidebar(context).equals("none"));

			// A rematch in the same world, which the runners win.
			check("rematch starts", server.computeOnServer(s -> SelfTest.Probe.start()) == null);
			context.waitTicks(5);
			check("starting puts everyone back in survival (" + server.computeOnServer(SelfTest.Probe::modes) + ")", server.computeOnServer(SelfTest.Probe::modes).equals("survival/survival"));
			server.runOnServer(s -> SelfTest.Probe.dragonWin());
			context.waitTicks(3);
			check("runners win: everyone's a spectator instantly (" + server.computeOnServer(SelfTest.Probe::modes) + ")", server.computeOnServer(SelfTest.Probe::modes).equals("spectator/spectator"));
			int[] w2 = server.computeOnServer(SelfTest.Probe::wins);
			check("the runner got a runner win " + Arrays.toString(w1) + " -> " + Arrays.toString(w2), w2[1] == w1[1] + 1 && w2[0] == w1[0] && w2[2] == w1[2] && w2[3] == w1[3]);
			context.waitTicks(5);
			check("nothing pops up on the sidebar after a win (" + sidebar(context) + ")", sidebar(context).equals("none"));
			typeCommand(context, "manhunt scoreboard");
			context.waitTicks(5);
			board = sidebar(context);
			ranking = server.computeOnServer(s -> SelfTest.Probe.ranking());
			note("board after the runners' win: " + board + "; ranking " + ranking);
			check("asked for again, it has the runner's win, still sorted by total", board.endsWith(sidebarRows(ranking)) && board.contains("| " + hostName + " " + w2[0] + " · " + w2[1]));
			context.takeScreenshot("win-board");
		}

		System.out.println("CLIENTTEST FINISHED, " + fails + " failures");
	}
}
