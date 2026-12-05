//! `/manhunt`. Host commands need permission level 2 (cheats, or op); status, scoreboard, wins, track and compass
//! are for everyone.

use crate::hunt::{Hunt, Role, Winner};
use crate::state::Phase;
use crate::util::{plural, prefix};
use crate::with_hunt;
use mod_api::{
    Command, CommandArgumentError, CommandArgumentKind, CommandArgumentType, CommandArgumentValue, CommandInvocation,
    CommandRegistration, ServerHost, Suggestion, SuggestionRequest, Text,
};

/// Host-only usages: game masters, as vanilla's `/gamemode` is.
const HOST: u8 = 2;

type Outcome = Result<i32, Box<Text>>;

fn ok(host: &mut dyn ServerHost, msg: Text) -> Outcome {
    let _ = host.commands().feedback(prefix(msg), true);
    Ok(1)
}

fn info(host: &mut dyn ServerHost, lines: Vec<Text>) -> Outcome {
    for line in lines {
        let _ = host.commands().feedback(prefix(line), false);
    }
    Ok(1)
}

fn fail(host: &mut dyn ServerHost, msg: impl Into<String>) -> Outcome {
    let _ = host.commands().failure(prefix(Text::literal(msg)));
    Ok(0)
}

fn not_loaded() -> Box<Text> {
    Box::new(Text::literal("Manhunt isn't loaded yet."))
}

/// Runs `f` with the hunt, or fails the command when no world is open.
fn hunt(host: &mut dyn ServerHost, f: impl FnOnce(&mut Hunt, &mut dyn ServerHost) -> Outcome) -> Outcome {
    with_hunt(|h| f(h, host)).unwrap_or_else(|| Err(not_loaded()))
}

fn int(command: &CommandInvocation, name: &str) -> Option<i32> {
    match command.argument(name) {
        Some(CommandArgumentValue::Integer(n)) => Some(*n),
        _ => None,
    }
}

fn word(command: &CommandInvocation, name: &str) -> Option<String> {
    match command.argument(name) {
        Some(CommandArgumentValue::String(s)) => Some(s.clone()),
        Some(CommandArgumentValue::Custom { value, .. }) => Some(value.clone()),
        _ => None,
    }
}

fn assign(host: &mut dyn ServerHost, command: &CommandInvocation, role: Role) -> Outcome {
    let players = match command.argument("players") {
        Some(CommandArgumentValue::Players(players)) => players.clone(),
        Some(CommandArgumentValue::Player(player)) => vec![*player],
        _ => Vec::new(),
    };

    hunt(host, |h, host| {
        for p in &players {
            let msg = h.assign(host, *p, role);
            let _ = host.commands().feedback(prefix(msg), true);
        }
        Ok(players.len() as i32)
    })
}

fn start(host: &mut dyn ServerHost, head_start: Option<i32>) -> Outcome {
    hunt(host, |h, host| match h.start(host, head_start) {
        Ok(()) => Ok(1),
        Err(e) => fail(host, e),
    })
}

fn track(host: &mut dyn ServerHost, command: &CommandInvocation, runner: Option<String>) -> Outcome {
    let Some(p) = command.player() else {
        return Err(Box::new(Text::translate("permissions.requires.player", Vec::new())));
    };

    hunt(host, |h, host| match h.track(p, runner.as_deref()) {
        Ok(()) => {
            let msg = match &runner {
                None => "Tracking the nearest runner.".to_owned(),
                Some(name) => format!("Tracking {name}."),
            };
            ok(host, Text::literal(msg))
        }
        Err(e) => fail(host, e),
    })
}

pub fn register(commands: &mut Vec<CommandRegistration>) {
    commands.push(Command::op("manhunt runner <players:players>", HOST).executes(|host, _, c| assign(host, c, Role::Runner)));
    commands.push(Command::op("manhunt hunter <players:players>", HOST).executes(|host, _, c| assign(host, c, Role::Hunter)));

    commands.push(Command::op("manhunt remove <name:kbmanhunt:role_name>", HOST).executes(|host, _, c| {
        let name = word(c, "name").unwrap_or_default();
        hunt(host, |h, host| match h.remove(host, &name) {
            Some(msg) => ok(host, msg),
            None => fail(host, format!("Nobody called {name} has a role.")),
        })
    }));

    commands.push(Command::op("manhunt start", HOST).executes(|host, _, _| start(host, None)));
    commands.push(
        Command::op("manhunt start <headStartSeconds:integer(0,600)>", HOST)
            .executes(|host, _, c| start(host, int(c, "headStartSeconds"))),
    );

    commands.push(Command::op("manhunt pause", HOST).executes(|host, _, _| {
        hunt(host, |h, host| {
            if h.s.phase == Phase::Idle {
                return fail(host, "No hunt is running.");
            }
            h.pause(host, "paused by the host", true);
            Ok(1)
        })
    }));

    commands.push(Command::op("manhunt resume", HOST).executes(|host, _, _| {
        hunt(host, |h, host| {
            if h.s.phase != Phase::Paused {
                return fail(host, "The hunt isn't paused.");
            }
            h.resume(host);
            Ok(1)
        })
    }));

    commands.push(Command::op("manhunt stop", HOST).executes(|host, _, _| {
        hunt(host, |h, host| {
            if h.s.phase == Phase::Idle {
                return fail(host, "No hunt is running.");
            }
            h.end(host, Winner::None, "stopped by the host");
            Ok(1)
        })
    }));

    commands.push(Command::op("manhunt lives <lives:integer(1,10)>", HOST).executes(|host, _, c| {
        let lives = int(c, "lives").unwrap_or(1);
        hunt(host, |h, host| {
            h.s.runner_lives = lives;
            h.save();
            ok(host, Text::literal(format!("Runners get {} from the next hunt.", plural(lives, "life", "lives"))))
        })
    }));

    commands.push(Command::op("manhunt headstart <seconds:integer(0,600)>", HOST).executes(|host, _, c| {
        let seconds = int(c, "seconds").unwrap_or(0);
        hunt(host, |h, host| {
            h.s.head_start_seconds = seconds;
            h.save();
            ok(host, Text::literal(format!("Default head start is now {seconds} seconds.")))
        })
    }));

    commands.push(Command::op("manhunt autoresume <on:boolean>", HOST).executes(|host, _, c| {
        let on = matches!(c.argument("on"), Some(CommandArgumentValue::Boolean(true)));
        hunt(host, |h, host| {
            h.s.auto_resume = on;
            h.save();
            ok(
                host,
                Text::literal(if on {
                    "The hunt resumes by itself when everyone is back."
                } else {
                    "The hunt stays paused until you /manhunt resume."
                }),
            )
        })
    }));

    commands.push(Command::new("manhunt scoreboard").executes(|host, _, c| {
        let player = c.player();
        hunt(host, |h, host| {
            // From the server console there's no sidebar to put it on, so it's listed instead.
            let Some(p) = player else {
                return info(host, h.wins.table());
            };

            let up = h.wins.toggle(host, p);
            let msg = if up { "Win board is on your sidebar. /manhunt scoreboard again to hide it." } else { "Win board hidden." };
            let _ = host.commands().feedback(prefix(Text::literal(msg)), false);
            Ok(1)
        })
    }));

    commands.push(Command::new("manhunt wins").executes(|host, _, _| hunt(host, |h, host| info(host, h.wins.table()))));
    commands.push(Command::new("manhunt status").executes(|host, _, _| {
        hunt(host, |h, host| {
            let lines = h.status(host);
            info(host, lines)
        })
    }));

    commands.push(Command::new("manhunt track nearest").executes(|host, _, c| track(host, c, None)));
    commands
        .push(Command::new("manhunt track <runner:kbmanhunt:runner_name>").executes(|host, _, c| track(host, c, word(c, "runner"))));

    commands.push(Command::new("manhunt compass").executes(|host, _, c| {
        let Some(p) = c.player() else {
            return Err(Box::new(Text::translate("permissions.requires.player", Vec::new())));
        };
        hunt(host, |h, host| {
            if !h.is_hunter(p.uuid()) || h.s.phase == Phase::Idle {
                return fail(host, "Only hunters get a tracker, during a hunt.");
            }
            h.give_compass(host, p);
            ok(host, Text::literal("Check your inventory."))
        })
    }));
}

/// A name argument that completes from the hunt's own lists. Any word is accepted, so a name that isn't there gets
/// the command's own message.
pub struct NameArgument {
    pub names: fn(&Hunt) -> Vec<String>,
}

impl CommandArgumentType for NameArgument {
    fn kind(&self) -> CommandArgumentKind {
        CommandArgumentKind::Word
    }

    fn parse(&self, input: &str) -> Result<String, CommandArgumentError> {
        Ok(input.to_owned())
    }

    fn suggest(&self, request: &SuggestionRequest) -> Vec<Suggestion> {
        let names = with_hunt(|h| (self.names)(h)).unwrap_or_default();
        let typed = request.prefix.to_lowercase();
        names
            .into_iter()
            .filter(|name| name.to_lowercase().starts_with(&typed))
            .map(|name| request.suggest(&name))
            .collect()
    }
}
