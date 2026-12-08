package dev.tapedeck.music;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Decides which of several active media players the HUD mirrors.
 *
 * <p>macOS has a single Music.app, whereas Linux (MPRIS) and Windows (GSMTC) can expose
 * several players at once. The rules, in order:
 *
 * <ol>
 *   <li>Ignored names are dropped entirely.</li>
 *   <li>{@code PLAYING} beats {@code PAUSED} beats {@code STOPPED}.</li>
 *   <li>Names listed in {@code priority} beat unlisted ones, in list order.</li>
 *   <li>A player with a title beats one without (a metadata-less radio stream).</li>
 *   <li>Low-priority duplicate re-exports (such as KDE's {@code plasma-browser-integration})
 *       lose to regular players.</li>
 *   <li>The OS-preferred session (e.g. Windows' {@code GetCurrentSession()}) breaks ties
 *       over non-preferred sessions.</li>
 *   <li>Player identifier is the final tie-break, so the result is deterministic.</li>
 * </ol>
 *
 * <p>The incumbent is kept when it ties with the winner on playback state: two players that
 * are both playing must not make the HUD flap on every update.
 */
public final class PlayerElection {

	private PlayerElection() {
	}

	/**
	 * @param players   every known player; may be empty
	 * @param currentId the player mirrored last time, or {@code null}
	 * @param config    priority and ignore rules
	 * @return the player to mirror, or {@code null} when nothing is eligible
	 */
	public static <T extends MediaPlayer> T choose(List<T> players, String currentId,
	                                               TapedeckConfig config) {
		List<T> candidates = new ArrayList<>(players.size());
		for (T player : players) {
			if (player != null && !config.isIgnored(player.id())) {
				candidates.add(player);
			}
		}
		if (candidates.isEmpty()) {
			return null;
		}
		candidates.sort(comparator(config));
		T best = candidates.get(0);

		if (currentId != null && !currentId.equals(best.id())) {
			for (T candidate : candidates) {
				if (candidate.id().equals(currentId) && rank(candidate) == rank(best)) {
					return candidate;
				}
			}
		}
		return best;
	}

	/** 3 for Playing, 2 for Paused, 1 for anything else. */
	static int rank(MediaPlayer player) {
		return switch (player.playbackState()) {
			case PLAYING -> 3;
			case PAUSED -> 2;
			case STOPPED -> 1;
		};
	}

	static <T extends MediaPlayer> Comparator<T> comparator(TapedeckConfig config) {
		return Comparator
				.<T>comparingInt(PlayerElection::rank)
				.reversed()
				.thenComparingInt(player -> config.priorityIndex(player.id()) < 0 ? 1 : 0)
				.thenComparingInt(player -> {
					int index = config.priorityIndex(player.id());
					return index < 0 ? Integer.MAX_VALUE : index;
				})
				.thenComparing(player -> !player.hasTitle())
				.thenComparing(MediaPlayer::isLowPriority)
				.thenComparing(player -> !player.isPreferred())
				.thenComparing(MediaPlayer::id);
	}
}
