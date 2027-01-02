package dev.frankheijden.insights;

import com.github.zafarkhaja.semver.Version;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.frankheijden.insights.api.InsightsPlugin;
import dev.frankheijden.insights.api.addons.AddonManager;
import dev.frankheijden.insights.api.concurrent.ChunkContainerExecutor;
import dev.frankheijden.insights.api.concurrent.ChunkTeleport;
import dev.frankheijden.insights.api.concurrent.PlayerList;
import dev.frankheijden.insights.api.concurrent.count.RedstoneUpdateCount;
import dev.frankheijden.insights.api.concurrent.storage.AddonStorage;
import dev.frankheijden.insights.api.concurrent.storage.ScanHistory;
import dev.frankheijden.insights.api.concurrent.storage.WorldStorage;
import dev.frankheijden.insights.api.concurrent.tracker.AddonScanTracker;
import dev.frankheijden.insights.api.concurrent.tracker.WorldChunkScanTracker;
import dev.frankheijden.insights.api.config.Limits;
import dev.frankheijden.insights.api.config.Messages;
import dev.frankheijden.insights.api.config.Notifications;
import dev.frankheijden.insights.api.config.Settings;
import dev.frankheijden.insights.api.config.limits.Limit;
import dev.frankheijden.insights.api.config.parser.YamlParseException;
import dev.frankheijden.insights.api.metrics.MetricsManager;
import dev.frankheijden.insights.api.objects.wrappers.ScanObject;
import dev.frankheijden.insights.api.tasks.UpdateCheckerTask;
import dev.frankheijden.insights.api.utils.IOUtils;
import dev.frankheijden.insights.api.utils.VersionUtils;
import dev.frankheijden.insights.commands.CommandCancelScan;
import dev.frankheijden.insights.commands.CommandInsights;
import dev.frankheijden.insights.commands.CommandScan;
import dev.frankheijden.insights.commands.CommandScanCache;
import dev.frankheijden.insights.commands.CommandScanHistory;
import dev.frankheijden.insights.commands.CommandScanRegion;
import dev.frankheijden.insights.commands.CommandScanWorld;
import dev.frankheijden.insights.commands.CommandTeleportChunk;
import dev.frankheijden.insights.commands.parser.LimitParser;
import dev.frankheijden.insights.commands.parser.ScanHistoryPageParser;
import dev.frankheijden.insights.commands.parser.ScanObjectArrayParser;
import dev.frankheijden.insights.commands.parser.WorldParser;
import dev.frankheijden.insights.commands.util.CommandSenderMapper;
import dev.frankheijden.insights.concurrent.ContainerExecutorService;
import dev.frankheijden.insights.listeners.manager.ListenerManager;
import dev.frankheijden.insights.nms.core.InsightsNMS;
import dev.frankheijden.insights.placeholders.InsightsPlaceholderExpansion;
import dev.frankheijden.insights.tasks.PlayerTrackerTask;
import io.leangen.geantyref.TypeToken;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.annotations.AnnotationParser;
import org.incendo.cloud.brigadier.BrigadierManagerHolder;
import org.incendo.cloud.bukkit.CloudBukkitCapabilities;
import org.incendo.cloud.execution.ExecutionCoordinator;
import org.incendo.cloud.paper.LegacyPaperCommandManager;
import org.incendo.cloud.paper.PaperCommandManager;
import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class Insights extends InsightsPlugin {

    private static final Version minimumCompatibleVersion = Version.of(1, 21, 5);

    private static final String SETTINGS_FILE_NAME = "config.yml";
    private static final String MESSAGES_FILE_NAME = "messages.yml";
    private static final String LIMITS_FOLDER_NAME = "limits";

    private Settings settings;
    private Messages messages = null;
    private Notifications notifications;
    private Limits limits;
    private AddonManager addonManager;
    private ContainerExecutorService executor;
    private ChunkContainerExecutor chunkContainerExecutor;
    private PlayerList playerList;
    private WorldStorage worldStorage;
    private AddonStorage addonStorage;
    private WorldChunkScanTracker worldChunkScanTracker;
    private AddonScanTracker addonScanTracker;
    private MetricsManager metricsManager;
    private ScanHistory scanHistory;
    private ListenerManager listenerManager;
    private InsightsPlaceholderExpansion placeholderExpansion;
    private ScheduledTask playerTracker = null;
    private ScheduledTask updateChecker = null;
    private RedstoneUpdateCount redstoneUpdateCount = null;
    private ChunkTeleport chunkTeleport;
    private InsightsNMS nms;

    @Override
    public void onLoad() {
        super.onLoad();
        instance = this;
    }

    @Override
    public void onEnable() {
        super.onEnable();

        if (isIncompatible()) {
            throw new RuntimeException("Insights is incompatible with your server version, "
                    + "we require a Paper backend and a Minecraft version of at least " + minimumCompatibleVersion);
        }
        nms = InsightsNMS.get();

        this.listenerManager = new ListenerManager(this);
        reloadConfigs();

        addonManager = new AddonManager(this, getDataFolder().toPath().resolve("addons"));
        try {
            addonManager.createAddonsFolder();
        } catch (IOException ex) {
            ex.printStackTrace();
        }

        getServer().getAsyncScheduler().runDelayed(this, (scheduledTask) -> {
            try {
                addonManager.loadAddons();
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }, 50L, TimeUnit.MILLISECONDS);

        playerList = new PlayerList(Bukkit.getOnlinePlayers());
        worldStorage = new WorldStorage();
        addonStorage = new AddonStorage();
        worldChunkScanTracker = new WorldChunkScanTracker();
        addonScanTracker = new AddonScanTracker();
        executor = ContainerExecutorService.newExecutor(
                settings.SCANS_CONCURRENT_THREADS,
                settings.SCANS_TIMEOUT_MILLIS
        );
        chunkContainerExecutor = new ChunkContainerExecutor(nms, executor, worldStorage, worldChunkScanTracker);
        metricsManager = new MetricsManager(this);
        scanHistory = new ScanHistory();
        redstoneUpdateCount = new RedstoneUpdateCount(this);
        redstoneUpdateCount.start();
        chunkTeleport = new ChunkTeleport(this);

        loadCommands();

        reload();
    }

    private static boolean isIncompatible() {
        var minecraftVersion = Version.parse(Bukkit.getServer().getMinecraftVersion(), false);
        return !VersionUtils.IS_PAPER || minecraftVersion.compareTo(minimumCompatibleVersion) < 0;
    }

    @Override
    public void onDisable() {
        if (isIncompatible()) return;

        listenerManager.unregister();
        redstoneUpdateCount.stop();
        notifications.clearNotifications();
        if (placeholderExpansion != null) {
            placeholderExpansion.unregister();
            placeholderExpansion = null;
        }
        chunkContainerExecutor.shutdown();
    }

    @Override
    public ListenerManager getListenerManager() {
        return listenerManager;
    }

    @Override
    public RedstoneUpdateCount getRedstoneUpdateCount() {
        return redstoneUpdateCount;
    }

    @Override
    public ChunkTeleport getChunkTeleport() {
        return chunkTeleport;
    }

    @Override
    public InsightsNMS getNMS() {
        return nms;
    }

    @Override
    public void reloadSettings() {
        File file = new File(getDataFolder(), SETTINGS_FILE_NAME);
        try {
            settings = Settings.load(this, file, getResource(SETTINGS_FILE_NAME)).exceptionally(getLogger());
        } catch (IOException ex) {
            ex.printStackTrace();
        }
    }

    @Override
    public void reloadMessages() {
        File file = new File(getDataFolder(), MESSAGES_FILE_NAME);
        try {
            messages = Messages.load(this, file, getResource(MESSAGES_FILE_NAME));
        } catch (IOException ex) {
            ex.printStackTrace();
        }
    }

    @Override
    public void reloadNotifications() {
        if (settings == null || messages == null) {
            throw new IllegalArgumentException("Settings or Messages not initialised!");
        }
        notifications = new Notifications(this);
    }

    @Override
    public void reloadLimits() {
        limits = new Limits();

        Path limitsPath = getDataFolder().toPath().resolve(LIMITS_FOLDER_NAME);
        if (!Files.exists(limitsPath)) {
            try {
                Files.createDirectory(limitsPath);
                IOUtils.copyResources(limitsPath, getClassLoader(), Arrays.asList(
                        "bed-limit.yml",
                        "redstone-limit.yml",
                        "tile-limit.yml"
                ));
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(limitsPath, p -> !Files.isDirectory(p))) {
            for (Path child : stream) {
                String fileName = child.getFileName().toString();
                if (!fileName.toLowerCase(Locale.ENGLISH).endsWith(".yml")) continue;
                try {
                    Limit limit = Limit.parse(child.toFile());
                    getLogger().info("Loaded limit '" + fileName + "'");
                    limits.addLimit(limit);
                } catch (YamlParseException ex) {
                    getLogger().severe("Limit '" + fileName + "' could not be loaded:");
                    getLogger().severe(ex.getMessage());
                }
            }
        } catch (IOException ex) {
            ex.printStackTrace();
        }
    }

    private void loadCommands() {
        CommandManager<CommandSender> commandManager = createCommandManager();

        // Register parsers
        var parserRegistry = commandManager.parserRegistry();
        parserRegistry.registerParserSupplier(
                TypeToken.get(new TypeToken<Limit>() {
                }.getType()),
                LimitParser::new
        );
        parserRegistry.registerParserSupplier(
                TypeToken.get(new TypeToken<ScanObject<?>[]>() {
                }.getType()),
                ScanObjectArrayParser::new
        );
        parserRegistry.registerParserSupplier(
                TypeToken.get(new TypeToken<CommandScanHistory.Page>() {
                }.getType()),
                ScanHistoryPageParser::new
        );
        parserRegistry.registerParserSupplier(
                TypeToken.get(new TypeToken<World>() {
                }.getType()),
                WorldParser::new
        );

        if (commandManager instanceof BrigadierManagerHolder<?, ?> brigadierHolder && brigadierHolder.hasBrigadierManager()) {
            @SuppressWarnings("unchecked")
            var brigadierManager = ((BrigadierManagerHolder<CommandSender, ?>) brigadierHolder).brigadierManager();
            brigadierManager.registerMapping(
                    new TypeToken<ScanObjectArrayParser<CommandSender>>() {},
                    builder -> {
                        builder.to(_ -> StringArgumentType.greedyString());
                        builder.cloudSuggestions();
                    }
            );
        }

        // Create Annotation Parser
        var annotationParser = new AnnotationParser<>(commandManager, CommandSender.class);

        // Parse commands
        annotationParser.parse(new CommandInsights(this));
        annotationParser.parse(new CommandScan(this));
        annotationParser.parse(new CommandScanCache(this));
        annotationParser.parse(new CommandScanWorld(this));
        annotationParser.parse(new CommandScanRegion(this));
        annotationParser.parse(new CommandScanHistory(this));
        annotationParser.parse(new CommandTeleportChunk(this));
        annotationParser.parse(new CommandCancelScan(this));
    }

    private CommandManager<CommandSender> createCommandManager() {
        if (hasArgumentTypeInfos()) {
            return PaperCommandManager.builder(new CommandSenderMapper())
                    .executionCoordinator(ExecutionCoordinator.asyncCoordinator())
                    .buildOnEnable(this);
        }

        // Minecraft 26.4 removed net.minecraft.commands.synchronization.ArgumentTypeInfos, which
        // cloud-paper 2.0.1 needs for its Brigadier mappings. Use the legacy Bukkit command manager
        // on those servers until cloud supports 26.4 (Incendo/cloud-minecraft#175).
        getLogger().warning("Native Brigadier commands are not available on this server version, using the legacy command manager.");
        var commandManager = LegacyPaperCommandManager.createNative(this, ExecutionCoordinator.asyncCoordinator());
        if (commandManager.hasCapability(CloudBukkitCapabilities.ASYNCHRONOUS_COMPLETION)) {
            commandManager.registerAsynchronousCompletions();
        }
        return commandManager;
    }

    private static boolean hasArgumentTypeInfos() {
        try {
            Class.forName("net.minecraft.commands.synchronization.ArgumentTypeInfos", false, Insights.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException ex) {
            return false;
        }
    }

    @Override
    public Settings getSettings() {
        return settings;
    }

    @Override
    public Messages getMessages() {
        return messages;
    }

    @Override
    public Limits getLimits() {
        return limits;
    }

    @Override
    public AddonManager getAddonManager() {
        return addonManager;
    }

    @Override
    public Notifications getNotifications() {
        return notifications;
    }

    @Override
    public ContainerExecutorService getExecutor() {
        return executor;
    }

    @Override
    public ChunkContainerExecutor getChunkContainerExecutor() {
        return chunkContainerExecutor;
    }

    @Override
    public PlayerList getPlayerList() {
        return playerList;
    }

    @Override
    public WorldStorage getWorldStorage() {
        return worldStorage;
    }

    @Override
    public AddonStorage getAddonStorage() {
        return addonStorage;
    }

    @Override
    public WorldChunkScanTracker getWorldChunkScanTracker() {
        return worldChunkScanTracker;
    }

    @Override
    public AddonScanTracker getAddonScanTracker() {
        return addonScanTracker;
    }

    @Override
    public MetricsManager getMetricsManager() {
        return metricsManager;
    }

    @Override
    public ScanHistory getScanHistory() {
        return scanHistory;
    }

    @Override
    public void reload() {
        if (playerTracker != null) {
            playerTracker.cancel();
        }

        if (settings.CHUNK_SCANS_MODE == Settings.ChunkScanMode.ALWAYS) {
            playerTracker = getServer().getAsyncScheduler().runAtFixedRate(
                    this,
                    scheduledTask -> new PlayerTrackerTask(this).run(),
                    1L,
                    settings.CHUNK_SCANS_PLAYER_TRACKER_INTERVAL_TICKS * 50L,
                    TimeUnit.MILLISECONDS
            );
        }

        if (updateChecker != null) {
            updateChecker.cancel();
        }

        if (settings.UPDATE_CHECKER_ENABLED) {
            updateChecker = getServer().getAsyncScheduler().runAtFixedRate(
                    this,
                    scheduledTask -> new UpdateCheckerTask(this).run(),
                    20 * 50L,
                    20L * settings.UPDATE_CHECKER_INTERVAL_SECONDS * 50L,
                    TimeUnit.MILLISECONDS
            );
        }

        listenerManager.unregister();
        listenerManager.register();

        if (placeholderExpansion == null && isAvailable("PlaceholderAPI")) {
            placeholderExpansion = new InsightsPlaceholderExpansion(this);
            placeholderExpansion.register();
        }
    }
}
