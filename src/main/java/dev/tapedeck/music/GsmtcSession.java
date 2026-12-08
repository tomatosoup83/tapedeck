package dev.tapedeck.music;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One Windows GSMTC ({@code GlobalSystemMediaTransportControlsSession}) snapshot.
 *
 * <p>Unlike MPRIS, many Windows media players (notably Spotify and UWP apps) do not update
 * {@code TimelineProperties.Position} continuously while playing — they publish a position
 * once on track start, seek, or play/pause alongside {@code LastUpdatedTime}. Callers
 * therefore compute the live playhead via {@link #effectivePositionSeconds(long)}.
 */
public record GsmtcSession(
		String appId,
		boolean isCurrent,
		PlaybackState playbackState,
		boolean changing,
		String title,
		String artist,
		String album,
		long startTimeMs,
		long endTimeMs,
		long positionMs,
		long lastUpdatedMs,
		double playbackRate) implements MediaPlayer {

	/** ASCII Unit Separator: cannot occur in a title, so track keys never collide. */
	private static final char KEY_SEPARATOR = '\u001f';

	/** Parsed result of one NDJSON line from the PowerShell GSMTC helper. */
	public record PollFrame(Type type, long nowEpochMs, List<GsmtcSession> sessions, String message) {

		public enum Type {
			SESSIONS,
			UNAVAILABLE,
			ERROR
		}
	}

	/**
	 * Parses one NDJSON line emitted by the Windows GSMTC helper script.
	 *
	 * @throws Json.JsonException when the line is not valid JSON
	 */
	public static PollFrame parseFrame(String json) {
		return parseFrame(json, System.currentTimeMillis());
	}

	/** Overload taking an explicit fallback clock for deterministic testing. */
	static PollFrame parseFrame(String json, long fallbackNowMs) {
		Map<String, Object> root = Json.asMap(Json.parse(json));
		if (root == null) {
			return new PollFrame(PollFrame.Type.ERROR, fallbackNowMs, List.of(), "non-object frame");
		}
		String type = Json.asString(root.get("type"), "").toLowerCase(Locale.ROOT);
		long nowMs = Json.asLong(root.get("nowMs"), fallbackNowMs);
		if (nowMs <= 0L) {
			nowMs = fallbackNowMs;
		}
		return switch (type) {
			case "sessions" -> new PollFrame(PollFrame.Type.SESSIONS, nowMs,
					parseSessions(Json.list(root.get("sessions"))), "");
			case "unavailable" -> new PollFrame(PollFrame.Type.UNAVAILABLE, nowMs, List.of(),
					Json.asString(root.get("message"), "Windows media sessions unavailable"));
			case "error" -> new PollFrame(PollFrame.Type.ERROR, nowMs, List.of(),
					Json.asString(root.get("message"), "unknown GSMTC error"));
			default -> new PollFrame(PollFrame.Type.ERROR, nowMs, List.of(),
					"unknown frame type: " + type);
		};
	}

	private static List<GsmtcSession> parseSessions(List<Object> rawSessions) {
		List<GsmtcSession> out = new ArrayList<>(rawSessions.size());
		for (Object item : rawSessions) {
			Map<String, Object> map = Json.asMap(item);
			if (map == null) {
				continue;
			}
			String appId = Json.asString(map.get("appId"), "").trim();
			if (appId.isEmpty()) {
				continue;
			}
			String rawStatus = Json.asString(map.get("status"), "Stopped").trim();
			boolean isChanging = rawStatus.equalsIgnoreCase("Changing");
			PlaybackState state = parseState(rawStatus);

			String title = Json.asString(map.get("title"), "").trim();
			String artist = Json.asString(map.get("artist"), "").trim();
			if (artist.isEmpty()) {
				artist = Json.asString(map.get("albumArtist"), "").trim();
			}
			String album = Json.asString(map.get("album"), "").trim();

			long startMs = Math.max(0L, Json.asLong(map.get("startMs"), 0L));
			long endMs = Math.max(0L, Json.asLong(map.get("endMs"), 0L));
			long posMs = Math.max(0L, Json.asLong(map.get("posMs"), 0L));
			long updatedMs = Json.asLong(map.get("updatedMs"), 0L);
			if (updatedMs < 0L) {
				updatedMs = 0L;
			}
			double rate = Json.asDouble(map.get("rate"), 1.0);
			if (!Double.isFinite(rate) || rate <= 0.0) {
				rate = 1.0;
			}

			out.add(new GsmtcSession(
					appId,
					Json.asBoolean(map.get("isCurrent"), false),
					state,
					isChanging,
					title,
					artist,
					album,
					startMs,
					endMs,
					posMs,
					updatedMs,
					rate));
		}
		return out;
	}

	private static PlaybackState parseState(String status) {
		return switch (status.toLowerCase(Locale.ROOT)) {
			case "playing" -> PlaybackState.PLAYING;
			case "paused" -> PlaybackState.PAUSED;
			default -> PlaybackState.STOPPED;
		};
	}

	@Override
	public String id() {
		return appId;
	}

	@Override
	public boolean hasTitle() {
		return !title.isEmpty();
	}

	@Override
	public boolean isPreferred() {
		return isCurrent;
	}

	public long durationMs() {
		return Math.max(0L, endTimeMs - startTimeMs);
	}

	public double durationSeconds() {
		return durationMs() / 1000.0;
	}

	/**
	 * Play position in seconds at {@code nowEpochMs}, extrapolating forward from
	 * {@link #lastUpdatedMs()} while playing when the session exposes a valid timeline.
	 */
	public double effectivePositionSeconds(long nowEpochMs) {
		long duration = durationMs();
		double baseSec = Math.max(0.0, (positionMs - startTimeMs) / 1000.0);
		boolean hasTimeline = duration > 0L || positionMs > startTimeMs;

		double position = baseSec;
		if (playbackState == PlaybackState.PLAYING && lastUpdatedMs > 0L && hasTimeline) {
			double deltaSec = Math.max(0.0, (nowEpochMs - lastUpdatedMs) / 1000.0);
			double rate = (Double.isFinite(playbackRate) && playbackRate > 0.0) ? playbackRate : 1.0;
			position = baseSec + deltaSec * rate;
		}
		return duration > 0L ? Math.min(position, duration / 1000.0) : position;
	}

	/** Stable track identity independent of the play position, used to reset the HUD fade. */
	public String trackKey() {
		return appId + KEY_SEPARATOR + title + KEY_SEPARATOR + artist
				+ KEY_SEPARATOR + album + KEY_SEPARATOR + durationMs();
	}

	/** Converts this session to the portable snapshot consumed by the HUD. */
	public NowPlayingInfo toNowPlayingInfo(long nowEpochMs) {
		if (playbackState == PlaybackState.STOPPED || !hasTitle()) {
			return NowPlayingInfo.STOPPED;
		}
		NowPlayingInfo.State state = playbackState == PlaybackState.PLAYING
				? NowPlayingInfo.State.PLAYING
				: NowPlayingInfo.State.PAUSED;
		return NowPlayingInfo.of(state, title, artist, album,
				effectivePositionSeconds(nowEpochMs), durationSeconds(), trackKey());
	}

	/** Short description for diagnostics, e.g. {@code Spotify.exe: PLAYING "Song"}. */
	public String describe() {
		return appId + (isCurrent ? "*" : "") + ": " + (changing ? "CHANGING" : playbackState)
				+ (title.isEmpty() ? "" : " \"" + title + "\"");
	}
}
