package dev.keiboogie.kbmanhunt;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collection;
import java.util.List;

/** /manhunt. Host commands need cheats/op; status, scoreboard, wins, track and compass are for everyone. */
final class HuntCommands {
	private HuntCommands() {
	}

	private static Hunt hunt(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
		Hunt h = KBManhunt.hunt();

		if (h == null) {
			throw new com.mojang.brigadier.exceptions.SimpleCommandExceptionType(Component.literal("Manhunt isn't loaded yet.")).create();
		}

		return h;
	}

	private static int ok(CommandContext<CommandSourceStack> ctx, Component msg) {
		ctx.getSource().sendSuccess(() -> Hunt.prefix(msg), true);
		return 1;
	}

	private static int fail(CommandContext<CommandSourceStack> ctx, String msg) {
		ctx.getSource().sendFailure(Hunt.prefix(Component.literal(msg)));
		return 0;
	}

	private static int listWins(CommandContext<CommandSourceStack> ctx, Hunt h) {
		for (Component line : h.wins.table()) {
			ctx.getSource().sendSuccess(() -> Hunt.prefix(line), false);
		}

		return 1;
	}

	private static int assign(CommandContext<CommandSourceStack> ctx, Hunt.Role role) throws CommandSyntaxException {
		Hunt h = hunt(ctx);
		Collection<ServerPlayer> players = EntityArgument.getPlayers(ctx, "players");

		for (ServerPlayer p : players) {
			Component msg = h.assign(p, role);
			ctx.getSource().sendSuccess(() -> Hunt.prefix(msg), true);
		}

		return players.size();
	}

	static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		java.util.function.Predicate<CommandSourceStack> host = Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);

		dispatcher.register(Commands.literal("manhunt")
				.then(Commands.literal("runner").requires(host)
						.then(Commands.argument("players", EntityArgument.players()).executes(ctx -> assign(ctx, Hunt.Role.RUNNER))))
				.then(Commands.literal("hunter").requires(host)
						.then(Commands.argument("players", EntityArgument.players()).executes(ctx -> assign(ctx, Hunt.Role.HUNTER))))
				.then(Commands.literal("remove").requires(host)
						.then(Commands.argument("name", StringArgumentType.word())
								.suggests((ctx, b) -> SharedSuggestionProvider.suggest(KBManhunt.hunt() == null ? List.of() : KBManhunt.hunt().roleNames(), b))
								.executes(ctx -> {
									String name = StringArgumentType.getString(ctx, "name");
									Component msg = hunt(ctx).remove(name);
									return msg == null ? fail(ctx, "Nobody called " + name + " has a role.") : ok(ctx, msg);
								})))
				.then(Commands.literal("start").requires(host)
						.executes(ctx -> start(ctx, -1))
						.then(Commands.argument("headStartSeconds", IntegerArgumentType.integer(0, 600))
								.executes(ctx -> start(ctx, IntegerArgumentType.getInteger(ctx, "headStartSeconds")))))
				.then(Commands.literal("pause").requires(host).executes(ctx -> {
					Hunt h = hunt(ctx);

					if (h.s.phase == HuntState.Phase.IDLE) {
						return fail(ctx, "No hunt is running.");
					}

					h.pause("paused by the host", true);
					return 1;
				}))
				.then(Commands.literal("resume").requires(host).executes(ctx -> {
					Hunt h = hunt(ctx);

					if (h.s.phase != HuntState.Phase.PAUSED) {
						return fail(ctx, "The hunt isn't paused.");
					}

					h.resume();
					return 1;
				}))
				.then(Commands.literal("stop").requires(host).executes(ctx -> {
					Hunt h = hunt(ctx);

					if (h.s.phase == HuntState.Phase.IDLE) {
						return fail(ctx, "No hunt is running.");
					}

					h.end(Hunt.Winner.NONE, "stopped by the host");
					return 1;
				}))
				.then(Commands.literal("lives").requires(host)
						.then(Commands.argument("lives", IntegerArgumentType.integer(1, 10)).executes(ctx -> {
							Hunt h = hunt(ctx);
							h.s.runnerLives = IntegerArgumentType.getInteger(ctx, "lives");
							h.save();
							return ok(ctx, Component.literal("Runners get " + h.s.runnerLives + (h.s.runnerLives == 1 ? " life" : " lives") + " from the next hunt."));
						})))
				.then(Commands.literal("headstart").requires(host)
						.then(Commands.argument("seconds", IntegerArgumentType.integer(0, 600)).executes(ctx -> {
							Hunt h = hunt(ctx);
							h.s.headStartSeconds = IntegerArgumentType.getInteger(ctx, "seconds");
							h.save();
							return ok(ctx, Component.literal("Default head start is now " + h.s.headStartSeconds + " seconds."));
						})))
				.then(Commands.literal("autoresume").requires(host)
						.then(Commands.argument("on", BoolArgumentType.bool()).executes(ctx -> {
							Hunt h = hunt(ctx);
							h.s.autoResume = BoolArgumentType.getBool(ctx, "on");
							h.save();
							return ok(ctx, Component.literal(h.s.autoResume
									? "The hunt resumes by itself when everyone is back."
									: "The hunt stays paused until you /manhunt resume."));
						})))
				.then(Commands.literal("scoreboard").executes(ctx -> {
					Hunt h = hunt(ctx);
					ServerPlayer p = ctx.getSource().getPlayer();

					// From the server console there's no sidebar to put it on, so it's listed instead.
					if (p == null) {
						return listWins(ctx, h);
					}

					boolean up = h.wins.toggle(p);
					ctx.getSource().sendSuccess(() -> Hunt.prefix(Component.literal(up ? "Win board is on your sidebar. /manhunt scoreboard again to hide it." : "Win board hidden.")), false);
					return 1;
				}))
				.then(Commands.literal("wins").executes(ctx -> listWins(ctx, hunt(ctx))))
				.then(Commands.literal("status").executes(ctx -> {
					for (Component line : hunt(ctx).status()) {
						ctx.getSource().sendSuccess(() -> Hunt.prefix(line), false);
					}

					return 1;
				}))
				.then(Commands.literal("track")
						.then(Commands.literal("nearest").executes(ctx -> track(ctx, null)))
						.then(Commands.argument("runner", StringArgumentType.word())
								.suggests((ctx, b) -> SharedSuggestionProvider.suggest(KBManhunt.hunt() == null ? List.of() : KBManhunt.hunt().runnerNames(), b))
								.executes(ctx -> track(ctx, StringArgumentType.getString(ctx, "runner")))))
				.then(Commands.literal("compass").executes(ctx -> {
					Hunt h = hunt(ctx);
					ServerPlayer p = ctx.getSource().getPlayerOrException();

					if (!h.isHunter(p.getUUID()) || h.s.phase == HuntState.Phase.IDLE) {
						return fail(ctx, "Only hunters get a tracker, during a hunt.");
					}

					h.giveCompass(p);
					return ok(ctx, Component.literal("Check your inventory."));
				})));
	}

	private static int start(CommandContext<CommandSourceStack> ctx, int headStart) throws CommandSyntaxException {
		String err = hunt(ctx).start(headStart);
		return err == null ? 1 : fail(ctx, err);
	}

	private static int track(CommandContext<CommandSourceStack> ctx, String runner) throws CommandSyntaxException {
		Hunt h = hunt(ctx);
		ServerPlayer p = ctx.getSource().getPlayerOrException();
		String err = h.track(p, runner);
		return err == null ? ok(ctx, Component.literal(runner == null ? "Tracking the nearest runner." : "Tracking " + runner + ".")) : fail(ctx, err);
	}
}
