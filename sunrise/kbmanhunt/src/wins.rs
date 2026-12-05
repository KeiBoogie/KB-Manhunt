//! Hunter and runner wins for everyone who has ever been in a world with the mod running on this computer, across
//! all worlds: `config/kbmanhunt-wins.json`, the same file and shape as the Java mod's. Anyone can put it on their
//! own sidebar with `/manhunt scoreboard`, or list it in chat with `/manhunt wins`.

use crate::util::{Color, bold, colored, uuid_string, write_atomic};
use indexmap::IndexMap;
use mod_api::{ServerHost, Sidebar, SidebarLine, Text};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::PathBuf;

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Row {
    pub name: String,
    pub hunter_wins: i32,
    pub runner_wins: i32,
}

impl Row {
    pub fn total(&self) -> i32 {
        self.hunter_wins + self.runner_wins
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct Data {
    pub version: i32,
    /// Player UUID -> their wins.
    pub players: IndexMap<String, Row>,
}

impl Default for Data {
    fn default() -> Self {
        Self { version: 1, players: IndexMap::new() }
    }
}

pub struct Wins {
    file: Option<PathBuf>,
    pub d: Data,
    /// Who has the board on their sidebar right now.
    viewers: HashSet<u128>,
}

impl Wins {
    pub fn load(file: Option<PathBuf>) -> Self {
        let mut d = Data::default();

        if let Some(path) = &file
            && path.exists()
        {
            match std::fs::read_to_string(path).map_err(|e| e.to_string()).and_then(|t| {
                serde_json::from_str::<Option<Data>>(&t).map_err(|e| e.to_string())
            }) {
                Ok(Some(loaded)) => d = loaded,
                Ok(None) => {}
                Err(e) => log::warn!("Could not read {}: {e}", path.display()),
            }
        }

        for (key, row) in d.players.iter_mut() {
            if row.name.is_empty() {
                row.name = key.clone();
            }
        }

        Self { file, d, viewers: HashSet::new() }
    }

    pub fn save(&self) {
        let Some(path) = &self.file else { return };
        let text = serde_json::to_string_pretty(&self.d).unwrap_or_default();
        if let Err(e) = write_atomic(path, &text) {
            log::warn!("Could not save {}: {e}", path.display());
        }
    }

    /// Gives someone a row the first time they're seen, and keeps their name current. Returns whether anything
    /// changed.
    pub fn seen(&mut self, id: u128, name: &str) -> bool {
        let key = uuid_string(id);
        match self.d.players.get_mut(&key) {
            None => {
                self.d.players.insert(key, Row { name: name.to_owned(), ..Row::default() });
                true
            }
            Some(row) if row.name != name => {
                row.name = name.to_owned();
                true
            }
            Some(_) => false,
        }
    }

    /// One win each for a whole team: UUID -> name, as the hunt keeps its roles.
    pub fn add_wins(&mut self, team: &IndexMap<String, String>, hunters: bool) {
        for (key, name) in team {
            let row = self.d.players.entry(key.clone()).or_default();
            if row.name.is_empty() {
                row.name = name.clone();
            }
            if hunters {
                row.hunter_wins += 1;
            } else {
                row.runner_wins += 1;
            }
        }
    }

    /// Most wins first; a tie goes alphabetically, the same order the sidebar uses.
    pub fn ranked(&self) -> Vec<Row> {
        let mut rows: Vec<Row> = self.d.players.values().cloned().collect();
        rows.sort_by(|a, b| b.total().cmp(&a.total()).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
        rows
    }

    fn legend() -> Text {
        colored("Hunter", Color::Red).append(colored(" · ", Color::DarkGray)).append(colored("Runner", Color::Green))
    }

    /// A row's two numbers: hunter wins in red, runner wins in green.
    fn cell(row: &Row) -> Text {
        colored(row.hunter_wins.to_string(), Color::Red)
            .append(colored(" · ", Color::DarkGray))
            .append(colored(row.runner_wins.to_string(), Color::Green))
    }

    /// For `/manhunt wins`: every row, not just the 15 a sidebar has room for.
    pub fn table(&self) -> Vec<Text> {
        let mut out = vec![Text::literal("Wins: ").append(Self::legend())];
        let rows = self.ranked();

        if rows.is_empty() {
            out.push(Text::literal("Nobody has played yet."));
        }

        for (i, row) in rows.iter().enumerate() {
            out.push(Text::literal(format!("{}. {}  ", i + 1, row.name)).append(Self::cell(row)));
        }

        out
    }

    fn sidebar(&self) -> Sidebar {
        let title = bold("Wins  ", Color::Gold).append(Self::legend());
        let lines = self
            .ranked()
            .iter()
            .take(15)
            .map(|row| SidebarLine {
                text: Text::literal(row.name.clone()),
                value: Some(Self::cell(row)),
                ..Default::default()
            })
            .collect();
        Sidebar { title, lines, ..Default::default() }
    }

    /// Shows the board on this player's sidebar (only they see it), or takes it down. Returns whether it's up now.
    pub fn toggle(&mut self, host: &mut dyn ServerHost, player: mod_api::PlayerRef) -> bool {
        if self.viewers.remove(&player.uuid()) {
            let _ = player.set_sidebar(host, None);
            return false;
        }

        self.viewers.insert(player.uuid());
        let _ = player.set_sidebar(host, Some(self.sidebar()));
        true
    }

    pub fn stop_viewing(&mut self, id: u128) {
        self.viewers.remove(&id);
    }

    /// Wins or names changed: anyone with the board up gets the new one.
    pub fn refresh_viewers(&mut self, host: &mut dyn ServerHost) {
        let viewers: Vec<u128> = self.viewers.iter().copied().collect();
        for id in viewers {
            match host.player(id) {
                Some(player) => {
                    let _ = player.set_sidebar(host, Some(self.sidebar()));
                }
                None => {
                    self.viewers.remove(&id);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn most_wins_first_then_alphabetical() {
        let mut wins = Wins::load(None);
        wins.seen(1, "zed");
        wins.seen(2, "Amy");
        wins.seen(3, "bob");
        let mut hunters = IndexMap::new();
        hunters.insert(uuid_string(1), "zed".to_owned());
        wins.add_wins(&hunters, true);
        let names: Vec<String> = wins.ranked().into_iter().map(|r| r.name).collect();
        assert_eq!(names, ["zed", "Amy", "bob"]);
    }

    #[test]
    fn a_name_change_is_noticed() {
        let mut wins = Wins::load(None);
        assert!(wins.seen(7, "Old"));
        assert!(!wins.seen(7, "Old"));
        assert!(wins.seen(7, "New"));
        assert_eq!(wins.d.players[&uuid_string(7)].name, "New");
    }

    #[test]
    fn reads_the_java_file() {
        let data: Data = serde_json::from_str(
            r#"{"version":1,"players":{"00000000-0000-0000-0000-000000000001":{"name":"Alex","hunterWins":2,"runnerWins":5}}}"#,
        )
        .unwrap();
        assert_eq!(data.players["00000000-0000-0000-0000-000000000001"].runner_wins, 5);
    }
}
