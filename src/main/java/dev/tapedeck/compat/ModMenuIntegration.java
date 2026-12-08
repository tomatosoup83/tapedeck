package dev.tapedeck.compat;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import dev.tapedeck.TapeDeckMod;
import dev.tapedeck.hud.TapedeckConfigScreen;

/**
 * Optional Mod Menu integration.
 *
 * <p>Loaded only when Mod Menu is installed, wiring the mod's Config button to
 * {@link TapedeckConfigScreen}. Without Mod Menu, the same screen is reachable via
 * {@code /tapedeck config}.
 */
public final class ModMenuIntegration implements ModMenuApi {

	@Override
	public ConfigScreenFactory<?> getModConfigScreenFactory() {
		return parent -> new TapedeckConfigScreen(parent, TapeDeckMod.configPath());
	}
}
