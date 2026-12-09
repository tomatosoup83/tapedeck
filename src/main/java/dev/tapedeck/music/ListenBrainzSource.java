package dev.tapedeck.music;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fallback source: the track a ListenBrainz user is listening to right now.
 *
 * <p>This is what makes Tapedeck useful away from the machine it runs on - music playing
 * on a phone, a tablet or another computer shows up on the Minecraft HUD.
 *
 * <p>Two endpoints, in order:
 *
 * <ol>
 *   <li>{@code GET /1/user/<name>/playing-now} - submitted by scrobblers that report the
 *       moment playback starts. When present this is exact, but submitting it is optional,
 *       so many clients never use it.</li>
 *   <li>{@code GET /1/user/<name>/listens?count=1} - the most recent finished listen.
 *       ListenBrainz timestamps that with the <em>start</em> of playback, so a listen whose
 *       wall-clock age is still within its own duration is treated as playing. This lags by
 *       one track for clients that only report completed listens.</li>
 * </ol>
 *
 * <p>ListenBrainz has no pause state and no play position, so this bridge infers both:
 * a track is "playing" or absent, and the position is measured from the listen timestamp
 * (or from the moment the track was first seen in {@code playing-now}).
 */
public final class ListenBrainzSource implements NowPlayingSource {

	private static final Logger LOG = LoggerFactory.getLogger("tapedeck/listenbrainz");

	private static final String API_ROOT = "https://api.listenbrainz.org/1/user/";
	private static final String USER_AGENT =
			"Tapedeck/0.1.0 ( Fabric client mod for Minecraft )";

	/** ListenBrainz asks every client to stay at or below one request per second. */
	private static final long MIN_POLL_MS = 1_000L;
	private static final int CONNECT_TIMEOUT_MS = 5_000;
	private static final int READ_TIMEOUT_MS = 8_000;
	private static final long BASE_BACKOFF_MS = 5_000L;
	private static final long MAX_BACKOFF_MS = 60_000L;
	private static final long MAX_RETRY_AFTER_MS = 60_000L;
	private static final long REPEAT_LOG_INTERVAL_MS = 30_000L;

	/** Grace for clock skew between this machine and ListenBrainz's timestamps. */
	private static final double STALE_SLACK_SECONDS = 60.0;

	/** Age at which a listen with no duration stops counting as current. */
	private static final double ASSUMED_DURATION_SECONDS = 600.0;

	private final long pollMillis;
	private final AtomicReference<NowPlayingInfo> current =
			new AtomicReference<>(NowPlayingInfo.unavailable(""));
	private final Object lifecycleLock = new Object();
	private final Object logLock = new Object();
	private final AtomicLong polls = new AtomicLong();

	private volatile String username;
	private volatile boolean running;
	private volatile Thread poller;
	private volatile String lastError = "";
	private volatile String lastLoggedMessage = "";
	private volatile long lastLoggedMillis;
	private volatile long retryAfterMillis;

	/** Anchors {@code playing-now} tracks, which carry no timestamp of their own. */
	private String anchorKey = "";
	private long anchorMillis;

	public ListenBrainzSource(long pollMillis, String username) {
		this.pollMillis = Math.max(MIN_POLL_MS, pollMillis);
		this.username = sanitize(username);
	}

	// ------------------------------------------------------------------- lifecycle

	@Override
	public void start() {
		synchronized (lifecycleLock) {
			if (running) {
				return;
			}
			running = true;
		}
		LOG.info("[tapedeck] ListenBrainz fallback starting (user {}, poll {} ms)",
				username.isBlank() ? "not set" : "'" + username + "'", pollMillis);
		poller = daemon("tapedeck-listenbrainz", this::pollLoop);
	}

	@Override
	public NowPlayingInfo snapshot() {
		return current.get();
	}

	@Override
	public List<String> diagnostics() {
		return List.of(
				"listenbrainz user: " + (username.isBlank() ? "(not set)" : username),
				"listenbrainz polls: " + polls.get(),
				"listenbrainz last error: " + (lastError.isEmpty() ? "none" : lastError));
	}

	@Override
	public void close() {
		running = false;
		Thread thread = poller;
		if (thread != null) {
			thread.interrupt();
		}
		LOG.info("[tapedeck] ListenBrainz fallback stopped");
	}

	// -------------------------------------------------------------------- settings

	/** The configured user, or an empty string when the fallback is off. */
	public String username() {
		return username;
	}

	/**
	 * Switches to another ListenBrainz user, or turns the fallback off when blank.
	 *
	 * <p>Drops the previous track immediately so the HUD cannot keep showing the old
	 * account's music while the first request for the new one is in flight.
	 */
	public void setUsername(String value) {
		String next = sanitize(value);
		if (next.equals(username)) {
			return;
		}
		username = next;
		anchorKey = "";
		anchorMillis = 0L;
		lastError = "";
		current.set(NowPlayingInfo.unavailable(""));
		LOG.info("[tapedeck] ListenBrainz user set to {}",
				next.isBlank() ? "(none)" : "'" + next + "'");
	}

	// ---------------------------------------------------------------------- polling

	private void pollLoop() {
		int failures = 0;
		while (running) {
			String user = username;
			if (user.isBlank()) {
				current.set(NowPlayingInfo.unavailable(""));
				sleep(pollMillis);
				continue;
			}
			retryAfterMillis = 0L;
			try {
				current.set(fetch(user));
				failures = 0;
				lastError = "";
			} catch (IOException | RuntimeException e) {
				failures++;
				lastError = message(e);
				current.set(NowPlayingInfo.error(lastError));
				reportOnce("ListenBrainz: " + lastError);
			}
			sleep(retryAfterMillis > 0L ? retryAfterMillis : pause(failures));
		}
	}

	/** One poll: {@code playing-now} first, then the most recent finished listen. */
	private NowPlayingInfo fetch(String user) throws IOException {
		long now = System.currentTimeMillis();

		Response playingNow = get(API_ROOT + user + "/playing-now");
		requireUser(playingNow, user);
		if (playingNow.status == 429) {
			retryAfterMillis = playingNow.retryAfterMillis;
			return current.get();
		}
		if (playingNow.status != 200) {
			throw new IOException("HTTP " + playingNow.status + " from playing-now");
		}
		RemoteListen live = parsePlayingNow(playingNow.body);
		if (live != null && !live.title().isEmpty()) {
			polls.incrementAndGet();
			return playing(live, now);
		}

		Response recent = get(API_ROOT + user + "/listens?count=1");
		requireUser(recent, user);
		if (recent.status == 429) {
			retryAfterMillis = recent.retryAfterMillis;
			return current.get();
		}
		if (recent.status != 200) {
			throw new IOException("HTTP " + recent.status + " from listens");
		}
		RemoteListen latest = parseLatestListen(recent.body);
		polls.incrementAndGet();
		if (latest == null || latest.title().isEmpty()) {
			return NowPlayingInfo.unavailable("");
		}
		return latestAsPlaying(latest, now);
	}

	private static void requireUser(Response response, String user) throws IOException {
		if (response.status == 404) {
			throw new IOException("ListenBrainz has no user named '" + user + "'");
		}
	}

	/** Turns a listen into the playing snapshot, deriving the position from its age. */
	private NowPlayingInfo playing(RemoteListen listen, long now) {
		double position;
		if (listen.listenedAtSeconds() > 0L) {
			position = now / 1000.0 - listen.listenedAtSeconds();
		} else {
			if (!listen.key().equals(anchorKey)) {
				anchorKey = listen.key();
				anchorMillis = now;
			}
			position = (now - anchorMillis) / 1000.0;
		}
		position = Math.max(0.0, position);
		double duration = listen.durationSeconds();
		if (duration > 0.0) {
			position = Math.min(position, duration);
		}
		return NowPlayingInfo.of(NowPlayingInfo.State.PLAYING, listen.title(), listen.artist(),
				listen.album(), position, duration);
	}

	/**
	 * A finished listen only counts as current while its age is still inside the track's
	 * own length. Beyond that the user has stopped, and showing the track would be a lie.
	 */
	private NowPlayingInfo latestAsPlaying(RemoteListen listen, long now) {
		double age = now / 1000.0 - listen.listenedAtSeconds();
		if (listen.listenedAtSeconds() <= 0L) {
			return NowPlayingInfo.STOPPED;
		}
		if (age < 0.0) {
			age = 0.0;
		}
		double window = listen.durationSeconds() > 0.0
				? listen.durationSeconds() + STALE_SLACK_SECONDS
				: ASSUMED_DURATION_SECONDS;
		if (age > window) {
			return NowPlayingInfo.STOPPED;
		}
		return playing(listen, now);
	}

	// ------------------------------------------------------------------- transport

	private Response get(String url) throws IOException {
		HttpURLConnection connection =
				(HttpURLConnection) URI.create(url).toURL().openConnection();
		try {
			connection.setRequestMethod("GET");
			connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
			connection.setReadTimeout(READ_TIMEOUT_MS);
			connection.setRequestProperty("User-Agent", USER_AGENT);
			connection.setRequestProperty("Accept", "application/json");
			int status = connection.getResponseCode();
			InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
			String body = stream == null
					? ""
					: new String(stream.readAllBytes(), StandardCharsets.UTF_8);
			long retry = status == 429 ? retryAfter(connection) : 0L;
			return new Response(status, body, retry);
		} finally {
			connection.disconnect();
		}
	}

	/** Prefers {@code Reset-In} over {@code Reset}, which needs a correct local clock. */
	private static long retryAfter(HttpURLConnection connection) {
		long millis = seconds(connection.getHeaderField("X-RateLimit-Reset-In"));
		if (millis <= 0L) {
			long reset = seconds(connection.getHeaderField("X-RateLimit-Reset"));
			if (reset > 0L) {
				millis = reset * 1_000L - System.currentTimeMillis();
			}
		}
		if (millis <= 0L) {
			millis = BASE_BACKOFF_MS;
		}
		return Math.min(MAX_RETRY_AFTER_MS, millis);
	}

	private static long seconds(String header) {
		if (header == null || header.isBlank()) {
			return 0L;
		}
		try {
			return Math.max(0L, (long) (Double.parseDouble(header.trim()) * 1_000.0));
		} catch (NumberFormatException e) {
			return 0L;
		}
	}

	// --------------------------------------------------------------------- parsing

	/**
	 * One listen as ListenBrainz reports it.
	 *
	 * @param listenedAtSeconds start of playback in epoch seconds, or {@code 0} when the
	 *                          endpoint does not report it ({@code playing-now})
	 */
	record RemoteListen(String title, String artist, String album, double durationSeconds,
	                    long listenedAtSeconds) {

		/** Stable for as long as this playback lasts, and never includes the position. */
		String key() {
			String base = title + '\u001f' + artist + '\u001f' + album;
			return listenedAtSeconds > 0L ? base + '\u001f' + listenedAtSeconds : base;
		}
	}

	/** The track in {@code playing-now}, or {@code null} when nothing is being played. */
	static RemoteListen parsePlayingNow(String json) {
		return firstListen(json);
	}

	/** The most recent finished listen, or {@code null} when the user has none. */
	static RemoteListen parseLatestListen(String json) {
		return firstListen(json);
	}

	private static RemoteListen firstListen(String json) {
		List<Object> listens = Json.list(Json.path(Json.parse(json), "payload", "listens"));
		if (listens.isEmpty()) {
			return null;
		}
		Object node = listens.get(0);
		Map<String, Object> metadata = Json.map(Json.path(node, "track_metadata"));
		if (metadata.isEmpty()) {
			return null;
		}
		String title = Json.asString(metadata.get("track_name"), "").trim();
		if (title.isEmpty()) {
			title = Json.asString(Json.path(metadata, "mbid_mapping", "recording_name"), "").trim();
		}
		String artist = Json.asString(metadata.get("artist_name"), "").trim();
		if (artist.isEmpty()) {
			artist = creditedArtists(Json.path(metadata, "mbid_mapping", "artists"));
		}
		String album = Json.asString(metadata.get("release_name"), "").trim();

		double duration = Json.asLong(Json.path(metadata, "additional_info", "duration_ms"), 0L) / 1000.0;
		if (duration <= 0.0) {
			duration = Json.asLong(Json.path(metadata, "additional_info", "duration"), 0L);
		}
		long listenedAt = Json.asLong(Json.path(node, "listened_at"), 0L);
		return new RemoteListen(title, artist, album, duration, listenedAt);
	}

	/** Rebuilds "A feat. B" from the resolved artist credit, keeping its join phrases. */
	private static String creditedArtists(Object value) {
		StringBuilder joined = new StringBuilder();
		for (Object item : Json.list(value)) {
			Map<String, Object> artist = Json.map(item);
			String name = Json.asString(artist.get("artist_credit_name"), "").trim();
			if (name.isEmpty()) {
				continue;
			}
			joined.append(name).append(Json.asString(artist.get("join_phrase"), ""));
		}
		return joined.toString().trim();
	}

	// ------------------------------------------------------------------- utilities

	/**
	 * Keeps only characters ListenBrainz actually allows in a user name. This also makes
	 * the value safe to drop into an HTTP path and into {@code tapedeck.properties}.
	 */
	public static String sanitize(String value) {
		if (value == null) {
			return "";
		}
		return value.trim().replaceAll("[^A-Za-z0-9_.-]", "");
	}

	private long pause(int failures) {
		if (failures <= 0) {
			return pollMillis;
		}
		long backoff = BASE_BACKOFF_MS << Math.min(failures - 1, 4);
		return Math.min(MAX_BACKOFF_MS, Math.max(pollMillis, backoff));
	}

	private void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			running = false;
		}
	}

	private Thread daemon(String name, Runnable body) {
		Thread thread = new Thread(body, name);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private static String message(Throwable error) {
		String message = error.getMessage();
		return message == null || message.isBlank() ? error.toString() : message;
	}

	/** Logs at most once per distinct message per interval, so failures cannot flood. */
	private void reportOnce(String message) {
		long now = System.currentTimeMillis();
		synchronized (logLock) {
			if (message.equals(lastLoggedMessage) && now - lastLoggedMillis < REPEAT_LOG_INTERVAL_MS) {
				return;
			}
			lastLoggedMessage = message;
			lastLoggedMillis = now;
		}
		LOG.warn("[tapedeck] {}", message);
	}

	private record Response(int status, String body, long retryAfterMillis) {
	}
}
