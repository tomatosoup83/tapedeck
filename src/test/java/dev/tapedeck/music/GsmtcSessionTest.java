package dev.tapedeck.music;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parser and timeline-extrapolation tests using payload shapes captured from Windows GSMTC
 * via PowerShell 5.1 {@code ConvertTo-Json -Compress}.
 */
class GsmtcSessionTest {

	/** Verbatim payload shape captured from Chrome playing via Windows GSMTC. */
	private static final String CHROME_PLAYING = """
			{"type":"sessions","nowMs":1796617453373,"sessions":[{\
			"appId":"chrome.exe","isCurrent":true,"status":"Playing",\
			"title":"From the Start","artist":"Laufey",\
			"album":"Bewitched: The Goddess Edition","albumArtist":"",\
			"startMs":0,"endMs":169573,"posMs":10646,\
			"updatedMs":1796617451105,"rate":1}]}""";

	private static final String CIDER_PAUSED_NO_TIMELINE = """
			{"type":"sessions","nowMs":1796617453373,"sessions":[{\
			"appId":"Cider.exe","isCurrent":false,"status":"Paused",\
			"title":"Cider Audio Session","artist":"Cider",\
			"album":"","albumArtist":"",\
			"startMs":0,"endMs":0,"posMs":0,"updatedMs":0,"rate":1}]}""";

	@Test
	void parsesCapturedChromeSessionAndExtrapolatesTimeline() {
		GsmtcSession.PollFrame frame = GsmtcSession.parseFrame(CHROME_PLAYING);

		assertEquals(GsmtcSession.PollFrame.Type.SESSIONS, frame.type());
		assertEquals(1796617453373L, frame.nowEpochMs());
		assertEquals(1, frame.sessions().size());

		GsmtcSession session = frame.sessions().get(0);
		assertEquals("chrome.exe", session.appId());
		assertTrue(session.isCurrent());
		assertTrue(session.isPreferred());
		assertEquals(MediaPlayer.PlaybackState.PLAYING, session.playbackState());
		assertFalse(session.changing());
		assertEquals("From the Start", session.title());
		assertEquals("Laufey", session.artist());
		assertEquals("Bewitched: The Goddess Edition", session.album());
		assertEquals(169.573, session.durationSeconds(), 0.001);
		// 10.646s + (1796617453373 - 1796617451105) / 1000.0 = 12.914s
		assertEquals(12.914, session.effectivePositionSeconds(frame.nowEpochMs()), 0.001);

		NowPlayingInfo info = session.toNowPlayingInfo(frame.nowEpochMs());
		assertEquals(NowPlayingInfo.State.PLAYING, info.state());
		assertEquals("From the Start", info.title());
		assertEquals("Laufey", info.artist());
		assertEquals(12.914, info.position(), 0.001);
		assertEquals(169.573, info.duration(), 0.001);
	}

	@Test
	void extrapolatesFromStaleLastUpdatedTimeLikeSpotify() {
		// Spotify commonly reports Position=0 with LastUpdatedTime at track start.
		long trackStart = 1_700_000_000_000L;
		long now = trackStart + 30_000L;
		String json = """
				{"type":"sessions","nowMs":%d,"sessions":[{\
				"appId":"Spotify.exe","isCurrent":true,"status":"Playing",\
				"title":"Song","artist":"Artist","album":"Album","albumArtist":"",\
				"startMs":0,"endMs":180000,"posMs":0,"updatedMs":%d,"rate":1.0}]}"""
				.formatted(now, trackStart);

		GsmtcSession session = GsmtcSession.parseFrame(json).sessions().get(0);
		assertEquals(30.0, session.effectivePositionSeconds(now), 0.001);
	}

	@Test
	void respectsPlaybackRateAndClampsToDuration() {
		long updated = 1_700_000_000_000L;
		GsmtcSession fast = new GsmtcSession("chrome.exe", true, MediaPlayer.PlaybackState.PLAYING,
				false, "Podcast", "Host", "", 0L, 100_000L, 10_000L, updated, 1.5);

		// 10s + 20s * 1.5 = 40s
		assertEquals(40.0, fast.effectivePositionSeconds(updated + 20_000L), 0.001);
		// Clamped at duration (100s) even if wall clock is way ahead.
		assertEquals(100.0, fast.effectivePositionSeconds(updated + 200_000L), 0.001);
	}

	@Test
	void pausedSessionDoesNotExtrapolate() {
		long updated = 1_700_000_000_000L;
		GsmtcSession paused = new GsmtcSession("Spotify.exe", true, MediaPlayer.PlaybackState.PAUSED,
				false, "Song", "Artist", "", 0L, 180_000L, 45_000L, updated, 1.0);

		assertEquals(45.0, paused.effectivePositionSeconds(updated + 60_000L), 0.001);
	}

	@Test
	void unsetLastUpdatedTimeDoesNotExtrapolate() {
		GsmtcSession.PollFrame frame = GsmtcSession.parseFrame(CIDER_PAUSED_NO_TIMELINE);
		GsmtcSession cider = frame.sessions().get(0);

		assertEquals(MediaPlayer.PlaybackState.PAUSED, cider.playbackState());
		assertEquals(0.0, cider.durationSeconds(), 0.001);
		assertEquals(0.0, cider.effectivePositionSeconds(frame.nowEpochMs()), 0.001);

		// Even if Playing, updatedMs=0 (Windows 1601 epoch) must not extrapolate.
		GsmtcSession playingNoTimestamp = new GsmtcSession("Cider.exe", true,
				MediaPlayer.PlaybackState.PLAYING, false, "Song", "Artist", "",
				0L, 180_000L, 12_000L, 0L, 1.0);
		assertEquals(12.0, playingNoTimestamp.effectivePositionSeconds(frame.nowEpochMs()), 0.001);
	}

	@Test
	void timelineLessRadioStreamDoesNotFabricateElapsedTime() {
		long updated = 1_700_000_000_000L;
		GsmtcSession radio = new GsmtcSession("chrome.exe", true, MediaPlayer.PlaybackState.PLAYING,
				false, "Live Radio", "Station", "", 0L, 0L, 0L, updated, 1.0);

		assertEquals(0.0, radio.durationSeconds(), 0.001);
		assertEquals(0.0, radio.effectivePositionSeconds(updated + 45_000L), 0.001);
	}

	@Test
	void adjustsForNonZeroStartTime() {
		long updated = 1_700_000_000_000L;
		GsmtcSession segmented = new GsmtcSession("msedge.exe", true,
				MediaPlayer.PlaybackState.PLAYING, false, "Stream", "Artist", "",
				10_000L, 130_000L, 25_000L, updated, 1.0);

		assertEquals(120.0, segmented.durationSeconds(), 0.001);
		// (25s - 10s) + 5s = 20s
		assertEquals(20.0, segmented.effectivePositionSeconds(updated + 5_000L), 0.001);
	}

	@Test
	void fallsBackToAlbumArtistAndDecodesUnicodeEscapes() {
		// PowerShell ConvertTo-Json escapes '&' as \u0026.
		String json = """
				{"type":"sessions","nowMs":1700000000000,"sessions":[{\
				"appId":"AppleInc.AppleMusicWin_nzyj5cx40ttqa!App","isCurrent":true,"status":"Playing",\
				"title":"\\u591c\\u306b\\u99c6\\u3051\\u308b","artist":"",\
				"album":"THE BOOK","albumArtist":"YOASOBI \\u0026 Friends",\
				"startMs":0,"endMs":261000,"posMs":5000,"updatedMs":1700000000000,"rate":1}]}""";

		GsmtcSession session = GsmtcSession.parseFrame(json).sessions().get(0);
		assertEquals("\u591c\u306b\u99c6\u3051\u308b", session.title());
		assertEquals("YOASOBI & Friends", session.artist());
	}

	@Test
	void changingStatusIsFlaggedAsTransient() {
		String json = """
				{"type":"sessions","nowMs":1700000000000,"sessions":[{\
				"appId":"Spotify.exe","isCurrent":true,"status":"Changing",\
				"title":"Next Track","artist":"Artist","album":"","albumArtist":"",\
				"startMs":0,"endMs":0,"posMs":0,"updatedMs":0,"rate":1}]}""";

		GsmtcSession session = GsmtcSession.parseFrame(json).sessions().get(0);
		assertTrue(session.changing());
		assertEquals(MediaPlayer.PlaybackState.STOPPED, session.playbackState());
		assertEquals(NowPlayingInfo.State.STOPPED, session.toNowPlayingInfo(1700000000000L).state());
	}

	@Test
	void trackKeyIgnoresPositionAndChangesWithTrack() {
		GsmtcSession first = new GsmtcSession("Spotify.exe", true, MediaPlayer.PlaybackState.PLAYING,
				false, "Song A", "Artist", "Album", 0L, 180_000L, 10_000L, 1_000L, 1.0);
		GsmtcSession later = new GsmtcSession("Spotify.exe", true, MediaPlayer.PlaybackState.PLAYING,
				false, "Song A", "Artist", "Album", 0L, 180_000L, 95_000L, 86_000L, 1.0);
		GsmtcSession nextTrack = new GsmtcSession("Spotify.exe", true, MediaPlayer.PlaybackState.PLAYING,
				false, "Song B", "Artist", "Album", 0L, 180_000L, 0L, 90_000L, 1.0);

		assertEquals(first.trackKey(), later.trackKey());
		assertNotEquals(first.trackKey(), nextTrack.trackKey());
	}

	@Test
	void parsesEmptyUnavailableAndErrorFrames() {
		GsmtcSession.PollFrame empty = GsmtcSession.parseFrame(
				"{\"type\":\"sessions\",\"nowMs\":1700000000000,\"sessions\":[]}");
		assertEquals(GsmtcSession.PollFrame.Type.SESSIONS, empty.type());
		assertTrue(empty.sessions().isEmpty());

		GsmtcSession.PollFrame unavailable = GsmtcSession.parseFrame(
				"{\"type\":\"unavailable\",\"message\":\"Media Feature Pack missing\"}");
		assertEquals(GsmtcSession.PollFrame.Type.UNAVAILABLE, unavailable.type());
		assertEquals("Media Feature Pack missing", unavailable.message());

		GsmtcSession.PollFrame error = GsmtcSession.parseFrame(
				"{\"type\":\"error\",\"message\":\"COM disconnected\"}");
		assertEquals(GsmtcSession.PollFrame.Type.ERROR, error.type());
		assertEquals("COM disconnected", error.message());

		assertThrows(Json.JsonException.class, () -> GsmtcSession.parseFrame("{broken"));
	}

	@Test
	void buildsAndEncodesPowerShellCommand() {
		String script = GsmtcSource.buildScript(750L, 4242L);
		assertTrue(script.contains("$pollMs = 750"));
		assertTrue(script.contains("$parentPid = 4242"));
		assertFalse(script.contains("__POLL_MS__"));
		assertFalse(script.contains("__PARENT_PID__"));

		String encoded = GsmtcSource.encodeCommand(script);
		assertFalse(encoded.isBlank());
		assertFalse(encoded.contains("\n"));
	}
}
