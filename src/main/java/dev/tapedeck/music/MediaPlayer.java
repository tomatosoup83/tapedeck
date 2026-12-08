package dev.tapedeck.music;

/**
 * Common view of a media player session for multi-player election.
 *
 * <p>Both Linux (MPRIS) and Windows (GSMTC) can expose several players at once; implementing
 * this interface lets {@link PlayerElection} apply one consistent selection policy across
 * both platforms without coupling election to D-Bus or WinRT specifics.
 */
public interface MediaPlayer {

	enum PlaybackState {
		PLAYING,
		PAUSED,
		STOPPED
	}

	/** Platform identifier matched by {@code priority} and {@code ignore} rules. */
	String id();

	PlaybackState playbackState();

	boolean hasTitle();

	/** True for duplicate re-exports (e.g. KDE's {@code plasma-browser-integration}). */
	default boolean isLowPriority() {
		return false;
	}

	/** True when the OS marks this session as the system-preferred / most recently active one. */
	default boolean isPreferred() {
		return false;
	}
}
