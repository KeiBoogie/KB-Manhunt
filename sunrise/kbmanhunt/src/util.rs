//! Small helpers shared by the hunt, the win board and the commands.

use mod_api::Text;
use mod_api::text::TextStyle;
use std::path::Path;

/// A UUID as the Java mod writes it: lowercase, hyphenated.
pub fn uuid_string(id: u128) -> String {
    let h = format!("{id:032x}");
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

pub fn parse_uuid(text: &str) -> Option<u128> {
    let hex: String = text.chars().filter(|c| *c != '-').collect();
    if hex.len() != 32 {
        return None;
    }
    u128::from_str_radix(&hex, 16).ok()
}

/// Ticks as h:mm:ss.
pub fn format_time(ticks: i64) -> String {
    let sec = ticks.max(0) / 20;
    format!("{}:{:02}:{:02}", sec / 3600, (sec / 60) % 60, sec % 60)
}

pub fn capitalise(text: &str) -> String {
    let mut chars = text.chars();
    match chars.next() {
        Some(first) => first.to_uppercase().chain(chars).collect(),
        None => String::new(),
    }
}

pub fn plural(n: i32, one: &str, many: &str) -> String {
    format!("{n} {}", if n == 1 { one } else { many })
}

/// Vanilla's named colours, as `ChatFormatting` spells them.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Color {
    Gold,
    White,
    Green,
    Red,
    Yellow,
    DarkGray,
}

impl Color {
    pub fn name(self) -> &'static str {
        match self {
            Self::Gold => "gold",
            Self::White => "white",
            Self::Green => "green",
            Self::Red => "red",
            Self::Yellow => "yellow",
            Self::DarkGray => "dark_gray",
        }
    }
}

pub fn colored(text: impl Into<String>, color: Color) -> Text {
    let mut style = TextStyle::default();
    style.color = Some(color.name().to_owned());
    Text::literal(text).with_style(style)
}

pub fn bold(text: impl Into<String>, color: Color) -> Text {
    let mut style = TextStyle::default();
    style.color = Some(color.name().to_owned());
    style.bold = Some(true);
    Text::literal(text).with_style(style)
}

/// `[Manhunt] ` in gold, then the message in white.
pub fn prefix(body: Text) -> Text {
    colored("[Manhunt] ", Color::Gold).append(white(body))
}

/// Puts `body` inside a white component, so its own colours still win.
pub fn white(body: Text) -> Text {
    colored("", Color::White).append(body)
}

/// A title or subtitle line for `/title`, in vanilla's text JSON.
pub fn title_json(text: &str, color: Option<Color>) -> String {
    let mut json = serde_json::json!({ "text": text });
    if let Some(color) = color {
        json["color"] = serde_json::Value::String(color.name().to_owned());
    }
    json.to_string()
}

/// Writes through a temporary file, so a crash mid-write never leaves half a file.
pub fn write_atomic(path: &Path, text: &str) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut tmp = path.as_os_str().to_owned();
    tmp.push(".tmp");
    let tmp = std::path::PathBuf::from(tmp);
    match std::fs::write(&tmp, text).and_then(|()| std::fs::rename(&tmp, path)) {
        Ok(()) => Ok(()),
        Err(_) => std::fs::write(path, text),
    }
}

/// Moves a file saved under the mod's old name (PauseHunt) to the new one, unless the new one already exists.
pub fn adopt_old_file(old: &Path, now: &Path) {
    if old.exists() && !now.exists() {
        match std::fs::rename(old, now) {
            Ok(()) => log::info!("Carried {} over to {}", old.display(), now.display()),
            Err(e) => log::warn!("Could not carry {} over to {}: {e}", old.display(), now.display()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uuids_round_trip_in_the_java_format() {
        let id = 0x1234_5678_9abc_def0_0fed_cba9_8765_4321u128;
        let text = uuid_string(id);
        assert_eq!(text, "12345678-9abc-def0-0fed-cba987654321");
        assert_eq!(parse_uuid(&text), Some(id));
        assert_eq!(parse_uuid("not a uuid"), None);
    }

    #[test]
    fn time_is_hours_minutes_seconds() {
        assert_eq!(format_time(0), "0:00:00");
        assert_eq!(format_time(20 * 61), "0:01:01");
        assert_eq!(format_time(20 * 3725), "1:02:05");
    }

    #[test]
    fn capitalises_the_first_letter() {
        assert_eq!(capitalise("the world was closed"), "The world was closed");
        assert_eq!(capitalise(""), "");
    }

    #[test]
    fn title_json_is_vanilla_text() {
        assert_eq!(title_json("Run!", Some(Color::Green)), r#"{"color":"green","text":"Run!"}"#);
        assert_eq!(title_json("", None), r#"{"text":""}"#);
    }
}
