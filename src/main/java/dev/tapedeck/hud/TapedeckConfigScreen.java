package dev.tapedeck.hud;

import dev.tapedeck.TapeDeckMod;
import dev.tapedeck.music.HudPosition;
import dev.tapedeck.music.TapedeckConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;

/**
 * Native Minecraft configuration screen for Tapedeck HUD settings.
 *
 * <p>Accessible both through Mod Menu (when installed) and via {@code /tapedeck config}
 * without any extra runtime dependencies. Changes apply immediately with a live corner
 * preview and are saved to {@code config/tapedeck.properties} on close.
 */
public final class TapedeckConfigScreen extends Screen {

	private static final int COLUMN_WIDTH = 210;
	private static final int ROW_HEIGHT = 20;
	private static final int ROW_STEP = 24;
	private static final int HALF_GAP = 6;

	private final Screen parent;
	private final Path configPath;

	private CycleButton<HudPosition> positionButton;
	private CycleButton<Boolean> visibilityButton;
	private SizeSlider sizeSlider;
	private int footerBottomY;

	public TapedeckConfigScreen(Screen parent, Path configPath) {
		super(Component.translatable("screen.tapedeck.config"));
		this.parent = parent;
		this.configPath = configPath;
	}

	@Override
	protected void init() {
		int left = (width - COLUMN_WIDTH) / 2;
		int top = Math.max(44, (height / 2) - 48);

		positionButton = addRenderableWidget(CycleButton
				.<HudPosition>builder(
						pos -> Component.literal(pos.displayName()),
						NowPlayingHud.position())
				.withValues(HudPosition.values())
				.create(left, top, COLUMN_WIDTH, ROW_HEIGHT,
						Component.translatable("option.tapedeck.hud_position"),
						(button, value) -> NowPlayingHud.setPosition(value)));

		visibilityButton = addRenderableWidget(CycleButton
				.booleanBuilder(
						Component.translatable("option.tapedeck.shown"),
						Component.translatable("option.tapedeck.hidden"),
						!NowPlayingHud.isHidden())
				.create(left, top + ROW_STEP, COLUMN_WIDTH, ROW_HEIGHT,
						Component.translatable("option.tapedeck.hud_visibility"),
						(button, shown) -> NowPlayingHud.setHidden(!shown)));

		sizeSlider = addRenderableWidget(new SizeSlider(
				left, top + ROW_STEP * 2, COLUMN_WIDTH, ROW_HEIGHT, NowPlayingHud.sizePercent()));

		int halfWidth = (COLUMN_WIDTH - HALF_GAP) / 2;
		int buttonsY = top + ROW_STEP * 3 + 8;

		addRenderableWidget(Button.builder(
						Component.translatable("option.tapedeck.reset"),
						button -> resetDefaults())
				.bounds(left, buttonsY, halfWidth, ROW_HEIGHT)
				.build());

		addRenderableWidget(Button.builder(
						CommonComponents.GUI_DONE,
						button -> onClose())
				.bounds(left + halfWidth + HALF_GAP, buttonsY, halfWidth, ROW_HEIGHT)
				.build());

		footerBottomY = buttonsY + ROW_HEIGHT;
	}

	private void resetDefaults() {
		NowPlayingHud.setPosition(TapedeckConfig.DEFAULT_HUD_POSITION);
		NowPlayingHud.setHidden(false);
		NowPlayingHud.setSizePercent(TapedeckConfig.DEFAULT_HUD_SIZE);

		if (positionButton != null) {
			positionButton.setValue(TapedeckConfig.DEFAULT_HUD_POSITION);
		}
		if (visibilityButton != null) {
			visibilityButton.setValue(true);
		}
		if (sizeSlider != null) {
			sizeSlider.setPercent(TapedeckConfig.DEFAULT_HUD_SIZE);
		}
	}

	@Override
	public void onClose() {
		TapedeckConfig.writeHudPosition(configPath, NowPlayingHud.position());
		TapedeckConfig.writeHudHidden(configPath, NowPlayingHud.isHidden());
		TapedeckConfig.writeHudSize(configPath, NowPlayingHud.sizePercent());
		if (minecraft != null) {
			minecraft.gui.setScreen(parent);
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		super.extractRenderState(graphics, mouseX, mouseY, delta);
		graphics.centeredText(font, title, width / 2, 18, 0xFFEBE6F6);

		if (NowPlayingHud.isHidden()) {
			graphics.centeredText(font,
					Component.translatable("screen.tapedeck.preview_hidden"),
					width / 2, footerBottomY + 12, 0xFF8F82B0);
		} else {
			NowPlayingHud.renderPreview(graphics, TapeDeckMod.nowPlaying());
		}
	}

	/** Slider spanning {@link TapedeckConfig#MIN_HUD_SIZE} to {@link TapedeckConfig#MAX_HUD_SIZE}. */
	private static final class SizeSlider extends AbstractSliderButton {

		private static final int RANGE = TapedeckConfig.MAX_HUD_SIZE - TapedeckConfig.MIN_HUD_SIZE;

		private SizeSlider(int x, int y, int width, int height, int initialPercent) {
			super(x, y, width, height, Component.empty(), toNormalized(initialPercent));
			updateMessage();
		}

		private static double toNormalized(int percent) {
			int clamped = TapedeckConfig.clampHudSize(percent);
			return (double) (clamped - TapedeckConfig.MIN_HUD_SIZE) / RANGE;
		}

		private int currentPercent() {
			return TapedeckConfig.clampHudSize(
					TapedeckConfig.MIN_HUD_SIZE + (int) Math.round(value * RANGE));
		}

		void setPercent(int percent) {
			setValue(toNormalized(percent));
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.translatable("option.tapedeck.hud_size", currentPercent()));
		}

		@Override
		protected void applyValue() {
			NowPlayingHud.setSizePercent(currentPercent());
		}
	}
}
