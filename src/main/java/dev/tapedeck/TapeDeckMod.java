package dev.tapedeck;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.tapedeck.hud.NowPlayingHud;
import dev.tapedeck.hud.TapedeckConfigScreen;
import dev.tapedeck.music.CompositeNowPlayingSource;
import dev.tapedeck.music.HudPosition;
import dev.tapedeck.music.ListenBrainzSource;
import dev.tapedeck.music.NowPlayingInfo;
import dev.tapedeck.music.NowPlayingSource;
import dev.tapedeck.music.SourceFactory;
import dev.tapedeck.music.TapedeckConfig;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Client entrypoint. Owns the platform {@link NowPlayingSource}, registers the HUD element
 * that renders its snapshots, the {@code /tapedeck} command, and the toggle key binding.
 */
public final class TapeDeckMod implements ClientModInitializer {

	public static final String MOD_ID = "tapedeck";
	public static final Logger LOG = LoggerFactory.getLogger(MOD_ID);

	/** Translation key of the toggle key; see assets/tapedeck/lang/en_us.json. */
	private static final String TOGGLE_KEY = "key.tapedeck.toggle";

	/** Common sizes offered by tab completion; any value in range is still accepted. */
	private static final SuggestionProvider<FabricClientCommandSource> SIZE_SUGGESTIONS =
			(context, builder) -> {
				for (String option : new String[]{"50", "75", "100", "125", "150", "200"}) {
					builder.suggest(option);
				}
				return builder.buildFuture();
			};

	/** Corner names offered by tab completion for {@code /tapedeck position}. */
	private static final SuggestionProvider<FabricClientCommandSource> POSITION_SUGGESTIONS =
			(context, builder) -> {
				for (HudPosition option : HudPosition.values()) {
					builder.suggest(option.configKey());
				}
				return builder.buildFuture();
			};

	private static NowPlayingSource source;
	private static ListenBrainzSource listenBrainz;
	private static Path configPath;
	private static KeyMapping toggleKey;
	private static volatile boolean pendingConfigScreen;

	@Override
	public void onInitializeClient() {
		Path path = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".properties");
		configPath = path;
		TapedeckConfig config = TapedeckConfig.load(path);
		NowPlayingHud.setSizePercent(config.hudSize());
		NowPlayingHud.setHidden(config.hudHidden());
		NowPlayingHud.setPosition(config.hudPosition());

		// The platform bridge is what the panel follows; ListenBrainz only fills in when
		// it has nothing to show, so a local player is never overridden.
		ListenBrainzSource fallback =
				new ListenBrainzSource(config.pollMillis(), config.listenBrainzUser());
		listenBrainz = fallback;
		CompositeNowPlayingSource composite =
				new CompositeNowPlayingSource(SourceFactory.create(config), fallback);
		composite.start();
		source = composite;

		HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT,
				Identifier.fromNamespaceAndPath(MOD_ID, "now_playing"),
				(graphics, deltaTracker) -> NowPlayingHud.render(graphics, composite.snapshot()));

		Runtime.getRuntime().addShutdownHook(
				new Thread(composite::close, "tapedeck-bridge-shutdown"));

		registerKeyBinding(path);
		registerCommands(path);

		LOG.info("[tapedeck] ready - {} at {}% ({})", composite.primary().getClass().getSimpleName(),
				NowPlayingHud.sizePercent(), NowPlayingHud.position().configKey());
	}

	/**
	 * Registers the toggle key. It is a regular {@link KeyMapping}, so it shows up under
	 * Options - Controls - Tapedeck and players can rebind or clear it like any other key.
	 */
	private static void registerKeyBinding(Path configPath) {
		KeyMapping.Category category = KeyMapping.Category.register(
				Identifier.fromNamespaceAndPath(MOD_ID, "main"));
		toggleKey = KeyMappingHelper.registerKeyMapping(
				new KeyMapping(TOGGLE_KEY, InputConstants.KEY_F8, category));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (toggleKey.consumeClick()) {
				boolean hidden = NowPlayingHud.toggleHidden();
				TapedeckConfig.writeHudHidden(configPath, hidden);
				toast(client, hidden);
			}
			// Opening the config screen from /tapedeck config is deferred to the next tick
			// so ChatScreen closing after Enter does not immediately clear it.
			if (pendingConfigScreen) {
				pendingConfigScreen = false;
				client.gui.setScreen(new TapedeckConfigScreen(null, configPath));
			}
		});
	}

	/** Action-bar confirmation, so a toggle in a quiet moment is not a silent no-op. */
	private static void toast(Minecraft client, boolean hidden) {
		client.gui.hud.setOverlayMessage(
				Component.literal("Tapedeck HUD " + (hidden ? "hidden" : "shown")), false);
	}

	/**
	 * Registers {@code /tapedeck toggle} and {@code /tapedeck size <percent>}.
	 *
	 * <p>Client commands have to use {@link ClientCommands}' builders: vanilla's
	 * {@code Commands.literal} is bound to {@code CommandSourceStack}, which cannot be
	 * registered on a client dispatcher. The commands are client-side only, so they need no
	 * server permission and work on any server.
	 */
	private static void registerCommands(Path configPath) {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
			LiteralArgumentBuilder<FabricClientCommandSource> toggle =
					ClientCommands.literal("toggle").executes(context -> {
						boolean hidden = NowPlayingHud.toggleHidden();
						TapedeckConfig.writeHudHidden(configPath, hidden);
						context.getSource().sendFeedback(Component.literal(
								"Tapedeck HUD " + (hidden ? "hidden" : "shown")));
						return 1;
					});

			LiteralArgumentBuilder<FabricClientCommandSource> size =
					ClientCommands.literal("size")
							.executes(context -> {
								context.getSource().sendFeedback(Component.literal(
										"Tapedeck size: " + NowPlayingHud.sizePercent() + "%"));
								return 1;
							})
							.then(ClientCommands.argument("percent",
											IntegerArgumentType.integer(
													TapedeckConfig.MIN_HUD_SIZE,
													TapedeckConfig.MAX_HUD_SIZE))
									.suggests(SIZE_SUGGESTIONS)
									.executes(context -> {
										int percent = IntegerArgumentType.getInteger(context, "percent");
										int applied = NowPlayingHud.setSizePercent(percent);
										TapedeckConfig.writeHudSize(configPath, applied);
										context.getSource().sendFeedback(Component.literal(
												"Tapedeck size: " + applied + "%"));
										return applied;
									}));

			LiteralArgumentBuilder<FabricClientCommandSource> position =
					ClientCommands.literal("position")
							.executes(context -> {
								HudPosition current = NowPlayingHud.position();
								context.getSource().sendFeedback(Component.literal(
										"Tapedeck position: " + current.displayName()
												+ " (" + current.configKey() + ")"));
								return 1;
							})
							.then(ClientCommands.argument("corner", StringArgumentType.word())
									.suggests(POSITION_SUGGESTIONS)
									.executes(context -> {
										String raw = StringArgumentType.getString(context, "corner");
										HudPosition parsed = HudPosition.parse(raw);
										if (parsed == null) {
											context.getSource().sendError(Component.literal(
													"Unknown position '" + raw
															+ "' - use top-left, top-right, bottom-left, or bottom-right"));
											return 0;
										}
										NowPlayingHud.setPosition(parsed);
										TapedeckConfig.writeHudPosition(configPath, parsed);
										context.getSource().sendFeedback(Component.literal(
												"Tapedeck position: " + parsed.displayName()));
										return 1;
									}));

			LiteralArgumentBuilder<FabricClientCommandSource> config =
					ClientCommands.literal("config").executes(context -> {
						pendingConfigScreen = true;
						return 1;
					});

			LiteralArgumentBuilder<FabricClientCommandSource> root =
					ClientCommands.literal("tapedeck")
							.executes(context -> {
								context.getSource().sendFeedback(Component.literal(
										"Tapedeck: "
												+ (NowPlayingHud.isHidden() ? "hidden" : "shown")
												+ ", " + NowPlayingHud.position().configKey()
												+ ", size " + NowPlayingHud.sizePercent()
												+ "% - /tapedeck toggle, position <corner>, size <"
												+ TapedeckConfig.MIN_HUD_SIZE + "-"
												+ TapedeckConfig.MAX_HUD_SIZE + ">, config"));
								return 1;
							})
							.then(toggle)
							.then(size)
							.then(position)
							.then(config);

			dispatcher.register(root);
		});
	}

	/** The live snapshot, or a placeholder when the bridge is disabled or not started yet. */
	public static NowPlayingInfo nowPlaying() {
		return source == null ? NowPlayingInfo.unavailable("not started") : source.snapshot();
	}

	/** The live source, or {@code null} before initialisation. */
	public static NowPlayingSource source() {
		return source;
	}

	/** The ListenBrainz fallback, or {@code null} before initialisation. */
	public static ListenBrainzSource listenBrainz() {
		return listenBrainz;
	}

	/** Path to {@code config/tapedeck.properties}, or {@code null} before initialisation. */
	public static Path configPath() {
		return configPath;
	}
}
