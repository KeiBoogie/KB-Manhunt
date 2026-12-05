package dev.keiboogie.kbmanhunt;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.protocol.game.ClientboundSetDisplayObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetScorePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Hunter and runner wins for everyone who has ever been in a world with the mod running on this computer, across all
 * worlds: config/kbmanhunt-wins.json. Anyone can put it on their own sidebar with /manhunt scoreboard, or list it in
 * chat with /manhunt wins.
 */
final class Wins {
	/** Sent only to players who ask for it with /manhunt scoreboard. */
	static final String BOARD = "kbmanhunt_board";
	/** Where PauseHunt 1.3.0 kept it, on the world's own scoreboard. */
	static final String LEGACY_OBJECTIVE = "pausehunt_wins";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	static final class Row {
		String name;
		int hunterWins;
		int runnerWins;

		int total() {
			return hunterWins + runnerWins;
		}
	}

	static final class Data {
		int version = 1;
		/** Player UUID -> their wins. */
		Map<String, Row> players = new LinkedHashMap<>();
	}

	/** Most wins first; a tie goes alphabetically, the same order the sidebar uses. */
	static final Comparator<Row> RANKING = Comparator.comparingInt(Row::total).reversed().thenComparing(r -> r.name, String.CASE_INSENSITIVE_ORDER);

	private final Path file;
	Data d = new Data();
	/** Who has the board on their sidebar right now. */
	private final Set<UUID> viewers = new HashSet<>();

	Wins(Path file) {
		this.file = file;
	}

	static Wins load(Path file) {
		Wins w = new Wins(file);

		if (Files.exists(file)) {
			try (Reader r = Files.newBufferedReader(file)) {
				Data loaded = GSON.fromJson(r, Data.class);

				if (loaded != null) {
					w.d = loaded;
				}
			} catch (Exception e) {
				KBManhunt.LOGGER.warn("Could not read {}: {}", file, e.toString());
			}
		}

		if (w.d.players == null) {
			w.d.players = new LinkedHashMap<>();
		}

		w.d.players.values().removeIf(row -> row == null);

		for (Map.Entry<String, Row> e : w.d.players.entrySet()) {
			if (e.getValue().name == null) {
				e.getValue().name = e.getKey();
			}
		}

		return w;
	}

	void save() {
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");

			try (Writer w = Files.newBufferedWriter(tmp)) {
				GSON.toJson(d, w);
			}

			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (Exception e) {
			try (Writer w = Files.newBufferedWriter(file)) {
				GSON.toJson(d, w);
			} catch (Exception e2) {
				KBManhunt.LOGGER.warn("Could not save {}: {}", file, e2.toString());
			}
		}
	}

	/** Gives someone a row the first time they're seen, and keeps their name current. Returns whether anything changed. */
	boolean seen(UUID id, String name) {
		Row row = d.players.get(id.toString());

		if (row == null) {
			row = new Row();
			row.name = name;
			d.players.put(id.toString(), row);
			return true;
		}

		if (!name.equals(row.name)) {
			row.name = name;
			return true;
		}

		return false;
	}

	/** One win each for a whole team: UUID -> name, as the hunt keeps its roles. */
	void addWins(Map<String, String> team, boolean hunters) {
		for (Map.Entry<String, String> e : team.entrySet()) {
			Row row = d.players.computeIfAbsent(e.getKey(), k -> new Row());

			if (row.name == null) {
				row.name = e.getValue();
			}

			if (hunters) {
				row.hunterWins++;
			} else {
				row.runnerWins++;
			}
		}
	}

	List<Row> ranked() {
		List<Row> rows = new ArrayList<>(d.players.values());
		rows.sort(RANKING);
		return rows;
	}

	static MutableComponent legend() {
		return Component.literal("Hunter").withStyle(ChatFormatting.RED).append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY))
				.append(Component.literal("Runner").withStyle(ChatFormatting.GREEN));
	}

	/** A row's two numbers: hunter wins in red, runner wins in green. */
	static MutableComponent cell(Row row) {
		return Component.literal(String.valueOf(row.hunterWins)).withStyle(ChatFormatting.RED).append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY))
				.append(Component.literal(String.valueOf(row.runnerWins)).withStyle(ChatFormatting.GREEN));
	}

	/** For /manhunt wins: every row, not just the 15 a sidebar has room for. */
	List<Component> table() {
		List<Component> out = new ArrayList<>();
		out.add(Component.literal("Wins: ").append(legend()));
		List<Row> rows = ranked();

		if (rows.isEmpty()) {
			out.add(Component.literal("Nobody has played yet."));
		}

		for (int i = 0; i < rows.size(); i++) {
			Row row = rows.get(i);
			out.add(Component.literal((i + 1) + ". " + row.name + "  ").append(cell(row)));
		}

		return out;
	}

	/** Shows the board on this player's sidebar (only they see it), or takes it down. Returns whether it's up now. */
	boolean toggle(ServerPlayer p) {
		if (viewers.remove(p.getUUID())) {
			hide(p);
			return false;
		}

		viewers.add(p.getUUID());
		show(p);
		return true;
	}

	void stopViewing(UUID id) {
		viewers.remove(id);
	}

	/** Wins or names changed: anyone with the board up gets the new one. */
	void refreshViewers(MinecraftServer server) {
		for (UUID id : List.copyOf(viewers)) {
			ServerPlayer p = server.getPlayerList().getPlayer(id);

			if (p == null) {
				viewers.remove(id);
			} else {
				show(p);
			}
		}
	}

	private Objective boardObjective() {
		Component title = Component.empty().append(Component.literal("Wins  ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)).append(legend());
		return new Objective(new Scoreboard(), BOARD, ObjectiveCriteria.DUMMY, title, ObjectiveCriteria.RenderType.INTEGER, false, null);
	}

	/** Sent straight to this player's game; the world's own scoreboard never has it. */
	private void show(ServerPlayer p) {
		Objective board = boardObjective();
		// Clear it first: adding a board their game already has would disconnect them.
		p.connection.send(new ClientboundSetObjectivePacket(board, ClientboundSetObjectivePacket.METHOD_REMOVE));
		p.connection.send(new ClientboundSetObjectivePacket(board, ClientboundSetObjectivePacket.METHOD_ADD));

		for (Row row : d.players.values()) {
			// The score decides the order (most wins on top); what's shown is the two columns.
			p.connection.send(new ClientboundSetScorePacket(row.name, BOARD, row.total(), Optional.empty(), Optional.of(new FixedFormat(cell(row)))));
		}

		p.connection.send(new ClientboundSetDisplayObjectivePacket(DisplaySlot.SIDEBAR, board));
	}

	private void hide(ServerPlayer p) {
		p.connection.send(new ClientboundSetObjectivePacket(boardObjective(), ClientboundSetObjectivePacket.METHOD_REMOVE));
		// Put back whatever the world itself shows there, if anything.
		Objective world = p.level().getServer().getScoreboard().getDisplayObjective(DisplaySlot.SIDEBAR);

		if (world != null) {
			p.connection.send(new ClientboundSetDisplayObjectivePacket(DisplaySlot.SIDEBAR, world));
		}
	}

	/** PauseHunt 1.3.0 put the board on the world's own scoreboard, where everyone saw it. Take it off. */
	static void removeLegacy(MinecraftServer server) {
		Scoreboard board = server.getScoreboard();
		Objective old = board.getObjective(LEGACY_OBJECTIVE);

		if (old != null) {
			board.removeObjective(old);
		}
	}
}
