package dev.tapedeck.music;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Settings for Tapedeck, read from {@code config/tapedeck.properties}.
 *
 * <p>Linux (MPRIS) and Windows (GSMTC) can expose several media players at once, so
 * {@code priority} and {@code ignore} control which player wins. Everything else has a
 * sane default and the file is created on first launch purely so the options are
 * discoverable.
 */
public final class TapedeckConfig {

	public enum Mode {
		/** Use the signal monitor, falling back to polling if the sandbox forbids it. */
		AUTO,
		/** Only use {@code busctl monitor}; fail loudly if it is unavailable. */
		MONITOR,
		/** Never monitor; re-read properties on a timer (the macOS strategy). */
		POLL
	}

	private static final Logger LOG = LoggerFactory.getLogger("tapedeck/config");

	private static final long MIN_POLL_MS = 250L;
	private static final long MIN_RESYNC_MS = 1_000L;
	private static final long DEFAULT_POLL_MS = 1_000L;
	private static final long DEFAULT_RESYNC_MS = 5_000L;

	/** HUD size bounds, as a percentage of the default layout. */
	public static final int MIN_HUD_SIZE = 50;
	public static final int MAX_HUD_SIZE = 200;
	public static final int DEFAULT_HUD_SIZE = 100;
	public static final HudPosition DEFAULT_HUD_POSITION = HudPosition.TOP_LEFT;

	/** Match the single line each writer rewrites, so surrounding comments survive. */
	private static final Pattern HUD_SIZE_LINE = linePattern("hud-size");
	private static final Pattern HUD_HIDDEN_LINE = linePattern("hud-hidden");
	private static final Pattern HUD_POSITION_LINE = linePattern("hud-position");
	private static final Pattern LISTENBRAINZ_USER_LINE = linePattern("listenbrainz-user");

	private static Pattern linePattern(String key) {
		return Pattern.compile("(?m)^[ \\t]*" + Pattern.quote(key) + "[ \\t]*=.*$");
	}

	private static final String DEFAULT_FILE = """
			# Tapedeck settings.
			#
			# Several players can be active at once on Linux (MPRIS) and Windows (SMTC), so
			# Tapedeck picks one: state first (Playing > Paused > Stopped), then this priority
			# order, then the player ID alphabetically. The choice is sticky while tied.
			#
			# Entries are case-insensitive substrings of the player ID: on Linux the D-Bus name
			# (e.g. "firefox" matches org.mpris.MediaPlayer2.firefox.instance_1_135); on Windows
			# the app ID (e.g. "spotify", "chrome", "applemusic").
			#
			# priority = firefox, vlc, spotify
			priority =

			# Player IDs never to mirror. Handy on Linux for KDE Connect or
			# plasma-browser-integration, or on Windows for a noisy background player.
			# ignore = kdeconnect, plasma-browser-integration
			ignore =

			# Poll interval (ms): used on macOS, Windows, and on Linux when signal monitoring
			# is unavailable.
			poll-ms = 1000

			# Linux MPRIS: how often to correct the interpolated play position while playing (ms).
			resync-ms = 5000

			# Linux MPRIS: auto (signals + poll fallback), monitor (signals only), poll (timer).
			mode = auto

			# HUD size, as a percentage of the default layout (50-200). Also settable in
			# game with /tapedeck size <percent>, which updates this line.
			hud-size = 100

			# Start with the panel hidden. Toggled in game with /tapedeck toggle or the
			# "Toggle HUD" key (Options -> Controls -> Tapedeck).
			hud-hidden = false

			# HUD corner: top-left, top-right, bottom-left, or bottom-right. Also settable
			# with /tapedeck position <corner> or the Tapedeck config screen.
			hud-position = top-left

			# Fallback source. Put your ListenBrainz user name here (the one in
			# listenbrainz.org/user/<name>) and Tapedeck shows what that account is
			# listening to whenever no local player is reporting a track. Handy for music
			# playing on a phone or another computer. Leave blank to turn the fallback off.
			# Also settable in the Tapedeck config screen.
			listenbrainz-user =
			""";

	private final List<String> priority;
	private final List<Pattern> ignore;
	private final long pollMillis;
	private final long resyncMillis;
	private final Mode mode;
	private final int hudSize;
	private final boolean hudHidden;
	private final HudPosition hudPosition;
	private final String listenBrainzUser;

	private TapedeckConfig(List<String> priority, List<Pattern> ignore,
	                       long pollMillis, long resyncMillis, Mode mode, int hudSize,
	                       boolean hudHidden, HudPosition hudPosition, String listenBrainzUser) {
		this.priority = List.copyOf(priority);
		this.ignore = List.copyOf(ignore);
		this.pollMillis = pollMillis;
		this.resyncMillis = resyncMillis;
		this.mode = mode;
		this.hudSize = hudSize;
		this.hudHidden = hudHidden;
		this.hudPosition = hudPosition;
		this.listenBrainzUser = listenBrainzUser;
	}

	public static TapedeckConfig defaults() {
		return new TapedeckConfig(List.of(), List.of(), DEFAULT_POLL_MS, DEFAULT_RESYNC_MS,
				Mode.AUTO, DEFAULT_HUD_SIZE, false, DEFAULT_HUD_POSITION, "");
	}

	/** Reads {@code file}, creating it with commented defaults when it does not exist. */
	public static TapedeckConfig load(Path file) {
		if (file == null) {
			return defaults();
		}
		try {
			if (Files.notExists(file)) {
				Path parent = file.toAbsolutePath().getParent();
				if (parent != null) {
					Files.createDirectories(parent);
				}
				Files.writeString(file, DEFAULT_FILE, StandardCharsets.UTF_8);
				LOG.info("[tapedeck] wrote default settings to {}", file);
				return defaults();
			}
			Properties properties = new Properties();
			try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				properties.load(reader);
			}
			return parse(properties);
		} catch (IOException e) {
			LOG.warn("[tapedeck] could not read {}; using defaults", file, e);
			return defaults();
		}
	}

	/** Package-private so the settings can be tested without touching the filesystem. */
	static TapedeckConfig parse(Properties properties) {
		List<String> priority = splitList(properties.getProperty("priority", ""));
		List<Pattern> ignore = new ArrayList<>();
		for (String entry : splitList(properties.getProperty("ignore", ""))) {
			ignore.add(compile(entry));
		}
		long poll = clamp(parseLong(properties.getProperty("poll-ms"), DEFAULT_POLL_MS), MIN_POLL_MS);
		long resync = clamp(parseLong(properties.getProperty("resync-ms"), DEFAULT_RESYNC_MS), MIN_RESYNC_MS);
		Mode mode = parseMode(properties.getProperty("mode", "auto"));
		int hudSize = clampHudSize((int) parseLong(properties.getProperty("hud-size"), DEFAULT_HUD_SIZE));
		boolean hudHidden = parseBoolean(properties.getProperty("hud-hidden"), false);
		HudPosition hudPosition = parsePosition(properties.getProperty("hud-position"), DEFAULT_HUD_POSITION);
		String listenBrainzUser = ListenBrainzSource.sanitize(
				properties.getProperty("listenbrainz-user", ""));
		return new TapedeckConfig(priority, ignore, poll, resync, mode, hudSize, hudHidden,
				hudPosition, listenBrainzUser);
	}

	private static List<String> splitList(String value) {
		List<String> out = new ArrayList<>();
		for (String part : value.split(",")) {
			String trimmed = part.trim().toLowerCase(Locale.ROOT);
			if (!trimmed.isEmpty()) {
				out.add(trimmed);
			}
		}
		return out;
	}

	private static Pattern compile(String entry) {
		try {
			return Pattern.compile(entry, Pattern.CASE_INSENSITIVE);
		} catch (PatternSyntaxException e) {
			// Not a regex: treat it as a literal substring so a stray "." cannot break config.
			return Pattern.compile(Pattern.quote(entry), Pattern.CASE_INSENSITIVE);
		}
	}

	private static long parseLong(String value, long fallback) {
		if (value == null || value.isBlank()) {
			return fallback;
		}
		try {
			return Long.parseLong(value.trim());
		} catch (NumberFormatException e) {
			LOG.warn("[tapedeck] '{}' is not a number; using {}", value.trim(), fallback);
			return fallback;
		}
	}

	private static boolean parseBoolean(String value, boolean fallback) {
		if (value == null || value.isBlank()) {
			return fallback;
		}
		String trimmed = value.trim();
		if (trimmed.equalsIgnoreCase("true")) {
			return true;
		}
		if (trimmed.equalsIgnoreCase("false")) {
			return false;
		}
		LOG.warn("[tapedeck] '{}' is not true/false; using {}", trimmed, fallback);
		return fallback;
	}

	private static long clamp(long value, long minimum) {
		return Math.max(minimum, value);
	}

	private static Mode parseMode(String value) {
		return switch (value.trim().toLowerCase(Locale.ROOT)) {
			case "monitor" -> Mode.MONITOR;
			case "poll" -> Mode.POLL;
			default -> Mode.AUTO;
		};
	}

	private static HudPosition parsePosition(String value, HudPosition fallback) {
		if (value == null || value.isBlank()) {
			return fallback;
		}
		HudPosition parsed = HudPosition.parse(value);
		if (parsed != null) {
			return parsed;
		}
		LOG.warn("[tapedeck] '{}' is not a valid hud-position; using {}",
				value.trim(), fallback.configKey());
		return fallback;
	}

	/** True when the bus name matches any ignore entry. */
	public boolean isIgnored(String busName) {
		for (Pattern pattern : ignore) {
			if (pattern.matcher(busName).find()) {
				return true;
			}
		}
		return false;
	}

	/** Position in the priority list, or {@code -1} when the name is not listed. */
	public int priorityIndex(String busName) {
		String lower = busName.toLowerCase(Locale.ROOT);
		for (int i = 0; i < priority.size(); i++) {
			if (lower.contains(priority.get(i))) {
				return i;
			}
		}
		return -1;
	}

	public List<String> priority() {
		return priority;
	}

	public long pollMillis() {
		return pollMillis;
	}

	public long resyncMillis() {
		return resyncMillis;
	}

	public Mode mode() {
		return mode;
	}

	public int hudSize() {
		return hudSize;
	}

	public boolean hudHidden() {
		return hudHidden;
	}

	public HudPosition hudPosition() {
		return hudPosition;
	}

	/** ListenBrainz user name for the fallback source, or an empty string when it is off. */
	public String listenBrainzUser() {
		return listenBrainzUser;
	}

	/** Keeps a hand-edited config from asking for an unusable panel size. */
	public static int clampHudSize(int percent) {
		return Math.min(MAX_HUD_SIZE, Math.max(MIN_HUD_SIZE, percent));
	}

	/**
	 * Persists a new HUD size by rewriting only the {@code hud-size} line, so comments,
	 * {@code priority} and {@code ignore} survive a {@code /tapedeck size} change.
	 *
	 * @return true when the file was written; failures are logged and ignored, because a
	 *         read-only config directory must not break the command in game
	 */
	/** Rewrites only the {@code hud-size} line, keeping comments and other settings. */
	public static boolean writeHudSize(Path file, int percent) {
		return writeSetting(file, HUD_SIZE_LINE, "hud-size", Integer.toString(clampHudSize(percent)));
	}

	/** Rewrites only the {@code hud-hidden} line, keeping comments and other settings. */
	public static boolean writeHudHidden(Path file, boolean hidden) {
		return writeSetting(file, HUD_HIDDEN_LINE, "hud-hidden", Boolean.toString(hidden));
	}

	/** Rewrites only the {@code hud-position} line, keeping comments and other settings. */
	public static boolean writeHudPosition(Path file, HudPosition position) {
		HudPosition applied = position == null ? DEFAULT_HUD_POSITION : position;
		return writeSetting(file, HUD_POSITION_LINE, "hud-position", applied.configKey());
	}

	/** Rewrites only the {@code listenbrainz-user} line, keeping comments and other settings. */
	public static boolean writeListenBrainzUser(Path file, String user) {
		return writeSetting(file, LISTENBRAINZ_USER_LINE, "listenbrainz-user",
				ListenBrainzSource.sanitize(user));
	}

	private static boolean writeSetting(Path file, Pattern line, String key, String value) {
		if (file == null) {
			return false;
		}
		String replacement = key + " = " + value;
		try {
			String content = Files.exists(file)
					? Files.readString(file, StandardCharsets.UTF_8)
					: "";
			String updated;
			Matcher matcher = line.matcher(content);
			if (matcher.find()) {
				updated = matcher.replaceAll(Matcher.quoteReplacement(replacement));
			} else if (content.isEmpty()) {
				updated = replacement + System.lineSeparator();
			} else {
				String separator = content.endsWith("\n") ? "" : System.lineSeparator();
				updated = content + separator + replacement + System.lineSeparator();
			}

			Path parent = file.toAbsolutePath().getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path temp = file.resolveSibling(file.getFileName() + ".tmp");
			Files.writeString(temp, updated, StandardCharsets.UTF_8);
			try {
				Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
			}
			return true;
		} catch (IOException e) {
			LOG.warn("[tapedeck] could not save {} to {}", key, file, e);
			return false;
		}
	}
}
