package dev.tapedeck.music;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The fallback policy: a local player is never overridden, and the platform's own
 * diagnostics still surface when neither side has a track.
 */
class CompositeNowPlayingSourceTest {

	@Test
	void localPlayerWinsOverTheRemoteOne() {
		StubSource local = new StubSource(playing("Local Song"));
		StubSource remote = new StubSource(playing("Remote Song"));

		assertEquals("Local Song",
				new CompositeNowPlayingSource(local, remote).snapshot().title());
	}

	@Test
	void remoteFillsInWhenTheLocalBridgeHasNoTrack() {
		StubSource local = new StubSource(NowPlayingInfo.STOPPED);
		StubSource remote = new StubSource(playing("Phone Song"));

		assertEquals("Phone Song",
				new CompositeNowPlayingSource(local, remote).snapshot().title());
	}

	@Test
	void aPausedLocalTrackStillBeatsTheRemoteOne() {
		StubSource local = new StubSource(NowPlayingInfo.of(
				NowPlayingInfo.State.PAUSED, "Paused Here", "A", "", 0, 0));
		StubSource remote = new StubSource(playing("Playing Elsewhere"));

		assertEquals("Paused Here",
				new CompositeNowPlayingSource(local, remote).snapshot().title());
	}

	@Test
	void platformProblemsSurfaceWhenNothingIsPlayingAnywhere() {
		StubSource local = new StubSource(NowPlayingInfo.error("no session bus"));
		StubSource remote = new StubSource(NowPlayingInfo.unavailable(""));

		assertEquals("no session bus",
				new CompositeNowPlayingSource(local, remote).snapshot().detail());
	}

	@Test
	void diagnosticsAreTaggedBySide() {
		StubSource local = new StubSource(NowPlayingInfo.STOPPED, List.of("players: 0"));
		StubSource remote = new StubSource(NowPlayingInfo.STOPPED, List.of("listenbrainz polls: 4"));

		assertEquals(List.of("local: players: 0", "listenbrainz polls: 4"),
				new CompositeNowPlayingSource(local, remote).diagnostics());
	}

	@Test
	void closingClosesBothSides() {
		StubSource local = new StubSource(NowPlayingInfo.STOPPED);
		StubSource remote = new StubSource(NowPlayingInfo.STOPPED);

		new CompositeNowPlayingSource(local, remote).close();

		assertEquals(true, local.closed);
		assertEquals(true, remote.closed);
	}

	private static NowPlayingInfo playing(String title) {
		return NowPlayingInfo.of(NowPlayingInfo.State.PLAYING, title, "Artist", "Album", 1, 200);
	}

	private static final class StubSource implements NowPlayingSource {

		private final NowPlayingInfo info;
		private final List<String> diagnostics;
		private boolean closed;

		private StubSource(NowPlayingInfo info) {
			this(info, List.of());
		}

		private StubSource(NowPlayingInfo info, List<String> diagnostics) {
			this.info = info;
			this.diagnostics = diagnostics;
		}

		@Override
		public void start() {
		}

		@Override
		public NowPlayingInfo snapshot() {
			return info;
		}

		@Override
		public List<String> diagnostics() {
			return diagnostics;
		}

		@Override
		public void close() {
			closed = true;
		}
	}
}
