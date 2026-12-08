package dev.tapedeck.music;

import java.util.Locale;

/**
 * Corner of the screen where the now-playing HUD panel is anchored.
 *
 * <p>Zooming scales the panel inward from its chosen corner so the distance to both
 * adjacent screen edges stays fixed at {@code margin}.
 */
public enum HudPosition {

	TOP_LEFT("top-left", "Top Left", false, false),
	TOP_RIGHT("top-right", "Top Right", true, false),
	BOTTOM_LEFT("bottom-left", "Bottom Left", false, true),
	BOTTOM_RIGHT("bottom-right", "Bottom Right", true, true);

	private final String configKey;
	private final String displayName;
	private final boolean right;
	private final boolean bottom;

	HudPosition(String configKey, String displayName, boolean right, boolean bottom) {
		this.configKey = configKey;
		this.displayName = displayName;
		this.right = right;
		this.bottom = bottom;
	}

	/** Canonical value written to {@code config/tapedeck.properties} and used in commands. */
	public String configKey() {
		return configKey;
	}

	/** Human-readable label shown in the config screen and command feedback. */
	public String displayName() {
		return displayName;
	}

	public boolean isRight() {
		return right;
	}

	public boolean isBottom() {
		return bottom;
	}

	/**
	 * Parses a position name (e.g. {@code top-right}, {@code top_right}, {@code topright},
	 * {@code tr}), returning {@code null} when unrecognised.
	 */
	public static HudPosition parse(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String normalized = raw.trim().toLowerCase(Locale.ROOT)
				.replace('_', '-')
				.replace(' ', '-');
		return switch (normalized) {
			case "top-left", "topleft", "tl" -> TOP_LEFT;
			case "top-right", "topright", "tr" -> TOP_RIGHT;
			case "bottom-left", "bottomleft", "bl" -> BOTTOM_LEFT;
			case "bottom-right", "bottomright", "br" -> BOTTOM_RIGHT;
			default -> null;
		};
	}

	/** X coordinate of the panel's top-left corner in GUI pixels. */
	public float anchorX(int screenWidth, float scaledPanelWidth, int margin) {
		if (!right) {
			return margin;
		}
		return Math.max((float) margin, screenWidth - margin - scaledPanelWidth);
	}

	/** Y coordinate of the panel's top-left corner in GUI pixels. */
	public float anchorY(int screenHeight, float scaledPanelHeight, int margin) {
		if (!bottom) {
			return margin;
		}
		return Math.max((float) margin, screenHeight - margin - scaledPanelHeight);
	}
}
