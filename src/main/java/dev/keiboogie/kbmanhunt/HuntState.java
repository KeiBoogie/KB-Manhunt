package dev.keiboogie.kbmanhunt;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Everything about the hunt that is saved with the world, in world/kbmanhunt.json (pausehunt.json before the rename). */
public final class HuntState {
	public enum Phase {
		IDLE, RUNNING, PAUSED
	}

	/** 2: the head start default went from 0 to 30 seconds. */
	public static final int CURRENT_VERSION = 2;
	public static final int DEFAULT_HEAD_START = 30;

	public int version = CURRENT_VERSION;
	public Phase phase = Phase.IDLE;

	// Settings
	public int runnerLives = 1;
	public int headStartSeconds = DEFAULT_HEAD_START;
	public boolean autoResume = true;
	public int resumeCountdownSeconds = 5;
	public boolean freezeWorldWhilePaused = true;

	// Roles: player UUID -> last known name
	public Map<String, String> runners = new LinkedHashMap<>();
	public Map<String, String> hunters = new LinkedHashMap<>();

	// The current match
	public Map<String, Integer> livesLeft = new HashMap<>();
	public Set<String> eliminated = new LinkedHashSet<>();
	/** Hunter UUID -> runner UUID they picked; missing means "nearest runner". */
	public Map<String, String> targets = new HashMap<>();
	/** Runner UUID -> dimension id -> last block position seen there. */
	public Map<String, Map<String, int[]>> lastSeen = new HashMap<>();
	public long elapsedTicks;
	public int headStartTicksLeft;
	public String pauseReason = "";
	public boolean pausedByHost;
	public boolean worldFrozenByUs;
	public String lastResult = "";
	/** Someone who is out (a runner on their last life, or anyone dead when a hunt is won): where they come back, as a spectator. */
	public Map<String, Spot> spectateAt = new HashMap<>();
	/** In the hunt but offline when it was won: made a spectator when they come back. */
	public Set<String> spectateOnJoin = new LinkedHashSet<>();

	/** A place in a dimension, facing a direction. */
	public static final class Spot {
		public String dim;
		public double x;
		public double y;
		public double z;
		public float yRot;
		public float xRot;
	}

	void fillMissing() {
		if (phase == null) {
			phase = Phase.IDLE;
		}

		if (runners == null) {
			runners = new LinkedHashMap<>();
		}

		if (hunters == null) {
			hunters = new LinkedHashMap<>();
		}

		if (livesLeft == null) {
			livesLeft = new HashMap<>();
		}

		if (eliminated == null) {
			eliminated = new LinkedHashSet<>();
		}

		if (targets == null) {
			targets = new HashMap<>();
		}

		if (lastSeen == null) {
			lastSeen = new HashMap<>();
		}

		if (pauseReason == null) {
			pauseReason = "";
		}

		if (lastResult == null) {
			lastResult = "";
		}

		if (spectateAt == null) {
			spectateAt = new HashMap<>();
		}

		spectateAt.values().removeIf(spot -> spot == null || spot.dim == null);

		if (spectateOnJoin == null) {
			spectateOnJoin = new LinkedHashSet<>();
		}

		if (version < 2) {
			// Saved before the default changed: a 0 there is the old default, not a choice.
			if (headStartSeconds == 0) {
				headStartSeconds = DEFAULT_HEAD_START;
			}

			version = CURRENT_VERSION;
		}

		runnerLives = Math.max(1, runnerLives);
		resumeCountdownSeconds = Math.max(0, resumeCountdownSeconds);
		headStartSeconds = Math.max(0, headStartSeconds);
	}
}
