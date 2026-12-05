//! KB Manhunt for Sunrise: the same manhunt as the Fabric mod, as a native Sunrise mod.
//!
//! It runs inside the host's game when the world is opened to LAN, so players join with an unmodded game. Each
//! hook below hands the moment to [`hunt::Hunt`], which does what the Java mod's `Hunt` does.

mod commands;
mod hunt;
mod state;
mod tracker;
mod util;
mod wins;

use hunt::Hunt;
use mod_api::{
    self, AttackEntityEvent, BreakBlockEvent, DragonFightWonEvent, EntityInteractEvent, EntityTravelToDimensionEvent,
    Flow, HitHost, Host, HostSide, Hooks, InteractionResult, LeftClickBlockEvent, LevelDimension, LevelKey,
    LivingDeathEvent, LivingIncomingDamageEvent, PlayerLoggedInEvent, PlayerLoggedOutEvent, PlayerRef,
    PlayerRespawnPositionEvent, PlayerRespawnedEvent, RegisterCommandsEvent, Registrar, RegistrationContext,
    RightClickBlockEvent, RightClickItemEvent, ServerHost, ServerStartedEvent, ServerStoppedEvent, ServerStoppingEvent,
    ServerTickEvent, ServerTickPhase,
};
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

pub const MOD_ID: &str = "kbmanhunt";

/// The open world's hunt. None while no world is open.
static HUNT: Mutex<Option<Hunt>> = Mutex::new(None);
/// Set when the dragon dies; its hook can't change the world, so the next server tick ends the hunt.
static DRAGON_KILLED: AtomicBool = AtomicBool::new(false);

/// Runs `f` with the hunt. None when no world is open, or when the hunt is already busy further up this call:
/// something the hunt itself did (a teleport, a game mode change) can reach the game's hooks again.
pub fn with_hunt<R>(f: impl FnOnce(&mut Hunt) -> R) -> Option<R> {
    let mut guard = match HUNT.try_lock() {
        Ok(guard) => guard,
        Err(std::sync::TryLockError::Poisoned(poisoned)) => poisoned.into_inner(),
        Err(std::sync::TryLockError::WouldBlock) => return None,
    };
    guard.as_mut().map(f)
}

/// Whether this player is being held by the hunt (paused, or a hunter in the head start).
fn held(id: u128) -> bool {
    with_hunt(|h| h.is_frozen(id)).unwrap_or(false)
}

fn acting_player(host: &dyn ServerHost) -> Option<PlayerRef> {
    host.players().acting_player()
}

fn cancel_if_held(host: &dyn ServerHost, cancelled: &mut bool) -> Flow {
    if acting_player(host).is_some_and(|p| held(p.uuid())) {
        *cancelled = true;
        return Flow::Cancel;
    }
    Flow::Continue
}

#[derive(Default)]
struct KbManhunt;

#[mod_api::sunrise_mod]
impl Hooks for KbManhunt {
    fn register(&self, r: &mut dyn Registrar, _: &RegistrationContext) {
        r.register_command_argument("role_name", commands::NameArgument { names: Hunt::role_names });
        r.register_command_argument("runner_name", commands::NameArgument { names: Hunt::runner_names });
    }

    fn register_commands(&self, _: &mut dyn ServerHost, event: &mut RegisterCommandsEvent<'_>) {
        commands::register(event.commands);
    }

    fn server_started(&self, host: &mut dyn ServerHost, _: &mut ServerStartedEvent) {
        if !host.on(MOD_ID) {
            return;
        }

        let mut hunt = Hunt::new(host);
        hunt.load(host);
        DRAGON_KILLED.store(false, Ordering::Relaxed);
        *HUNT.lock().unwrap_or_else(|p| p.into_inner()) = Some(hunt);
    }

    fn server_stopping(&self, _: &mut dyn ServerHost, _: &mut ServerStoppingEvent) {
        with_hunt(Hunt::on_server_stopping);
    }

    fn server_stopped(&self, _: &mut dyn ServerHost, _: &mut ServerStoppedEvent) {
        let mut guard = HUNT.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(hunt) = guard.as_mut() {
            hunt.save();
        }
        *guard = None;
    }

    fn server_tick(&self, host: &mut dyn ServerHost, event: &mut ServerTickEvent<'_>) {
        match event.phase {
            ServerTickPhase::ServerTickStart { world_running } => {
                with_hunt(|h| h.world_running = world_running);
            }
            ServerTickPhase::ServerTickEnd { .. } => {
                with_hunt(|h| {
                    if DRAGON_KILLED.swap(false, Ordering::Relaxed) {
                        h.on_dragon_killed(host);
                    }
                    h.tick(host);
                });
            }
            _ => {}
        }
    }

    fn player_logged_in(&self, host: &mut dyn ServerHost, event: &mut PlayerLoggedInEvent<'_>) {
        if let Some(p) = host.player(event.player) {
            with_hunt(|h| h.on_join(host, p));
        }
    }

    fn player_logged_out(&self, host: &mut dyn ServerHost, event: &mut PlayerLoggedOutEvent<'_>) {
        if let Some(p) = host.player(event.player) {
            with_hunt(|h| h.on_disconnect(host, p));
        }
    }

    /// Nobody takes damage while held (paused, or a hunter waiting out the head start).
    fn living_incoming_damage(&self, _: &mut dyn HitHost, event: &mut LivingIncomingDamageEvent<'_>) -> Flow {
        if event.kind == "minecraft:player"
            && u32::try_from(event.entity).is_ok_and(|id| with_hunt(|h| h.is_frozen_entity(id)).unwrap_or(false))
        {
            event.cancelled = true;
            return Flow::Cancel;
        }
        Flow::Continue
    }

    fn living_death(&self, host: &mut dyn ServerHost, event: &mut LivingDeathEvent<'_>) -> Flow {
        if event.kind == "minecraft:player" {
            let dying = host.players().server_players().into_iter().find(|p| p.entity().id() == event.entity);
            if let Some(p) = dying {
                with_hunt(|h| h.on_player_death(host, p));
            }
        }
        Flow::Continue
    }

    /// Someone who's out respawns where they died instead of at their bed or the world spawn (which is left as it
    /// was).
    fn player_respawn_position(&self, host: &mut dyn ServerHost, event: &mut PlayerRespawnPositionEvent<'_>) {
        // The End's exit portal asks for the same position; that isn't a death.
        if event.from_end_fight {
            return;
        }

        let Some(spot) = with_hunt(|h| h.respawn_at(host, event.player)).flatten() else { return };
        let Ok(key) = LevelKey::parse(&spot.dim) else { return };
        *event.level = LevelDimension::of_level(key);
        *event.position = [spot.x, spot.y, spot.z];
        event.yaw = spot.y_rot;
        event.pitch = spot.x_rot;
    }

    fn player_respawned(&self, host: &mut dyn ServerHost, event: &mut PlayerRespawnedEvent<'_>) {
        if event.end_conquered {
            return;
        }
        if let Some(p) = host.player(event.player) {
            with_hunt(|h| h.on_respawn(host, p));
        }
    }

    /// The dragon dying means the runners win.
    fn dragon_fight_won(&self, _: &dyn Host, _: &mut DragonFightWonEvent) -> Option<bool> {
        DRAGON_KILLED.store(true, Ordering::Relaxed);
        None
    }

    // Held players can look around and chat, but can't touch anything.

    fn right_click_item(&self, host: HostSide<'_>, event: &mut RightClickItemEvent<'_>) -> Flow {
        let HostSide::Server(host) = host else { return Flow::Continue };
        let Some(p) = host.player(event.click.player) else { return Flow::Continue };
        let is_tracker = tracker::is_tracker(event.click.stack, tracker::compass_key(host));

        // Using the tracker cycles through the runners.
        if with_hunt(|h| h.on_use_tracker(host, p, is_tracker)).unwrap_or(false) {
            event.cancelled = true;
            *event.cancellation_result = InteractionResult::Success;
            return Flow::Cancel;
        }

        if held(p.uuid()) {
            event.cancelled = true;
            *event.cancellation_result = InteractionResult::Fail;
            return Flow::Cancel;
        }

        Flow::Continue
    }

    fn right_click_block(&self, host: HostSide<'_>, event: &mut RightClickBlockEvent<'_>) -> Flow {
        if matches!(host, HostSide::Server(_)) && held(event.click.player) {
            event.cancelled = true;
            *event.cancellation_result = InteractionResult::Fail;
            return Flow::Cancel;
        }
        Flow::Continue
    }

    fn entity_interact(&self, host: HostSide<'_>, _: &mut EntityInteractEvent<'_>) -> Option<InteractionResult> {
        let HostSide::Server(host) = host else { return None };
        acting_player(host).is_some_and(|p| held(p.uuid())).then_some(InteractionResult::Fail)
    }

    fn left_click_block(&self, host: &mut dyn ServerHost, event: &mut LeftClickBlockEvent) -> Flow {
        cancel_if_held(host, &mut event.cancelled)
    }

    fn attack_entity(&self, host: &mut dyn ServerHost, event: &mut AttackEntityEvent<'_>) -> Flow {
        cancel_if_held(host, &mut event.cancelled)
    }

    fn break_block(&self, host: &mut dyn ServerHost, event: &mut BreakBlockEvent<'_>) -> Flow {
        cancel_if_held(host, &mut event.cancelled)
    }

    /// A held player standing in a portal stays put. (The Java mod stops their portal timer instead.)
    fn entity_travel_to_dimension(&self, _: &mut dyn ServerHost, event: &mut EntityTravelToDimensionEvent<'_>) -> Flow {
        if with_hunt(|h| h.is_frozen_entity(event.entity.id())).unwrap_or(false) {
            event.cancelled = true;
            return Flow::Cancel;
        }
        Flow::Continue
    }
}
