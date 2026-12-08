package dev.tapedeck.music;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class HudPositionTest {

	@Test
	void parsesCanonicalNamesAndAliases() {
		assertEquals(HudPosition.TOP_LEFT, HudPosition.parse("top-left"));
		assertEquals(HudPosition.TOP_LEFT, HudPosition.parse("TOP_LEFT"));
		assertEquals(HudPosition.TOP_LEFT, HudPosition.parse("topleft"));
		assertEquals(HudPosition.TOP_LEFT, HudPosition.parse("tl"));

		assertEquals(HudPosition.TOP_RIGHT, HudPosition.parse("top-right"));
		assertEquals(HudPosition.TOP_RIGHT, HudPosition.parse("top right"));
		assertEquals(HudPosition.TOP_RIGHT, HudPosition.parse("tr"));

		assertEquals(HudPosition.BOTTOM_LEFT, HudPosition.parse("bottom-left"));
		assertEquals(HudPosition.BOTTOM_LEFT, HudPosition.parse("bl"));

		assertEquals(HudPosition.BOTTOM_RIGHT, HudPosition.parse("bottom-right"));
		assertEquals(HudPosition.BOTTOM_RIGHT, HudPosition.parse("br"));

		assertNull(HudPosition.parse(null));
		assertNull(HudPosition.parse(""));
		assertNull(HudPosition.parse("center"));
	}

	@Test
	void anchorsAllFourCornersWithFixedMargin() {
		int screenW = 640;
		int screenH = 360;
		float panelW = 120.0f;
		float panelH = 30.0f;
		int margin = 4;

		assertEquals(4.0f, HudPosition.TOP_LEFT.anchorX(screenW, panelW, margin), 0.001f);
		assertEquals(4.0f, HudPosition.TOP_LEFT.anchorY(screenH, panelH, margin), 0.001f);

		assertEquals(516.0f, HudPosition.TOP_RIGHT.anchorX(screenW, panelW, margin), 0.001f);
		assertEquals(4.0f, HudPosition.TOP_RIGHT.anchorY(screenH, panelH, margin), 0.001f);

		assertEquals(4.0f, HudPosition.BOTTOM_LEFT.anchorX(screenW, panelW, margin), 0.001f);
		assertEquals(326.0f, HudPosition.BOTTOM_LEFT.anchorY(screenH, panelH, margin), 0.001f);

		assertEquals(516.0f, HudPosition.BOTTOM_RIGHT.anchorX(screenW, panelW, margin), 0.001f);
		assertEquals(326.0f, HudPosition.BOTTOM_RIGHT.anchorY(screenH, panelH, margin), 0.001f);
	}

	@Test
	void clampsWhenScaledPanelExceedsScreen() {
		assertEquals(4.0f, HudPosition.TOP_RIGHT.anchorX(100, 200.0f, 4), 0.001f);
		assertEquals(4.0f, HudPosition.BOTTOM_LEFT.anchorY(40, 80.0f, 4), 0.001f);
	}
}
