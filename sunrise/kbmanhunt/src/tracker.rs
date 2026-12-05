//! The runner tracker: a compass tagged in its custom data, pointed with a lodestone target.

use mod_api::{Component, Host, Identifier, ItemKey, ItemStack, ItemStackView, JavaString, Tag};

pub const TRACKER_TAG: &str = "kbmanhunt_tracker";
/// What tracker compasses were tagged with before the mod was renamed from PauseHunt; some are still in inventories.
pub const OLD_TRACKER_TAG: &str = "pausehunt_tracker";

/// `minecraft:custom_data`, read as its compound's keys.
struct CustomData;

impl Component for CustomData {
    type Value = Tag;

    fn id(&self) -> &str {
        "minecraft:custom_data"
    }

    fn decode(&self, value: &Tag) -> Option<Tag> {
        Some(value.clone())
    }

    fn encode(&self, value: Tag) -> Tag {
        value
    }
}

/// Where a compass points: a dimension and a block, or nowhere (it spins).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Target {
    pub dim: String,
    pub pos: [i32; 3],
}

/// `minecraft:lodestone_tracker`: `{target: {dimension, pos}, tracked: false}`; no target makes the needle spin.
struct LodestoneTracker;

impl Component for LodestoneTracker {
    type Value = Option<Target>;

    fn id(&self) -> &str {
        "minecraft:lodestone_tracker"
    }

    fn decode(&self, value: &Tag) -> Option<Option<Target>> {
        let Tag::Compound(tracker) = value else { return None };
        let Some(Tag::Compound(target)) = tracker.get(&JavaString::from("target")) else {
            return Some(None);
        };
        let dim = match target.get(&JavaString::from("dimension")) {
            Some(Tag::String(s)) => s.to_string().ok()?,
            _ => return Some(None),
        };
        let pos = match target.get(&JavaString::from("pos")) {
            Some(Tag::IntArray(p)) if p.len() == 3 => [p[0], p[1], p[2]],
            _ => return Some(None),
        };
        Some(Some(Target { dim, pos }))
    }

    fn encode(&self, value: Option<Target>) -> Tag {
        let mut tracker = mod_api::Compound::new();
        if let Some(target) = value {
            let mut t = mod_api::Compound::new();
            t.insert(JavaString::from("dimension"), Tag::String(JavaString::from(target.dim.as_str())));
            t.insert(JavaString::from("pos"), Tag::IntArray(target.pos.to_vec()));
            tracker.insert(JavaString::from("target"), Tag::Compound(t));
        }
        tracker.insert(JavaString::from("tracked"), Tag::Byte(0));
        Tag::Compound(tracker)
    }
}

pub fn compass_key(host: &dyn Host) -> Option<ItemKey> {
    host.item_key(&Identifier::parse("minecraft:compass").ok()?)
}

fn tagged(data: Option<Tag>) -> bool {
    let Some(Tag::Compound(tag)) = data else { return false };
    tag.contains_key(&JavaString::from(TRACKER_TAG)) || tag.contains_key(&JavaString::from(OLD_TRACKER_TAG))
}

pub fn is_tracker_view(view: &ItemStackView<'_>, compass: Option<ItemKey>) -> bool {
    Some(view.item()) == compass && tagged(view.get(&CustomData))
}

pub fn is_tracker(stack: &ItemStack, compass: Option<ItemKey>) -> bool {
    Some(stack.item()) == compass && tagged(stack.get(&CustomData))
}

pub fn target_of(view: &ItemStackView<'_>) -> Option<Target> {
    view.get(&LodestoneTracker).flatten()
}

/// The same stack, pointing at `target`.
pub fn pointed(mut stack: ItemStack, target: Option<Target>) -> Option<ItemStack> {
    stack.set(&LodestoneTracker, target).ok()?;
    Some(stack)
}

/// A new tracker: gold, not italic, and it vanishes on death so runners can't pick one up.
pub fn make(host: &dyn Host) -> Option<ItemStack> {
    let json = serde_json::json!({
        "id": "minecraft:compass",
        "count": 1,
        "components": {
            "minecraft:custom_name": { "text": "Runner Tracker", "italic": false, "color": "gold" },
            "minecraft:custom_data": { TRACKER_TAG: true },
            "minecraft:enchantments": { "minecraft:vanishing_curse": 1 },
        },
    });
    match host.item_from_json(&json.to_string()) {
        Ok(stack) => stack,
        Err(e) => {
            log::warn!("Could not make a tracker compass: {e:?}");
            None
        }
    }
}
