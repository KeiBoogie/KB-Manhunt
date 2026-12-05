//! One hunt per world, a port of the Java mod's `Hunt`. Lives as long as the world is open.
//!
//! Where Sunrise works differently from Fabric the comments say so; the behaviour players see is the same.

use crate::state::{HuntState, Phase, Spot};
use crate::tracker::{self, Target};
use crate::util::{
    Color, adopt_old_file, capitalise, colored, format_time, parse_uuid, plural, prefix, title_json, uuid_string,
    write_atomic,
};
use crate::wins::Wins;
use mod_api::{
    ActiveEffect, AttributeModifier, AttributeOperation, EntityRef, GameMode, Hand, Identifier, ItemKey, ModifierLifetime,
    PlayerRef, ServerHost, Text,
};
use std::collections::{HashMap, HashSet};
use std::ops::ControlFlow;
use std::path::PathBuf;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Runner,
    Hunter,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Winner {
    Runners,
    Hunters,
    None,
}

impl Winner {
    fn name(self) -> &'static str {
        match self {
            Self::Runners => "RUNNERS",
            Self::Hunters => "HUNTERS",
            Self::None => "NONE",
        }
    }
}

/// The attributes a held player gets a −100% modifier on: no walking, no jumping, no gravity.
const HOLD_ATTRIBUTES: [(&str, &str); 3] = [
    ("minecraft:movement_speed", "kbmanhunt:freeze_speed"),
    ("minecraft:jump_strength", "kbmanhunt:freeze_jump"),
    ("minecraft:gravity", "kbmanhunt:freeze_gravity"),
];

/// Where a held player is kept, and the boat or mount they were riding, if any.
struct Anchor {
    dim: String,
    pos: [f64; 3],
    vehicle: Option<(EntityRef, [f64; 3])>,
}

/// What a paused player's own clock would have changed, put back when the hunt resumes.
///
/// The Java mod skips a paused player's tick (`ServerGamePacketListenerImpl.tickPlayer`), so nothing about them
/// changes. Sunrise ticks the window's own player and LAN guests by different paths, and neither has a hook that
/// can skip it, so the mod remembers how they were and restores it instead: hunger, fire, air, healing and effect
/// timers. Damage is already refused while they are held.
struct Snapshot {
    food: Option<mod_api::PlayerFood>,
    fire_ticks: Option<i32>,
    air: Option<i32>,
    health: Option<f32>,
    effects: Vec<ActiveEffect>,
}

pub struct Hunt {
    file: Option<PathBuf>,
    pub s: HuntState,
    dirty: bool,
    ticks: u64,
    resume_ticks_left: i32,
    anchors: HashMap<u128, Anchor>,
    /// The entity ids of the players being held, for the hooks that only know an entity.
    held_entities: HashSet<u32>,
    snapshots: HashMap<u128, Snapshot>,
    paused_ticks: u64,
    /// Ticks of this second in which the world ran although it should be frozen.
    ran_while_paused: u32,
    freeze_warned: bool,
    /// Whether the world ran during the current server tick (false while it is frozen).
    pub world_running: bool,
    /// Wins across every world, kept in the config folder.
    pub wins: Wins,
}

fn name_of_player(host: &dyn ServerHost, p: PlayerRef) -> String {
    p.name(host).map(str::to_owned).unwrap_or_else(|| uuid_string(p.uuid()))
}

fn is_dead(host: &dyn ServerHost, p: PlayerRef) -> bool {
    host.living(p.entity()).and_then(|l| l.alive(host)).is_some_and(|alive| !alive)
}

fn online(host: &dyn ServerHost) -> Vec<PlayerRef> {
    host.players().server_players()
}

fn dimension_of(host: &dyn ServerHost, p: PlayerRef) -> String {
    p.dimension(host).map(|d| d.as_str().to_owned()).unwrap_or_default()
}

fn dist_sqr(a: [f64; 3], b: [f64; 3]) -> f64 {
    (a[0] - b[0]).powi(2) + (a[1] - b[1]).powi(2) + (a[2] - b[2]).powi(2)
}

fn modifier_id(id: &str) -> Identifier {
    Identifier::parse(id).expect("a valid modifier id")
}

/// A title and subtitle, as vanilla's `/title` sends them: fade in 5 ticks, stay 40, fade out 10.
///
/// The mod API has no title call, so this runs `/title`. It names the player: `/title` only takes players, and
/// a UUID counts as "any entity" to the command parser, so the game refuses it (vanilla does the same).
pub fn title(host: &mut dyn ServerHost, p: PlayerRef, text: &str, color: Color, subtitle: &str) {
    let Some(who) = p.name(host).filter(|n| !n.is_empty() && n.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.'))
    else {
        return;
    };
    let who = who.to_owned();
    let commands = host.commands();
    commands.run_command(&format!("title {who} times 5 40 10"));
    commands.run_command(&format!("title {who} subtitle {}", title_json(subtitle, None)));
    commands.run_command(&format!("title {who} title {}", title_json(text, Some(color))));
}

impl Hunt {
    pub fn new(host: &mut dyn ServerHost) -> Self {
        let file = host.world_dir().map(|dir| dir.join("kbmanhunt.json"));
        // Worlds and wins from when the mod was called PauseHunt carry on under the new names.
        if let Some(file) = &file {
            adopt_old_file(&file.with_file_name("pausehunt.json"), file);
        }
        let wins_file = host.config_dir().join("kbmanhunt-wins.json");
        adopt_old_file(&wins_file.with_file_name("pausehunt-wins.json"), &wins_file);

        Self {
            file,
            s: HuntState::default(),
            dirty: false,
            ticks: 0,
            resume_ticks_left: -1,
            anchors: HashMap::new(),
            held_entities: HashSet::new(),
            snapshots: HashMap::new(),
            paused_ticks: 0,
            ran_while_paused: 0,
            freeze_warned: false,
            world_running: true,
            wins: Wins::load(Some(wins_file)),
        }
    }

    // ------------------------------------------------------------------ saving

    pub fn load(&mut self, host: &mut dyn ServerHost) {
        let mut loaded = None;

        if let Some(file) = &self.file
            && file.exists()
        {
            match std::fs::read_to_string(file).map_err(|e| e.to_string()).and_then(|t| HuntState::from_json(&t).map_err(|e| e.to_string())) {
                Ok(state) => loaded = Some(state),
                Err(e) => log::warn!("Could not read {}: {e}", file.display()),
            }
        }

        self.s = loaded.unwrap_or_default();

        // A hunt that was running when the world closed comes back paused, waiting for everyone.
        if self.s.phase == Phase::Running {
            self.s.phase = Phase::Paused;
            self.s.paused_by_host = false;
            self.s.pause_reason = "the world was reloaded".to_owned();
        }

        self.resume_ticks_left = -1;
        self.apply_world_freeze(host);
        // PauseHunt 1.3.0 put the win board on the world's own scoreboard, where everyone saw it. Take it off.
        host.commands().run_command("scoreboard objectives remove pausehunt_wins");

        if self.s.phase == Phase::Paused {
            log::info!("Manhunt is paused ({}). It resumes when every hunter and runner is back.", self.s.pause_reason);
        }

        self.save();
    }

    pub fn save(&mut self) {
        let Some(file) = &self.file else { return };
        match write_atomic(file, &self.s.to_json()) {
            Ok(()) => self.dirty = false,
            Err(e) => log::warn!("Could not save {}: {e}", file.display()),
        }
    }

    pub fn on_server_stopping(&mut self) {
        if self.s.phase == Phase::Running {
            self.s.phase = Phase::Paused;
            self.s.paused_by_host = false;
            self.s.pause_reason = "the world was closed".to_owned();
        }

        self.resume_ticks_left = -1;
        self.save();
    }

    // ------------------------------------------------------------------ roles

    pub fn is_runner(&self, id: u128) -> bool {
        self.s.runners.contains_key(&uuid_string(id))
    }

    pub fn is_hunter(&self, id: u128) -> bool {
        self.s.hunters.contains_key(&uuid_string(id))
    }

    pub fn is_eliminated(&self, id: u128) -> bool {
        self.s.eliminated.contains(&uuid_string(id))
    }

    /// Runners still in the game, plus every hunter. These are the people the hunt waits for.
    pub fn is_active(&self, id: u128) -> bool {
        (self.is_runner(id) && !self.is_eliminated(id)) || self.is_hunter(id)
    }

    fn active_ids(&self) -> Vec<u128> {
        let runners = self.s.runners.keys().filter(|k| !self.s.eliminated.contains(*k));
        runners.chain(self.s.hunters.keys()).filter_map(|k| parse_uuid(k)).collect()
    }

    fn living_runners(&self) -> Vec<u128> {
        self.s.runners.keys().filter(|k| !self.s.eliminated.contains(*k)).filter_map(|k| parse_uuid(k)).collect()
    }

    fn name_of(&self, id: u128) -> String {
        let key = uuid_string(id);
        self.s.runners.get(&key).or_else(|| self.s.hunters.get(&key)).cloned().unwrap_or(key)
    }

    fn missing_names(&self, host: &dyn ServerHost) -> Vec<String> {
        self.active_ids().into_iter().filter(|id| host.player(*id).is_none()).map(|id| self.name_of(id)).collect()
    }

    pub fn assign(&mut self, host: &mut dyn ServerHost, p: PlayerRef, role: Role) -> Text {
        let id = uuid_string(p.uuid());
        let name = name_of_player(host, p);
        self.s.runners.shift_remove(&id);
        self.s.hunters.shift_remove(&id);
        self.s.targets.remove(&id);

        if role == Role::Runner {
            self.s.runners.insert(id.clone(), name.clone());

            if self.s.phase != Phase::Idle {
                self.s.eliminated.shift_remove(&id);
                self.s.lives_left.entry(id).or_insert(self.s.runner_lives);
            }
        } else {
            self.s.hunters.insert(id, name.clone());
        }

        self.save();
        Text::literal(format!("{name} is now a {}.", if role == Role::Runner { "runner" } else { "hunter" }))
    }

    /// Removes someone by name, online or not. None if nobody matched.
    pub fn remove(&mut self, host: &mut dyn ServerHost, name: &str) -> Option<Text> {
        let found = self
            .s
            .runners
            .iter()
            .chain(self.s.hunters.iter())
            .filter(|(_, n)| n.eq_ignore_ascii_case(name))
            .map(|(k, _)| k.clone())
            .last()?;

        let shown = self.s.runners.get(&found).or_else(|| self.s.hunters.get(&found)).cloned().unwrap_or_default();
        self.s.runners.shift_remove(&found);
        self.s.hunters.shift_remove(&found);
        self.s.targets.remove(&found);
        self.s.lives_left.remove(&found);
        self.s.eliminated.shift_remove(&found);

        if let Some(p) = parse_uuid(&found).and_then(|u| host.player(u)) {
            self.release(host, p);
        }

        self.save();

        if self.s.phase != Phase::Idle && self.living_runners().is_empty() {
            self.end(host, Winner::None, "no runners are left in the hunt");
        }

        Some(Text::literal(format!("{shown} is out of the hunt and won't be waited for.")))
    }

    pub fn role_names(&self) -> Vec<String> {
        self.s.runners.values().chain(self.s.hunters.values()).cloned().collect()
    }

    pub fn runner_names(&self) -> Vec<String> {
        self.living_runners().into_iter().map(|id| self.name_of(id)).collect()
    }

    // ------------------------------------------------------------------ match flow

    /// Starts a hunt, or says why it can't.
    pub fn start(&mut self, host: &mut dyn ServerHost, head_start_override: Option<i32>) -> Result<(), String> {
        if self.s.phase != Phase::Idle {
            return Err("A hunt is already going. Use /manhunt stop first.".to_owned());
        }

        if self.s.runners.is_empty() || self.s.hunters.is_empty() {
            return Err(
                "Pick at least one runner and one hunter first: /manhunt runner <player> and /manhunt hunter <player>."
                    .to_owned(),
            );
        }

        self.s.eliminated.clear();
        let missing = self.missing_names(host);

        if !missing.is_empty() {
            return Err(format!(
                "Waiting for {} to join. Use /manhunt remove <name> to play without them.",
                missing.join(", ")
            ));
        }

        self.s.lives_left = self.s.runners.keys().map(|k| (k.clone(), self.s.runner_lives)).collect();
        self.s.targets.clear();
        self.s.last_seen.clear();
        self.s.elapsed_ticks = 0;
        let head_start = head_start_override.unwrap_or(self.s.head_start_seconds);
        self.s.head_start_ticks_left = head_start * 20;
        self.s.pause_reason.clear();
        self.s.paused_by_host = false;
        self.s.last_result.clear();
        self.s.spectate_at.clear();
        self.s.spectate_on_join.clear();
        self.resume_ticks_left = -1;
        self.anchors.clear();
        self.snapshots.clear();

        for id in self.active_ids() {
            let Some(p) = host.player(id) else { continue };

            if p.game_mode(host) == Some(GameMode::Spectator) {
                p.set_game_mode(host, GameMode::Survival);
            }

            if let Some(living) = host.living(p.entity()) {
                if let Some(max) = living.max_health(host) {
                    living.set_health(host, max);
                }
            }
            p.set_food_level(host, 20);
            p.set_saturation(host, 5.0);
            p.entity().clear_fire(host);

            if self.is_runner(id) {
                let sub = if self.s.runner_lives > 1 {
                    format!("Kill the dragon. You have {} lives.", self.s.runner_lives)
                } else {
                    "Kill the dragon. Don't die.".to_owned()
                };
                title(host, p, "Run!", Color::Green, &sub);
            } else {
                let sub = if head_start > 0 { format!("Head start: {head_start} seconds") } else { "Stop the runners".to_owned() };
                title(host, p, "Hunt!", Color::Red, &sub);
            }
        }

        self.s.phase = Phase::Running;
        self.apply_world_freeze(host);
        self.maintain_compasses(host);
        let runners: Vec<&str> = self.s.runners.values().map(String::as_str).collect();
        let hunters: Vec<&str> = self.s.hunters.values().map(String::as_str).collect();
        let tail = if head_start > 0 { format!(". Hunters wait {head_start}s.") } else { ".".to_owned() };
        self.broadcast(host, Text::literal(format!("The hunt is on! Runners: {}. Hunters: {}{tail}", runners.join(", "), hunters.join(", "))));
        self.save();
        Ok(())
    }

    /// Pauses a running hunt.
    pub fn pause(&mut self, host: &mut dyn ServerHost, reason: &str, by_host: bool) {
        if self.s.phase == Phase::Idle {
            return;
        }

        let was_running = self.s.phase == Phase::Running;
        let was_counting_down = self.resume_ticks_left >= 0;
        self.s.phase = Phase::Paused;
        self.s.paused_by_host = self.s.paused_by_host || by_host;
        self.s.pause_reason = reason.to_owned();
        self.resume_ticks_left = -1;
        self.paused_ticks = 0;
        self.ran_while_paused = 0;
        self.freeze_warned = false;
        self.apply_world_freeze(host);

        // Like the pause menu in singleplayer: any open chest, furnace or trade screen closes.
        for p in online(host) {
            if self.is_active(p.uuid())
                && let Some(menu) = p.container_menu(host)
                && menu.container_id(host).is_some_and(|id| id != 0)
            {
                menu.close_container(host);
            }
        }

        if was_running || was_counting_down {
            for p in online(host) {
                if self.is_active(p.uuid()) {
                    title(host, p, "Paused", Color::Yellow, &capitalise(reason));
                }
            }
        }

        let tail = if self.s.paused_by_host { " The host can /manhunt resume." } else { " It resumes when everyone is back." };
        self.broadcast(host, Text::literal(format!("Paused: {reason}.{tail}")));
        self.save();
    }

    /// Starts the resume countdown, whoever is missing.
    pub fn resume(&mut self, host: &mut dyn ServerHost) {
        if self.s.phase != Phase::Paused {
            return;
        }

        self.s.paused_by_host = false;
        self.start_countdown(host);
    }

    fn start_countdown(&mut self, host: &mut dyn ServerHost) {
        self.resume_ticks_left = self.s.resume_countdown_seconds * 20;
        let missing = self.missing_names(host);
        let head = if missing.is_empty() { "Everyone's here. ".to_owned() } else { format!("Resuming without {}. ", missing.join(", ")) };
        self.broadcast(host, Text::literal(format!("{head}Back on in {} seconds.", self.s.resume_countdown_seconds)));
    }

    fn resume_now(&mut self, host: &mut dyn ServerHost) {
        self.s.phase = Phase::Running;
        self.s.pause_reason.clear();
        self.s.paused_by_host = false;
        self.resume_ticks_left = -1;
        self.apply_world_freeze(host);
        self.leave_pause(host);

        for p in online(host) {
            if self.is_active(p.uuid()) {
                title(host, p, "Go!", Color::Green, "");
            }
        }

        self.save();
    }

    /// Releases everyone who was held for the pause, and puts back what their own clock changed meanwhile.
    fn leave_pause(&mut self, host: &mut dyn ServerHost) {
        for p in online(host) {
            if !self.anchors.contains_key(&p.uuid()) {
                continue;
            }

            self.release(host, p);
            self.restore(host, p);
        }

        self.snapshots.clear();
    }

    pub fn end(&mut self, host: &mut dyn ServerHost, winner: Winner, why: &str) {
        if self.s.phase == Phase::Idle {
            return;
        }

        let was_paused = self.s.phase == Phase::Paused;
        self.s.phase = Phase::Idle;
        self.s.head_start_ticks_left = 0;
        self.s.paused_by_host = false;
        self.s.pause_reason.clear();
        self.resume_ticks_left = -1;
        self.apply_world_freeze(host);

        if was_paused {
            self.leave_pause(host);
        }

        for p in online(host) {
            self.release(host, p);
        }

        self.anchors.clear();
        self.held_entities.clear();
        self.snapshots.clear();
        let time = format_time(self.s.elapsed_ticks);
        let (head, color) = match winner {
            Winner::Runners => ("Runners win!", Color::Green),
            Winner::Hunters => ("Hunters win!", Color::Red),
            Winner::None => ("Hunt over", Color::Yellow),
        };

        for p in online(host) {
            title(host, p, head, color, &time);
        }

        self.s.last_result = format!("{} {time} ({why})", winner.name());
        let line = colored(head, color)
            .append(colored(format!(" {}. Time: {time} (pauses not counted).", capitalise(why)), Color::White));
        self.broadcast(host, line);

        if winner != Winner::None {
            // The whole winning team gets the win, including runners who were already out.
            let team = if winner == Winner::Hunters { self.s.hunters.clone() } else { self.s.runners.clone() };
            self.wins.add_wins(&team, winner == Winner::Hunters);
            self.wins.save();
            self.wins.refresh_viewers(host);
            self.spectate_after_win(host);
        }

        self.maintain_compasses(host);
        self.save();
    }

    /// Game over: everyone in the hunt watches as a spectator, from wherever they are (or where they died).
    fn spectate_after_win(&mut self, host: &mut dyn ServerHost) {
        let everyone: Vec<String> = self.s.runners.keys().chain(self.s.hunters.keys()).cloned().collect();

        for key in everyone {
            match parse_uuid(&key).and_then(|id| host.player(id)) {
                None => {
                    self.s.spectate_on_join.insert(key);
                }
                Some(p) if is_dead(host, p) => {
                    // Still on the death screen: they come back where they died (see `respawn_at`), then
                    // `on_respawn` makes them a spectator.
                    if !self.s.spectate_at.contains_key(&key) {
                        let spot = spot_of(host, p);
                        self.s.spectate_at.insert(key, spot);
                    }
                }
                Some(p) => {
                    p.set_game_mode(host, GameMode::Spectator);
                }
            }
        }
    }

    /// Where a dead player comes back when they press Respawn: where they died, if they're out. None means the
    /// usual spawn point (bed, anchor or world spawn).
    pub fn respawn_at(&self, host: &dyn ServerHost, p: PlayerRef) -> Option<Spot> {
        let mut spot = self.s.spectate_at.get(&uuid_string(p.uuid()))?.clone();
        // Died in the void or above the build limit: still somewhere to watch from.
        let (min_y, height) = host
            .levels_named(&spot.dim)
            .unwrap_or(match spot.dim.as_str() {
                "minecraft:overworld" => (-64, 384),
                _ => (0, 256),
            });
        spot.y = spot.y.clamp(f64::from(min_y), f64::from(min_y + height - 1));
        Some(spot)
    }

    pub fn on_dragon_killed(&mut self, host: &mut dyn ServerHost) {
        if self.s.phase != Phase::Idle {
            self.end(host, Winner::Runners, "the dragon is dead");
        }
    }

    pub fn on_player_death(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let id = p.uuid();

        if self.s.phase == Phase::Idle || !self.is_runner(id) || self.is_eliminated(id) {
            return;
        }

        let key = uuid_string(id);
        let left = self.s.lives_left.get(&key).copied().unwrap_or(1) - 1;
        self.s.lives_left.insert(key.clone(), left.max(0));
        let name = name_of_player(host, p);

        if left > 0 {
            self.broadcast(host, Text::literal(format!("{name} died. {} left.", plural(left, "life", "lives"))));
            self.save();
            return;
        }

        self.s.eliminated.insert(key.clone());
        self.anchors.remove(&id);
        // They watch the rest from where they died, as a spectator.
        let spot = spot_of(host, p);
        self.s.spectate_at.insert(key, spot);
        self.broadcast(host, Text::literal(format!("{name} is out!")));
        self.save();

        if self.living_runners().is_empty() {
            self.end(host, Winner::Hunters, "every runner is out");
        }
    }

    pub fn on_respawn(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let id = p.uuid();
        // Hold a respawned player where they respawned, not where they died.
        self.anchors.remove(&id);
        self.snapshots.remove(&id);

        // Out, or dead when the hunt was won: back where they died (`respawn_at` put them there), as a spectator.
        if self.s.spectate_at.remove(&uuid_string(id)).is_some() {
            p.set_game_mode(host, GameMode::Spectator);
            self.save();
            return;
        }

        if self.s.phase != Phase::Idle && self.is_runner(id) && self.is_eliminated(id) {
            p.set_game_mode(host, GameMode::Spectator);
        }
    }

    pub fn on_join(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let id = p.uuid();
        let key = uuid_string(id);
        let name = name_of_player(host, p);

        // Keep names fresh (Bedrock players can change gamertag).
        if let Some(n) = self.s.runners.get_mut(&key) {
            *n = name.clone();
        }

        if let Some(n) = self.s.hunters.get_mut(&key) {
            *n = name.clone();
        }

        if self.s.phase != Phase::Idle && self.is_runner(id) && self.is_eliminated(id) {
            p.set_game_mode(host, GameMode::Spectator);
        }

        // Missed the end of a hunt that was won: a spectator like everyone else.
        if self.s.phase == Phase::Idle && self.s.spectate_on_join.shift_remove(&key) && !is_dead(host, p) {
            p.set_game_mode(host, GameMode::Spectator);
        }

        // Everyone who has ever been in a world with the mod gets a row on the win board.
        if self.wins.seen(id, &name) {
            self.wins.save();
            self.wins.refresh_viewers(host);
        }

        if self.s.phase == Phase::Paused && self.is_active(id) {
            let missing = self.missing_names(host);
            let tail = if missing.is_empty() { ".".to_owned() } else { format!(". Still waiting for {}.", missing.join(", ")) };
            let _ = p.tell(host, prefix(Text::literal(format!("The hunt is paused{tail}"))));
        }

        self.dirty = true;
    }

    pub fn on_disconnect(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let id = p.uuid();
        self.release(host, p);
        self.snapshots.remove(&id);
        self.wins.stop_viewing(id);

        if self.s.phase == Phase::Idle || !self.is_active(id) {
            return;
        }

        let name = name_of_player(host, p);

        if self.s.phase == Phase::Running || self.resume_ticks_left >= 0 {
            self.pause(host, &format!("{name} left the game"), false);
        } else {
            self.broadcast(host, Text::literal(format!("{name} left. Still paused.")));
        }
    }

    // ------------------------------------------------------------------ ticking

    pub fn tick(&mut self, host: &mut dyn ServerHost) {
        self.ticks += 1;

        match self.s.phase {
            Phase::Idle => self.freeze(host, &HashSet::new()),
            Phase::Running => self.tick_running(host),
            Phase::Paused => self.tick_paused(host),
        }

        if self.ticks % 20 == 0 {
            self.maintain_compasses(host);

            if self.dirty {
                self.save();
            }
        }
    }

    fn tick_running(&mut self, host: &mut dyn ServerHost) {
        self.s.elapsed_ticks += 1;
        let mut frozen = HashSet::new();

        if self.s.head_start_ticks_left > 0 {
            self.s.head_start_ticks_left -= 1;
            frozen = self.s.hunters.keys().filter_map(|k| parse_uuid(k)).collect();

            if self.s.head_start_ticks_left % 20 == 0 {
                let sec = self.s.head_start_ticks_left / 20;

                for p in online(host) {
                    if self.is_hunter(p.uuid()) {
                        if sec > 0 {
                            let _ = p.action_bar(host, colored(format!("Head start: {sec}s"), Color::Yellow));
                        } else {
                            title(host, p, "Go get them!", Color::Red, "");
                        }
                    }
                }

                if sec == 0 {
                    self.broadcast(host, Text::literal("Hunters are free!"));
                }
            }
        }

        self.freeze(host, &frozen);

        if self.ticks % 10 == 0 {
            self.record_last_seen(host);
            self.update_trackers(host);
        }

        if self.ticks % 20 == 0 {
            self.dirty = true;
        }
    }

    fn tick_paused(&mut self, host: &mut dyn ServerHost) {
        self.paused_ticks += 1;
        self.keep_world_frozen(host);
        let active: HashSet<u128> = self.active_ids().into_iter().collect();
        self.freeze(host, &active);

        if self.resume_ticks_left >= 0 {
            if self.resume_ticks_left % 20 == 0 && self.resume_ticks_left > 0 {
                let sec = self.resume_ticks_left / 20;

                for p in online(host) {
                    if self.is_active(p.uuid()) {
                        title(host, p, &format!("Resuming in {sec}"), Color::Yellow, "");
                    }
                }
            }

            if self.resume_ticks_left == 0 {
                self.resume_now(host);
                return;
            }

            self.resume_ticks_left -= 1;
            return;
        }

        let missing = self.missing_names(host);

        if self.s.auto_resume && !self.s.paused_by_host && missing.is_empty() {
            self.start_countdown(host);
            return;
        }

        if self.ticks % 40 == 0 {
            let bar = if self.s.paused_by_host {
                colored("Paused by the host", Color::Yellow)
            } else {
                let who = if missing.is_empty() { "the host".to_owned() } else { missing.join(", ") };
                colored(format!("Paused: waiting for {who}"), Color::Yellow)
            };

            for p in online(host) {
                if self.is_active(p.uuid()) {
                    let _ = p.action_bar(host, bar.clone());
                }
            }
        }
    }

    // ------------------------------------------------------------------ freezing

    /// Held in place: either the hunt is paused, or this is a hunter waiting out the head start.
    pub fn is_frozen(&self, id: u128) -> bool {
        self.anchors.contains_key(&id)
    }

    /// The same, for a hook that only knows the player's entity id.
    pub fn is_frozen_entity(&self, entity: u32) -> bool {
        self.held_entities.contains(&entity)
    }

    fn freeze(&mut self, host: &mut dyn ServerHost, ids: &HashSet<u128>) {
        let mut held = HashSet::new();

        for p in online(host) {
            if ids.contains(&p.uuid()) {
                self.hold_in_place(host, p);
                held.insert(p.entity().id());
            } else if self.anchors.contains_key(&p.uuid()) {
                self.release(host, p);
            }
        }

        self.anchors.retain(|id, _| ids.contains(id));
        self.held_entities = held;
    }

    fn hold_in_place(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let id = p.uuid();
        let dim = dimension_of(host, p);
        let Some(pos) = p.entity().position(host) else { return };
        let fresh = self.anchors.get(&id).is_none_or(|a| a.dim != dim);

        if fresh {
            let vehicle = p
                .entity()
                .root_vehicle(host)
                .filter(|v| *v != p.entity())
                .and_then(|v| v.position(host).map(|at| (v, at)));
            self.anchors.insert(id, Anchor { dim, pos, vehicle });

            // No walking, no jumping, and no gravity, so someone caught mid-jump or mid-fall hangs in the air.
            if let Some(living) = host.living(p.entity()) {
                for (attribute, modifier) in HOLD_ATTRIBUTES {
                    let modifier = AttributeModifier::new(modifier_id(modifier), -1.0, AttributeOperation::AddMultipliedTotal);
                    living.replace_attribute_modifier(host, attribute, modifier, ModifierLifetime::Transient);
                }
            }

            if self.s.phase == Phase::Paused && !self.snapshots.contains_key(&id) {
                let snapshot = snapshot_of(host, p);
                self.snapshots.insert(id, snapshot);
            }

            // Whatever momentum they had is gone.
            match self.anchors[&id].vehicle {
                Some((vehicle, _)) => {
                    vehicle.set_velocity(host, [0.0; 3]);
                }
                None => {
                    p.entity().set_velocity(host, [0.0; 3]);
                }
            }

            return;
        }

        let anchor = &self.anchors[&id];

        // Riding: the boat, minecart or mount is what gets held. Its rider's game steers it, so it is put back
        // whenever it moves. (The Java mod refuses the rider's steering packets instead; Sunrise has no hook there.)
        if let Some((vehicle, at)) = anchor.vehicle {
            if vehicle.position(host).is_some_and(|now| dist_sqr(now, at) > 1.0e-4) {
                vehicle.teleport_to(host, at, None);
                vehicle.set_velocity(host, [0.0; 3]);
            }
            return;
        }

        // Only a player who really moved is put back: a teleport would end the fall they were held in, and the
        // fall damage after the pause with it.
        if dist_sqr(pos, anchor.pos) > 0.04 {
            let at = anchor.pos;
            p.entity().teleport_to(host, at, None);
            p.entity().set_velocity(host, [0.0; 3]);
        }
    }

    fn release(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let anchor = self.anchors.remove(&p.uuid());
        self.held_entities.remove(&p.entity().id());

        if let Some(living) = host.living(p.entity()) {
            for (attribute, modifier) in HOLD_ATTRIBUTES {
                living.remove_attribute_modifier(host, attribute, &modifier_id(modifier));
            }
        }

        // Whatever speed the rider's own game built up by holding a key while held is thrown away.
        if let Some(Anchor { vehicle: Some((vehicle, _)), .. }) = anchor {
            vehicle.set_velocity(host, [0.0; 3]);
        }
    }

    /// Puts back what changed about a held player while the hunt was paused.
    fn restore(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        let Some(snapshot) = self.snapshots.remove(&p.uuid()) else { return };

        if is_dead(host, p) {
            return;
        }

        if let Some(food) = snapshot.food {
            p.set_food_level(host, food.level);
            p.set_saturation(host, food.saturation);
            p.set_exhaustion(host, food.exhaustion);
        }

        if let Some(ticks) = snapshot.fire_ticks {
            p.entity().set_remaining_fire_ticks(host, ticks);
        }

        if let Some(air) = snapshot.air {
            p.entity().set_air_supply(host, air);
        }

        if let Some(living) = host.living(p.entity()) {
            // Healing that happened during the pause is taken back; nothing could have hurt them.
            if let Some(health) = snapshot.health
                && living.health(host).is_some_and(|now| now > health)
            {
                living.set_health(host, health);
            }

            // An effect only ever gets longer when it is given again, so each is taken off and given back with
            // the time it had left when the pause started.
            for effect in snapshot.effects {
                living.remove_effect(host, effect.id);
                living.add_effect(host, &effect);
            }
        }
    }

    /// While paused the whole world is tick-frozen, the same thing `/tick freeze` does: mobs, projectiles, the
    /// day/night clock, weather, furnaces, crops, water and lava all stop.
    fn apply_world_freeze(&mut self, host: &mut dyn ServerHost) {
        let want = self.s.phase == Phase::Paused && self.s.freeze_world_while_paused;

        if want {
            self.freeze_world(host);
        } else if self.s.world_frozen_by_us {
            if host.tick_rate_is_frozen() == Some(true) {
                host.commands().run_command("tick unfreeze");
            }

            self.s.world_frozen_by_us = false;
        }
    }

    fn freeze_world(&mut self, host: &mut dyn ServerHost) {
        if host.tick_rate_is_frozen() != Some(true) {
            let commands = host.commands();
            commands.run_command("tick sprint stop");
            commands.run_command("tick freeze");
            self.s.world_frozen_by_us = true;
        } else if self.world_running {
            // Frozen, but someone is stepping it forward.
            host.commands().run_command("tick step stop");
        }
    }

    pub fn world_is_frozen(&self, host: &dyn ServerHost) -> bool {
        host.tick_rate_is_frozen() == Some(true) && !self.world_running
    }

    /// Runs every tick of a pause. Re-freezes the world if a command or another mod un-froze it, and tells the
    /// host if the world still isn't holding still, instead of failing quietly.
    fn keep_world_frozen(&mut self, host: &mut dyn ServerHost) {
        if !self.s.freeze_world_while_paused {
            return;
        }

        if self.world_running {
            self.ran_while_paused += 1;
        }

        if !self.world_is_frozen(host) {
            self.freeze_world(host);
        }

        if self.paused_ticks % 20 != 0 {
            return;
        }

        if self.paused_ticks >= 40 && self.ran_while_paused > 2 && !self.freeze_warned {
            self.freeze_warned = true;
            log::warn!(
                "The world ran {} ticks in one second of a paused hunt. Another mod is overriding tick freezing.",
                self.ran_while_paused
            );
            self.broadcast(
                host,
                colored(
                    "Heads up: the world isn't staying frozen during this pause. Another mod is probably overriding /tick freeze.",
                    Color::Red,
                ),
            );
        }

        self.ran_while_paused = 0;
    }

    // ------------------------------------------------------------------ tracking

    /// The inventory slots holding a tracker.
    fn tracker_slots(host: &dyn ServerHost, p: PlayerRef, compass: Option<ItemKey>) -> Vec<(u32, Option<Target>)> {
        p.with_inventory(host, |inv| {
            inv.iter()
                .filter(|(_, view)| tracker::is_tracker_view(view, compass))
                .map(|(slot, view)| (slot, tracker::target_of(&view)))
                .collect()
        })
        .unwrap_or_default()
    }

    /// Hunters always have exactly the trackers they need; nobody else keeps one.
    pub fn maintain_compasses(&mut self, host: &mut dyn ServerHost) {
        let compass = tracker::compass_key(host);

        for p in online(host) {
            let should_have = self.s.phase != Phase::Idle && self.is_hunter(p.uuid());
            let slots = Self::tracker_slots(host, p, compass);

            if !should_have {
                for (slot, _) in &slots {
                    let _ = p.set_inventory_slot(host, *slot, None);
                }
            } else if slots.is_empty() && !is_dead(host, p)
                && let Some(stack) = tracker::make(host)
            {
                let _ = p.give_stack(host, stack);
            }
        }
    }

    fn record_last_seen(&mut self, host: &mut dyn ServerHost) {
        for id in self.living_runners() {
            let Some(p) = host.player(id) else { continue };
            let Some(pos) = p.entity().block_position(host) else { continue };
            let dim = dimension_of(host, p);
            self.s.last_seen.entry(uuid_string(id)).or_default().insert(dim, pos);
        }
    }

    fn nearest_runner(&self, host: &dyn ServerHost, hunter: PlayerRef) -> Option<u128> {
        let dim = dimension_of(host, hunter);
        let here = hunter.entity().position(host)?;
        let mut best = None;
        let mut best_dist = f64::MAX;

        for id in self.living_runners() {
            if let Some(r) = host.player(id)
                && dimension_of(host, r) == dim
                && let Some(at) = r.entity().position(host)
            {
                let d = dist_sqr(at, here);
                if d < best_dist {
                    best_dist = d;
                    best = Some(id);
                }
            }
        }

        if best.is_some() {
            return best;
        }

        let seen_here = self
            .living_runners()
            .into_iter()
            .find(|id| self.s.last_seen.get(&uuid_string(*id)).is_some_and(|seen| seen.contains_key(&dim)));
        seen_here.or_else(|| self.living_runners().first().copied())
    }

    /// Where the hunter's compass points, and the line shown above their hotbar while they hold it.
    fn resolve_target(&self, host: &dyn ServerHost, hunter: PlayerRef) -> (Option<Target>, String) {
        let chosen = self.s.targets.get(&uuid_string(hunter.uuid())).and_then(|k| parse_uuid(k));
        let runner = match chosen {
            Some(r) if self.is_runner(r) && !self.is_eliminated(r) => Some(r),
            _ => self.nearest_runner(host, hunter),
        };

        let Some(runner) = runner else {
            return (None, "No runners left to track".to_owned());
        };

        let name = self.name_of(runner);
        let dim = dimension_of(host, hunter);
        let here = hunter.entity().position(host).unwrap_or_default();
        let r = host.player(runner);

        if let Some(r) = r
            && dimension_of(host, r) == dim
            && let Some(pos) = r.entity().block_position(host)
        {
            let dist = dist_sqr(here, [f64::from(pos[0]) + 0.5, f64::from(pos[1]), f64::from(pos[2]) + 0.5]).sqrt() as i64;
            return (Some(Target { dim, pos }), format!("Tracking {name} · {dist} blocks"));
        }

        if let Some(last) = self.s.last_seen.get(&uuid_string(runner)).and_then(|seen| seen.get(&dim)) {
            let dist = dist_sqr(here, [f64::from(last[0]) + 0.5, f64::from(last[1]), f64::from(last[2]) + 0.5]).sqrt() as i64;
            let where_ = if r.is_none() { " is offline" } else { " is in another dimension" };
            return (Some(Target { dim, pos: *last }), format!("{name}{where_} · last seen {dist} blocks away"));
        }

        (None, format!("{name}{}", if r.is_none() { " is offline" } else { " has not been in this dimension" }))
    }

    fn update_trackers(&mut self, host: &mut dyn ServerHost) {
        let compass = tracker::compass_key(host);

        for p in online(host) {
            if !self.is_hunter(p.uuid()) {
                continue;
            }

            let (target, text) = self.resolve_target(host, p);

            for (slot, now) in Self::tracker_slots(host, p, compass) {
                if now == target {
                    continue;
                }

                let stack = p.with_inventory(host, |inv| inv.get(slot).and_then(|view| view.project())).flatten();

                if let Some(stack) = stack.and_then(|s| tracker::pointed(s, target.clone())) {
                    let _ = p.set_inventory_slot(host, slot, Some(stack));
                }
            }

            let holding = host.living(p.entity()).is_some_and(|living| {
                [Hand::Main, Hand::Off].into_iter().any(|hand| {
                    living.with_hand_item(host, hand, |view| tracker::is_tracker_view(&view, compass)).unwrap_or(false)
                })
            });

            if holding {
                let _ = p.action_bar(host, colored(text, Color::Gold));
            }
        }
    }

    /// Using the tracker cycles through the runners, then back to "nearest". True when it was a tracker.
    pub fn on_use_tracker(&mut self, host: &mut dyn ServerHost, p: PlayerRef, is_tracker: bool) -> bool {
        if !is_tracker || !self.is_hunter(p.uuid()) || self.s.phase == Phase::Idle {
            return false;
        }

        let runners = self.living_runners();
        let key = uuid_string(p.uuid());
        let current = self.s.targets.get(&key).and_then(|k| parse_uuid(k));
        let next = current.and_then(|c| runners.iter().position(|r| *r == c)).map_or(0, |i| i + 1);

        if next >= runners.len() {
            self.s.targets.remove(&key);
            let _ = p.action_bar(host, colored("Tracking the nearest runner", Color::Gold));
        } else {
            self.s.targets.insert(key, uuid_string(runners[next]));
            let _ = p.action_bar(host, colored(format!("Tracking {}", self.name_of(runners[next])), Color::Gold));
        }

        self.dirty = true;
        true
    }

    /// Picks who a hunter's compass follows: a runner by name, or the nearest with None.
    pub fn track(&mut self, hunter: PlayerRef, runner_name: Option<&str>) -> Result<(), String> {
        if !self.is_hunter(hunter.uuid()) {
            return Err("Only hunters have a tracker.".to_owned());
        }

        let key = uuid_string(hunter.uuid());

        let Some(runner_name) = runner_name else {
            self.s.targets.remove(&key);
            self.dirty = true;
            return Ok(());
        };

        for id in self.living_runners() {
            if self.name_of(id).eq_ignore_ascii_case(runner_name) {
                self.s.targets.insert(key, uuid_string(id));
                self.dirty = true;
                return Ok(());
            }
        }

        Err(format!("No runner called {runner_name} is still in the hunt."))
    }

    pub fn give_compass(&mut self, host: &mut dyn ServerHost, p: PlayerRef) {
        if self.is_hunter(p.uuid()) && self.s.phase != Phase::Idle {
            self.maintain_compasses(host);
        }
    }

    // ------------------------------------------------------------------ status and messages

    pub fn status(&self, host: &dyn ServerHost) -> Vec<Text> {
        let mut out = Vec::new();
        let phase = match self.s.phase {
            Phase::Idle => {
                let last = if self.s.last_result.is_empty() { String::new() } else { format!(" (last: {})", self.s.last_result) };
                format!("No hunt running{last}")
            }
            Phase::Running => {
                let head = if self.s.head_start_ticks_left > 0 { format!(", head start {}s", self.s.head_start_ticks_left / 20) } else { String::new() };
                format!("Running, {}{head}", format_time(self.s.elapsed_ticks))
            }
            Phase::Paused => {
                let missing = self.missing_names(host);
                let tail = if self.resume_ticks_left >= 0 {
                    ", resuming".to_owned()
                } else if self.s.paused_by_host {
                    ", waiting for /manhunt resume".to_owned()
                } else if missing.is_empty() {
                    String::new()
                } else {
                    format!(", waiting for {}", missing.join(", "))
                };
                format!("Paused at {} ({}){tail}", format_time(self.s.elapsed_ticks), self.s.pause_reason)
            }
        };
        out.push(Text::literal(phase));

        if self.s.phase == Phase::Paused {
            out.push(Text::literal(if self.world_is_frozen(host) {
                "World: frozen (mobs, day/night, furnaces, crops, water)"
            } else {
                "World: NOT frozen"
            }));
        }

        let online_now = |key: &str| parse_uuid(key).is_some_and(|u| host.player(u).is_some());
        let runners: Vec<String> = self
            .s
            .runners
            .iter()
            .map(|(key, name)| {
                let tag = if self.s.eliminated.contains(key) {
                    "out".to_owned()
                } else {
                    let on = if online_now(key) { "online" } else { "offline" };
                    if self.s.phase != Phase::Idle {
                        format!("{on}, {} lives", self.s.lives_left.get(key).copied().unwrap_or(self.s.runner_lives))
                    } else {
                        on.to_owned()
                    }
                };
                format!("{name} ({tag})")
            })
            .collect();
        let hunters: Vec<String> = self
            .s
            .hunters
            .iter()
            .map(|(key, name)| format!("{name} ({})", if online_now(key) { "online" } else { "offline" }))
            .collect();

        out.push(Text::literal(format!("Runners: {}", if runners.is_empty() { "none".to_owned() } else { runners.join(", ") })));
        out.push(Text::literal(format!("Hunters: {}", if hunters.is_empty() { "none".to_owned() } else { hunters.join(", ") })));
        out.push(Text::literal(format!(
            "Settings: {}, head start {}s, auto-resume {}",
            plural(self.s.runner_lives, "life", "lives"),
            self.s.head_start_seconds,
            if self.s.auto_resume { "on" } else { "off" }
        )));
        out
    }

    /// A line in everyone's chat and the server log.
    pub fn broadcast(&self, host: &mut dyn ServerHost, body: Text) {
        let _ = host.messages().broadcast(prefix(body));
    }
}

/// Where a player is now, facing the way they face.
fn spot_of(host: &dyn ServerHost, p: PlayerRef) -> Spot {
    let pos = p.entity().position(host).unwrap_or_default();
    let rot = p.entity().rotation(host).unwrap_or_default();
    Spot { dim: dimension_of(host, p), x: pos[0], y: pos[1], z: pos[2], y_rot: rot[0], x_rot: rot[1] }
}

fn snapshot_of(host: &dyn ServerHost, p: PlayerRef) -> Snapshot {
    let living = host.living(p.entity());
    let mut effects = Vec::new();

    if let Some(living) = living {
        let _ = living.visit_effects(host, &mut |effect| {
            effects.push(effect);
            ControlFlow::Continue(())
        });
    }

    Snapshot {
        food: p.food(host),
        fire_ticks: p.entity().fire_ticks(host),
        air: p.entity().air_supply(host),
        health: living.and_then(|l| l.health(host)),
        effects,
    }
}

/// The lowest block and height of a dimension, by its id.
trait LevelsNamed {
    fn levels_named(&self, dim: &str) -> Option<(i32, i32)>;
}

impl LevelsNamed for dyn ServerHost + '_ {
    fn levels_named(&self, dim: &str) -> Option<(i32, i32)> {
        let mut found = None;
        let _ = self.levels().visit_levels(&mut |level| {
            if level.dimension().id(self) == Some(dim) {
                found = level.height(self);
                return ControlFlow::Break(());
            }
            ControlFlow::Continue(())
        });
        found
    }
}
