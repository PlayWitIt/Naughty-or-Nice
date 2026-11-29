package com.greysworkshop.naughtyornice;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.text.Text;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Saved, ordered Baritone command plans, plus the safety checks shared by non-trip Baritone jobs.
 * Plans are local to this installation. Each step is one Baritone command and runs after the previous one finishes.
 */
public final class BaritoneJobs {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = NNConfig.dir().resolve("baritone-jobs.json");
	private static final long START_GRACE_MS = 3_000;
	private static final long SAFETY_REPEAT_MS = 15_000;
	private static final List<String> PROCESS_GETTERS = List.of("getElytraProcess", "getMineProcess", "getFollowProcess",
			"getFarmProcess", "getExploreProcess", "getBuilderProcess", "getGetToBlockProcess", "getCustomGoalProcess");

	public static final class Step {
		public String command = "";
		public String label = "";

		public Step() {}
	}

	public static final class Plan {
		public String id = UUID.randomUUID().toString();
		public String name = "New job";
		public List<Step> steps = new ArrayList<>();

		public Plan() {}
	}

	private static final class Saved {
		List<Plan> plans = new ArrayList<>();
	}

	private static List<Plan> plans = new ArrayList<>();
	private static String activePlanId;
	private static int stepIndex;
	private static long stepStarted;
	private static boolean sawWork;
	private static String status = "";
	private static long lastSafetyAlert;
	private static boolean lowHealthLatched;

	private BaritoneJobs() {}

	public static void load() {
		plans = new ArrayList<>();
		if (!Files.exists(FILE)) return;
		try (Reader reader = Files.newBufferedReader(FILE)) {
			JsonElement json = JsonParser.parseReader(reader);
			Saved saved = GSON.fromJson(json, Saved.class);
			if (saved == null || saved.plans == null) return;
			for (Plan p : saved.plans) {
				if (p == null || p.id == null || p.name == null) continue;
				if (p.steps == null) p.steps = new ArrayList<>();
				p.steps.removeIf(s -> s == null || s.command == null || s.command.isBlank());
				for (Step s : p.steps) {
					if (s.label == null) s.label = "";
				}
				plans.add(p);
			}
		} catch (Exception e) {
			NaughtyOrNiceClient.LOGGER.error("Could not read {}", FILE, e);
		}
	}

	public static List<Plan> plans() {
		return List.copyOf(plans);
	}

	public static Plan plan(String id) {
		if (id == null) return null;
		return plans.stream().filter(p -> p.id.equals(id)).findFirst().orElse(null);
	}

	public static Plan create(String name) {
		Plan p = new Plan();
		p.name = name == null || name.isBlank() ? "New job" : name.strip();
		plans.add(p);
		save();
		return p;
	}

	public static boolean delete(String id) {
		if (id == null) return false;
		if (id.equals(activePlanId)) cancel();
		boolean removed = plans.removeIf(p -> p.id.equals(id));
		if (removed) save();
		return removed;
	}

	public static boolean addStep(String id, String command, String label) {
		Plan p = plan(id);
		if (p == null || command == null) return false;
		String clean = command.strip().replaceFirst("^/", "");
		if (clean.isEmpty() || clean.contains("\n") || clean.contains("\r")) return false;
		String first = clean.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
		if (List.of("stop", "pause", "resume", "cancel", "forcecancel").contains(first)) return false;
		boolean known = BaritoneBridge.commands().stream().anyMatch(c -> c.names().stream().anyMatch(n -> n.equalsIgnoreCase(first)));
		if (!known) return false;
		Step s = new Step();
		s.command = clean;
		s.label = label == null || label.isBlank() ? clean : label.strip();
		p.steps.add(s);
		save();
		return true;
	}

	public static void removeStep(String id, int at) {
		Plan p = plan(id);
		if (p == null || at < 0 || at >= p.steps.size()) return;
		p.steps.remove(at);
		save();
	}

	public static void moveStep(String id, int at, int by) {
		Plan p = plan(id);
		int to = at + by;
		if (p == null || at < 0 || at >= p.steps.size() || to < 0 || to >= p.steps.size()) return;
		Step s = p.steps.remove(at);
		p.steps.add(to, s);
		save();
	}

	public static boolean start(MinecraftClient client, String id) {
		Plan p = plan(id);
		if (!BaritoneBridge.present()) {
			status = "Baritone isn't installed";
			return false;
		}
		if (client == null || client.player == null || client.world == null) {
			status = "Join a world before starting a job";
			return false;
		}
		if (activePlanId != null) {
			status = "A saved job is already running";
			return false;
		}
		if (p == null || p.steps.isEmpty()) {
			status = "Add at least one step first";
			return false;
		}
		if (hasWork()) {
			status = "Stop the current Baritone task first";
			return false;
		}
		activePlanId = p.id;
		stepIndex = 0;
		status = "Starting " + p.name;
		startStep();
		return activePlanId != null;
	}

	public static boolean active() {
		return activePlanId != null;
	}

	public static int currentStep() {
		return stepIndex;
	}

	public static int stepCount() {
		Plan p = plan(activePlanId);
		return p == null ? 0 : p.steps.size();
	}

	public static String activeName() {
		Plan p = plan(activePlanId);
		return p == null ? "" : p.name;
	}

	public static String activeStepLabel() {
		Plan p = plan(activePlanId);
		return p == null || stepIndex >= p.steps.size() ? "" : p.steps.get(stepIndex).label;
	}

	public static String status() {
		return status;
	}

	public static void cancel() {
		if (activePlanId != null) BaritoneBridge.run("stop");
		activePlanId = null;
		stepIndex = 0;
		sawWork = false;
		status = "Job stopped";
	}

	/** Called once a second from the client tick. */
	public static void tick(MinecraftClient client) {
		tickSafety(client);
		if (activePlanId == null) return;
		Plan p = plan(activePlanId);
		if (p == null || stepIndex >= p.steps.size()) {
			finish();
			return;
		}
		if (BaritoneBridge.paused()) return;
		if (hasWork()) {
			sawWork = true;
			return;
		}
		if (sawWork || System.currentTimeMillis() - stepStarted >= START_GRACE_MS) {
			stepIndex++;
			if (stepIndex >= p.steps.size()) {
				finish();
			} else {
				startStep();
			}
		}
	}

	private static void startStep() {
		Plan p = plan(activePlanId);
		if (p == null || stepIndex >= p.steps.size()) {
			finish();
			return;
		}
		Step s = p.steps.get(stepIndex);
		stepStarted = System.currentTimeMillis();
		sawWork = false;
		status = "Step " + (stepIndex + 1) + " of " + p.steps.size() + ": " + s.label;
		if (!BaritoneBridge.run(s.command)) {
			status = "Couldn't start step: " + s.label;
			activePlanId = null;
		}
	}

	private static void finish() {
		String name = activeName();
		activePlanId = null;
		stepIndex = 0;
		sawWork = false;
		status = name.isBlank() ? "Job complete" : "Finished " + name;
	}

	private static boolean hasWork() {
		if (BaritoneBridge.isPathing()) return true;
		for (String getter : PROCESS_GETTERS) {
			if (BaritoneBridge.processActive(getter)) return true;
		}
		return false;
	}

	private static boolean onTrip() {
		return SmartTravel.active() || HighwayRoam.active() || TrailFollow.active();
	}

	/**
	 * Trip controllers already handle strangers. This adds the same low-health stop to every job and
	 * pauses standalone Baritone work when an unknown player appears.
	 */
	private static void tickSafety(MinecraftClient client) {
		if (client == null || client.player == null || client.world == null) {
			lowHealthLatched = false;
			return;
		}
		boolean trip = onTrip();
		boolean working = active() || hasWork() || trip;
		int stopAt = NNConfig.INSTANCE.tripStopHealth;
		if (!working) {
			if (stopAt == 0 || client.player.getHealth() > stopAt + 2) lowHealthLatched = false;
			return;
		}
		if (stopAt > 0 && client.player.getHealth() <= stopAt && !lowHealthLatched) {
			lowHealthLatched = true;
			cancel();
			MineJob.stopped();
			SmartTravel.stop();
			HighwayRoam.stop("your health got low");
			TrailFollow.stop("your health got low");
			BaritoneBridge.run("stop");
			Alerts.warn(Text.literal("Stopped Baritone: your health is down to "
					+ (int) Math.ceil(client.player.getHealth() / 2) + " hearts.").formatted(net.minecraft.util.Formatting.RED),
					Alerts.Sound.LOW_HEALTH);
			return;
		}
		if (stopAt == 0 || client.player.getHealth() > stopAt + 2) lowHealthLatched = false;
		if (trip || BaritoneBridge.paused() || !NNConfig.INSTANCE.tripStopForStrangers || !working) return;
		for (PlayerEntity player : client.world.getPlayers()) {
			if (player == client.player) continue;
			Profile profile = NaughtyOrNiceClient.INSTANCE.ledger.get(player.getUuid());
			if (profile != null && (profile.verdict == Profile.Verdict.FRIEND || profile.verdict == Profile.Verdict.NICE)) continue;
			BaritoneBridge.run("pause");
			long now = System.currentTimeMillis();
			if (now - lastSafetyAlert >= SAFETY_REPEAT_MS) {
				lastSafetyAlert = now;
				Alerts.warn(Text.literal("Paused Baritone: " + player.getGameProfile().name() + " is "
						+ Alerts.blocks((int) player.distanceTo(client.player)) + " away. Open the Baritone tab to resume.")
						.formatted(net.minecraft.util.Formatting.RED), Alerts.Sound.STRANGER);
			}
			return;
		}
	}

	private static void save() {
		try {
			Files.createDirectories(FILE.getParent());
			Files.writeString(FILE, GSON.toJson(new SavedWithPlans(plans)));
		} catch (Exception e) {
			NaughtyOrNiceClient.LOGGER.error("Could not write {}", FILE, e);
		}
	}

	private static final class SavedWithPlans {
		List<Plan> plans;

		SavedWithPlans(List<Plan> plans) {
			this.plans = plans;
		}
	}
}