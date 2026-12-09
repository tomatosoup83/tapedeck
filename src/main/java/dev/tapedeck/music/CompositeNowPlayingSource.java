package dev.tapedeck.music;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs two sources and shows whichever one has a track.
 *
 * <p>The local platform bridge wins whenever it has anything to draw, so the panel keeps
 * following the machine the game runs on. The fallback only fills the gaps - no player
 * running, a player that reports no metadata, or a platform with no bridge at all - which
 * is how music playing on a phone reaches the HUD through ListenBrainz.
 *
 * <p>When neither side has a track the local source's state is returned, so existing
 * platform diagnostics (a missing D-Bus session bus, a macOS automation denial) still
 * surface exactly as before.
 */
public final class CompositeNowPlayingSource implements NowPlayingSource {

	private final NowPlayingSource primary;
	private final NowPlayingSource fallback;

	public CompositeNowPlayingSource(NowPlayingSource primary, NowPlayingSource fallback) {
		this.primary = primary;
		this.fallback = fallback;
	}

	@Override
	public void start() {
		primary.start();
		fallback.start();
	}

	@Override
	public NowPlayingInfo snapshot() {
		NowPlayingInfo local = primary.snapshot();
		if (local.hasTrack()) {
			return local;
		}
		NowPlayingInfo remote = fallback.snapshot();
		if (remote.hasTrack()) {
			return remote;
		}
		// Nothing to draw: prefer whichever side has something to say about why.
		if (local.needsAttention()) {
			return local;
		}
		return remote.needsAttention() ? remote : local;
	}

	@Override
	public List<String> diagnostics() {
		List<String> lines = new ArrayList<>();
		for (String line : primary.diagnostics()) {
			lines.add("local: " + line);
		}
		for (String line : fallback.diagnostics()) {
			lines.add(line);
		}
		return lines;
	}

	@Override
	public void close() {
		primary.close();
		fallback.close();
	}

	/** The local platform bridge, for diagnostics and platform-specific checks. */
	public NowPlayingSource primary() {
		return primary;
	}

	/** The ListenBrainz fallback. */
	public NowPlayingSource fallback() {
		return fallback;
	}
}
