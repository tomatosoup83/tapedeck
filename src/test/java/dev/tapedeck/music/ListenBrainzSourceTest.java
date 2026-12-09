package dev.tapedeck.music;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fixtures are the verbatim response shapes from {@code /1/user/<name>/playing-now} and
 * {@code /1/user/<name>/listens?count=1}, including the {@code mbid_mapping} block that
 * ListenBrainz may or may not attach depending on whether it could resolve the recording.
 */
class ListenBrainzSourceTest {

	private static final String PLAYING_NOW = """
			{"payload":{"count":1,"listens":[{\
			"inserted_at":1771414107,\
			"recording_msid":"fd0cad33-ea33-453b-8155-1292379277db",\
			"track_metadata":{\
			"artist_name":"R\\u00f6yksopp",\
			"release_name":"Profound Mysteries II",\
			"track_name":"Some Resolve",\
			"additional_info":{"duration_ms":402390}},\
			"user_name":"rob"}],\
			"playing_now":true,"user_id":"rob"}}""";

	private static final String RECENT_LISTEN = """
			{"payload":{"count":1,"listens":[{\
			"inserted_at":1771414107,\
			"listened_at":1771414109,\
			"recording_msid":"fd0cad33-ea33-453b-8155-1292379277db",\
			"track_metadata":{\
			"artist_name":"R\\u00f6yksopp",\
			"release_name":"Profound Mysteries II",\
			"track_name":"Some Resolve",\
			"additional_info":{"duration_ms":402390}},\
			"user_name":"rob"}],\
			"oldest_listen_ts":1160599019,"user_id":"rob"}}""";

	private static final String NOTHING_PLAYING = """
			{"payload":{"count":0,"listens":[],"playing_now":true,"user_id":"rob"}}""";

	@Test
	void parsesTheTrackFromPlayingNow() {
		ListenBrainzSource.RemoteListen listen =
				ListenBrainzSource.parsePlayingNow(PLAYING_NOW);

		assertNotNull(listen);
		assertEquals("Some Resolve", listen.title());
		assertEquals("Röyksopp", listen.artist());
		assertEquals("Profound Mysteries II", listen.album());
		assertEquals(402.39, listen.durationSeconds(), 0.001);
	}

	@Test
	void playingNowCarriesNoTimestampSoItCannotAnchorThePosition() {
		// The dancing-around: the endpoint docs say playing_now has no listened_at. If this
		// ever changes, the anchor logic in ListenBrainzSource is still correct, but the
		// fixture would stop proving what it is meant to prove.
		assertEquals(0L, ListenBrainzSource.parsePlayingNow(PLAYING_NOW).listenedAtSeconds());
	}

	@Test
	void parsesTheStartTimestampFromAFinishedListen() {
		assertEquals(1771414109L,
				ListenBrainzSource.parseLatestListen(RECENT_LISTEN).listenedAtSeconds());
	}

	@Test
	void emptyPayloadsMeanNothingIsPlaying() {
		assertNull(ListenBrainzSource.parsePlayingNow(NOTHING_PLAYING));
		assertNull(ListenBrainzSource.parseLatestListen(NOTHING_PLAYING));
	}

	@Test
	void fallsBackToResolvedMetadataWhenSubmittedNamesAreMissing() {
		String json = """
				{"payload":{"count":1,"listens":[{"listened_at":1771414109,\
				"track_metadata":{"additional_info":{"duration_ms":200000},\
				"mbid_mapping":{"recording_name":"Tell Him",\
				"artists":[{"artist_credit_name":"R\\u00f6yksopp","join_phrase":" feat. "},\
				{"artist_credit_name":"Susanne Sundf\\u00f8r","join_phrase":""}]}}}],\
				"playing_now":true}}""";

		ListenBrainzSource.RemoteListen listen = ListenBrainzSource.parsePlayingNow(json);

		assertEquals("Tell Him", listen.title());
		assertEquals("Röyksopp feat. Susanne Sundfør", listen.artist());
	}

	@Test
	void durationAlsoAcceptsSeconds() {
		String json = """
				{"payload":{"count":1,"listens":[{"track_metadata":{\
				"artist_name":"A","track_name":"T",\
				"additional_info":{"duration":180}}}],"playing_now":true}}""";

		assertEquals(180.0, ListenBrainzSource.parsePlayingNow(json).durationSeconds(), 0.001);
	}

	@Test
	void trackKeyChangesWithThePlaybackNotThePosition() {
		ListenBrainzSource.RemoteListen first =
				ListenBrainzSource.parseLatestListen(RECENT_LISTEN);
		String shifted = RECENT_LISTEN.replace("1771414109", "1771414200");
		ListenBrainzSource.RemoteListen second = ListenBrainzSource.parseLatestListen(shifted);

		// A re-submitted listen for the same track is a new playback, so the key must move.
		assertTrue(!first.key().equals(second.key()));
	}

	@Test
	void sanitizeKeepsOnlyCharactersListenBrainzAllows() {
		assertEquals("rob", ListenBrainzSource.sanitize("  rob  "));
		assertEquals("a.b_c-d1", ListenBrainzSource.sanitize("a.b_c-d1"));
		assertEquals("robsmithx1", ListenBrainzSource.sanitize("rob/smith?x=1"));
		assertEquals("", ListenBrainzSource.sanitize(null));
		assertEquals("", ListenBrainzSource.sanitize("   "));
	}

	@Test
	void settingABlankUserTurnsTheFallbackOffAndDropsTheTrack() {
		ListenBrainzSource source = new ListenBrainzSource(1_000L, "rob");

		source.setUsername("");

		assertEquals("", source.username());
		assertTrue(source.snapshot().detail().isEmpty());
	}

	@Test
	void malformedJsonIsRejectedRatherThanGuessed() {
		assertNull(ListenBrainzSource.parsePlayingNow("{\"payload\":{}}"));
		assertNull(ListenBrainzSource.parsePlayingNow("{\"payload\":{\"listens\":[]}}"));
	}
}
