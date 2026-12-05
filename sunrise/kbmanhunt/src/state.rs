//! Everything about the hunt that is saved with the world, in `<world>/kbmanhunt.json`.
//!
//! The file has the same shape as the Java mod's, so a world keeps its hunt, roles and settings when it moves
//! between the Fabric mod and this one.

use indexmap::{IndexMap, IndexSet};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// 2: the head start default went from 0 to 30 seconds.
pub const CURRENT_VERSION: i32 = 2;
pub const DEFAULT_HEAD_START: i32 = 30;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Phase {
    #[default]
    Idle,
    Running,
    Paused,
}

/// A place in a dimension, facing a direction.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Spot {
    pub dim: String,
    pub x: f64,
    pub y: f64,
    pub z: f64,
    pub y_rot: f32,
    pub x_rot: f32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HuntState {
    pub version: i32,
    pub phase: Phase,

    // Settings
    pub runner_lives: i32,
    pub head_start_seconds: i32,
    pub auto_resume: bool,
    pub resume_countdown_seconds: i32,
    pub freeze_world_while_paused: bool,

    // Roles: player UUID -> last known name
    pub runners: IndexMap<String, String>,
    pub hunters: IndexMap<String, String>,

    // The current match
    pub lives_left: HashMap<String, i32>,
    pub eliminated: IndexSet<String>,
    /// Hunter UUID -> runner UUID they picked; missing means "nearest runner".
    pub targets: HashMap<String, String>,
    /// Runner UUID -> dimension id -> last block position seen there.
    pub last_seen: HashMap<String, HashMap<String, [i32; 3]>>,
    pub elapsed_ticks: i64,
    pub head_start_ticks_left: i32,
    pub pause_reason: String,
    pub paused_by_host: bool,
    pub world_frozen_by_us: bool,
    pub last_result: String,
    /// Someone who is out (a runner on their last life, or anyone dead when a hunt is won): where they come back,
    /// as a spectator.
    pub spectate_at: HashMap<String, Spot>,
    /// In the hunt but offline when it was won: made a spectator when they come back.
    pub spectate_on_join: IndexSet<String>,
}

impl Default for HuntState {
    fn default() -> Self {
        Self {
            version: CURRENT_VERSION,
            phase: Phase::Idle,
            runner_lives: 1,
            head_start_seconds: DEFAULT_HEAD_START,
            auto_resume: true,
            resume_countdown_seconds: 5,
            freeze_world_while_paused: true,
            runners: IndexMap::new(),
            hunters: IndexMap::new(),
            lives_left: HashMap::new(),
            eliminated: IndexSet::new(),
            targets: HashMap::new(),
            last_seen: HashMap::new(),
            elapsed_ticks: 0,
            head_start_ticks_left: 0,
            pause_reason: String::new(),
            paused_by_host: false,
            world_frozen_by_us: false,
            last_result: String::new(),
            spectate_at: HashMap::new(),
            spectate_on_join: IndexSet::new(),
        }
    }
}

impl HuntState {
    /// Reads a saved state. A missing field takes its default, as Gson leaves a Java field at its initial value.
    pub fn from_json(text: &str) -> Result<Self, serde_json::Error> {
        let mut state: Self = serde_json::from_str(text)?;
        state.fill_missing();
        Ok(state)
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string_pretty(self).unwrap_or_else(|_| "{}".to_owned())
    }

    /// Upgrades old saves and puts settings back in range.
    pub fn fill_missing(&mut self) {
        self.spectate_at.retain(|_, spot| !spot.dim.is_empty());

        if self.version < 2 {
            // Saved before the default changed: a 0 there is the old default, not a choice.
            if self.head_start_seconds == 0 {
                self.head_start_seconds = DEFAULT_HEAD_START;
            }

            self.version = CURRENT_VERSION;
        }

        self.runner_lives = self.runner_lives.max(1);
        self.resume_countdown_seconds = self.resume_countdown_seconds.max(0);
        self.head_start_seconds = self.head_start_seconds.max(0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_a_file_the_java_mod_wrote() {
        let text = r#"{
  "version": 2,
  "phase": "PAUSED",
  "runnerLives": 3,
  "headStartSeconds": 45,
  "autoResume": false,
  "resumeCountdownSeconds": 5,
  "freezeWorldWhilePaused": true,
  "runners": {"11111111-1111-1111-1111-111111111111": "Alex"},
  "hunters": {"22222222-2222-2222-2222-222222222222": "Steve"},
  "livesLeft": {"11111111-1111-1111-1111-111111111111": 2},
  "eliminated": [],
  "targets": {},
  "lastSeen": {"11111111-1111-1111-1111-111111111111": {"minecraft:overworld": [1, 64, -3]}},
  "elapsedTicks": 1200,
  "headStartTicksLeft": 0,
  "pauseReason": "Alex left the game",
  "pausedByHost": false,
  "worldFrozenByUs": true,
  "lastResult": "",
  "spectateAt": {"22222222-2222-2222-2222-222222222222": {"dim": "minecraft:the_nether", "x": 1.5, "y": 70.0, "z": 2.5, "yRot": 90.0, "xRot": 0.0}},
  "spectateOnJoin": []
}"#;
        let state = HuntState::from_json(text).unwrap();
        assert_eq!(state.phase, Phase::Paused);
        assert_eq!(state.runner_lives, 3);
        assert_eq!(state.head_start_seconds, 45);
        assert!(!state.auto_resume);
        assert_eq!(state.runners.get("11111111-1111-1111-1111-111111111111").unwrap(), "Alex");
        assert_eq!(state.last_seen["11111111-1111-1111-1111-111111111111"]["minecraft:overworld"], [1, 64, -3]);
        assert_eq!(state.spectate_at["22222222-2222-2222-2222-222222222222"].dim, "minecraft:the_nether");
        assert_eq!(state.elapsed_ticks, 1200);
    }

    #[test]
    fn an_old_zero_head_start_becomes_the_new_default() {
        let state = HuntState::from_json(r#"{"version": 1, "headStartSeconds": 0}"#).unwrap();
        assert_eq!(state.head_start_seconds, DEFAULT_HEAD_START);
        assert_eq!(state.version, CURRENT_VERSION);

        // As in the Java mod, a missing version reads as the current one, so a 0 there was chosen.
        let unversioned = HuntState::from_json(r#"{"headStartSeconds": 0}"#).unwrap();
        assert_eq!(unversioned.head_start_seconds, 0);

        let chosen = HuntState::from_json(r#"{"version": 2, "headStartSeconds": 0}"#).unwrap();
        assert_eq!(chosen.head_start_seconds, 0);
    }

    #[test]
    fn writes_the_java_field_names() {
        let json = HuntState::default().to_json();
        for field in ["\"runnerLives\"", "\"headStartSeconds\"", "\"phase\": \"IDLE\"", "\"spectateOnJoin\""] {
            assert!(json.contains(field), "{field} missing from {json}");
        }
    }

    #[test]
    fn settings_are_put_back_in_range() {
        let state = HuntState::from_json(r#"{"runnerLives": 0, "resumeCountdownSeconds": -4}"#).unwrap();
        assert_eq!(state.runner_lives, 1);
        assert_eq!(state.resume_countdown_seconds, 0);
    }
}
