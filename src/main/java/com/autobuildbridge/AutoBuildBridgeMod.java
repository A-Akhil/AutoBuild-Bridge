package com.autobuildbridge;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.MinecraftClient;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AutoBuildBridgeMod implements ClientModInitializer {
    private static final String PREFIX = "[AutoBuildBridge] ";
    private static final Pattern MISSING_LINE = Pattern.compile("^(\\d+)x\\s+(.+)$");
    private static final Pattern ITEM_ID_IN_TEXT = Pattern.compile("(minecraft:[a-z0-9_]+)");
    private static final Logger LOGGER = LoggerFactory.getLogger("autobuildbridge");

    private enum RunState {
        IDLE,
        RUNNING,
        PAUSED,
        CANCELLED
    }

    private static RunState runState = RunState.IDLE;
    private static int activePlacementIndex = 1;
    private static boolean parsingMissingList;
    private static int parseMisses;
    private static int scrollOffset;
    private static boolean hudDisabled;
    private static final Map<String, Integer> missingBlocks = new LinkedHashMap<>();
    private static final Map<String, Integer> requiredBlocks = new LinkedHashMap<>();
    private static Method drawTextMethod;
    private static final List<Method> drawTextCandidates = new ArrayList<>();
    private static boolean drawMethodResolved;
    private static boolean hudFailureLogged;
    private static volatile boolean recountInProgress;
    private static final Map<String, RefillPoint> refillPoints = new LinkedHashMap<>();
    private static String chestProfileKey = "global";
    private static final int REFILL_TARGET_LIMIT = 10;
    private static final Map<String, Integer> refillTargets = new LinkedHashMap<>();
    private static int activeContainerSyncId = -1;
    private static String activeContainerChestTag;
    private static long activeContainerFingerprint;
    private static BlockPos lastLookedTaggedChestPos;
    private static long lastLookedTaggedChestAt;
    private static boolean humanizeModeEnabled = false;
    private static boolean orientationStrictMode = true;
    private static final Map<String, BuildSettings> buildSettingsByKey = new LinkedHashMap<>();
    private static String activeBuildSettingsKey;

    private static class RefillPoint {
        String tag;
        String dimension;
        int x;
        int y;
        int z;
        boolean enabled = true;
        int priority = 0;
        long lastScanAt = 0L;
        Map<String, Integer> lastKnownItems = new LinkedHashMap<>();
    }

    private static class BuildSettings {
        boolean humanize = false;
        boolean orientationStrict = true;
        long updatedAt = 0L;
    }

    @Override
    public void onInitializeClient() {
        loadRefillPoints();
        loadBuildSettings();

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("abuild")
                    .then(ClientCommandManager.literal("start")
                            .executes(ctx -> start(ctx, 1))
                            .then(ClientCommandManager.argument("placement", IntegerArgumentType.integer(1))
                                .executes(ctx -> start(ctx, IntegerArgumentType.getInteger(ctx, "placement")))))
                    .then(ClientCommandManager.literal("pause")
                            .executes(this::pause))
                    .then(ClientCommandManager.literal("resume")
                            .executes(this::resume))
                    .then(ClientCommandManager.literal("cancel")
                            .executes(this::cancel))
                    .then(ClientCommandManager.literal("status")
                            .executes(this::status))
                        .then(ClientCommandManager.literal("humanize")
                            .then(ClientCommandManager.argument("enabled", BoolArgumentType.bool())
                                .executes(this::setHumanizeMode))
                            .executes(this::humanizeStatus))
                        .then(ClientCommandManager.literal("orientation")
                            .then(ClientCommandManager.argument("strict", BoolArgumentType.bool())
                                .executes(this::setOrientationMode))
                            .executes(this::orientationStatus))
                        .then(ClientCommandManager.literal("hudstate")
                            .executes(this::hudState))
                        .then(ClientCommandManager.literal("refreshmaterials")
                            .executes(this::refreshMaterialsCommand))
                        .then(ClientCommandManager.literal("prep")
                            .executes(this::prepPathing))
                        .then(ClientCommandManager.literal("chest")
                            .then(ClientCommandManager.literal("add")
                                .then(ClientCommandManager.argument("tag", StringArgumentType.word())
                                    .executes(this::chestAdd)))
                            .then(ClientCommandManager.literal("remove")
                                .then(ClientCommandManager.argument("tag", StringArgumentType.word())
                                    .executes(this::chestRemove)))
                            .then(ClientCommandManager.literal("list")
                                .executes(this::chestList))
                            .then(ClientCommandManager.literal("scan")
                                .then(ClientCommandManager.argument("tag", StringArgumentType.word())
                                    .executes(this::chestScanTag))
                                .then(ClientCommandManager.literal("all")
                                    .executes(this::chestScanAll))))
                    .then(ClientCommandManager.literal("scrollup")
                            .executes(this::scrollUp))
                    .then(ClientCommandManager.literal("scrolldown")
                            .executes(this::scrollDown))
            );
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            this.consumeBaritoneMaterialLine(message.getString());
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);

        HudRenderCallback.EVENT.register((drawContext, tickDelta) -> {
            renderHud(drawContext);
        });
    }

    private void onClientTick(MinecraftClient mc) {
        updateLastLookedTaggedChest(mc);
        autoCaptureOpenedContainer(mc);
    }

    private void updateLastLookedTaggedChest(MinecraftClient mc) {
        if (mc == null || mc.player == null || mc.world == null) {
            return;
        }

        if (mc.player.currentScreenHandler != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) {
            return;
        }

        HitResult hit = mc.crosshairTarget;
        if (!(hit instanceof BlockHitResult bhr) || hit.getType() != HitResult.Type.BLOCK) {
            return;
        }

        BlockPos pos = bhr.getBlockPos();
        RefillPoint point = findRefillPointAt(mc, pos);
        if (point != null) {
            lastLookedTaggedChestPos = pos.toImmutable();
            lastLookedTaggedChestAt = System.currentTimeMillis();
        }
    }

    private void autoCaptureOpenedContainer(MinecraftClient mc) {
        if (mc == null || mc.player == null || mc.world == null) {
            return;
        }

        ensureChestProfileContext();

        ScreenHandler handler = mc.player.currentScreenHandler;
        if (handler == null || handler == mc.player.playerScreenHandler) {
            activeContainerSyncId = -1;
            activeContainerChestTag = null;
            activeContainerFingerprint = 0L;
            return;
        }

        Map<String, Integer> counted = readContainerItemsFromHandler(handler);
        if (counted == null || counted.isEmpty()) {
            return;
        }

        long fingerprint = fingerprintCounts(counted);

        if (handler.syncId != activeContainerSyncId) {
            RefillPoint point = findBestRefillPointForOpenedContainer(mc);
            activeContainerSyncId = handler.syncId;
            activeContainerFingerprint = 0L;

            if (point == null) {
                activeContainerChestTag = null;
                LOGGER.debug("Skipped auto-capture: no recent looked-at tagged chest before opening container");
                return;
            }

            activeContainerChestTag = point.tag;
        }

        if (activeContainerChestTag == null) {
            return;
        }

        if (fingerprint == activeContainerFingerprint) {
            return;
        }

        RefillPoint point = refillPoints.get(activeContainerChestTag);
        if (point == null) {
            activeContainerChestTag = null;
            return;
        }

        point.lastKnownItems.clear();
        point.lastKnownItems.putAll(counted);
        point.lastScanAt = System.currentTimeMillis();
        saveRefillPoints();
        recomputeRefillTargets();

        activeContainerFingerprint = fingerprint;
        LOGGER.info("Auto-captured/updated opened container into chest tag '{}' ({} item types)", point.tag, point.lastKnownItems.size());
    }

    private long fingerprintCounts(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return 0L;
        }

        List<String> keys = new ArrayList<>(counts.keySet());
        Collections.sort(keys);
        long hash = 1469598103934665603L; // FNV-1a 64-bit offset basis

        for (String k : keys) {
            int v = counts.getOrDefault(k, 0);
            String entry = k + "=" + v + ";";
            for (int i = 0; i < entry.length(); i++) {
                hash ^= entry.charAt(i);
                hash *= 1099511628211L;
            }
        }

        return hash;
    }

    private RefillPoint findBestRefillPointForOpenedContainer(MinecraftClient mc) {
        long now = System.currentTimeMillis();
        if (lastLookedTaggedChestPos != null && (now - lastLookedTaggedChestAt) <= 5000L) {
            RefillPoint looked = findRefillPointAt(mc, lastLookedTaggedChestPos);
            if (looked != null) {
                LOGGER.debug("Container capture matched by looked-at chest position: {}", looked.tag);
                return looked;
            }
        }

        return null;
    }

    private RefillPoint findRefillPointAt(MinecraftClient mc, BlockPos pos) {
        if (mc == null || mc.world == null || pos == null) {
            return null;
        }

        String currentDim = mc.world.getRegistryKey().getValue().toString();
        for (RefillPoint point : refillPoints.values()) {
            if (!point.enabled || !currentDim.equals(point.dimension)) {
                continue;
            }
            if (point.x == pos.getX() && point.y == pos.getY() && point.z == pos.getZ()) {
                return point;
            }
        }

        return null;
    }

    private Map<String, Integer> readContainerItemsFromHandler(ScreenHandler handler) {
        try {
            List<Slot> slots = handler.slots;
            if (slots == null || slots.isEmpty()) {
                return null;
            }

            int total = slots.size();
            int containerSlots = Math.max(0, total - 36);
            if (containerSlots <= 0) {
                return null;
            }

            // Only treat chest-like container screens as chest cache sources.
            // This avoids overwriting chest tags from furnaces/anvils/other non-chest GUIs.
            if ((containerSlots % 9) != 0 || containerSlots < 9) {
                return null;
            }

            Map<String, Integer> counts = new LinkedHashMap<>();
            for (int i = 0; i < containerSlots; i++) {
                ItemStack stack = slots.get(i).getStack();
                if (stack == null || stack.isEmpty()) {
                    continue;
                }

                Identifier id = Registries.ITEM.getId(stack.getItem());
                if (id == null) {
                    continue;
                }

                String itemId = id.toString();
                counts.put(itemId, counts.getOrDefault(itemId, 0) + stack.getCount());
            }

            return counts;
        } catch (Throwable t) {
            LOGGER.debug("Failed to read opened container from screen handler", t);
            return null;
        }
    }

    private int start(CommandContext<FabricClientCommandSource> context, int placementIndex) {
        if (placementIndex < 1) {
            context.getSource().sendError(Text.literal(PREFIX + "Placement index must be >= 1"));
            return 0;
        }

        switchToBuildSettingsForPlacement(placementIndex);

        prepPathing(context);
        boolean refreshed = refreshLitematicaMaterials(placementIndex);

        if (!sendBaritoneChatCommand("#litematica " + placementIndex)) {
            context.getSource().sendError(Text.literal(PREFIX + "Failed to send start command to Baritone"));
            return 0;
        }

        activePlacementIndex = placementIndex;
        runState = RunState.RUNNING;
        scrollOffset = 0;
        recomputeRefillTargets();
        context.getSource().sendFeedback(Text.literal(PREFIX + "Started build using Litematica placement #" + placementIndex));
        if (!refillTargets.isEmpty()) {
            context.getSource().sendFeedback(Text.literal(PREFIX + "Prepared top " + refillTargets.size() + " refill targets from current missing items"));
        }
        if (!refreshed) {
            context.getSource().sendFeedback(Text.literal(PREFIX + "Could not read Litematica material list; HUD will fallback to Baritone missing list"));
        }
        return 1;
    }

    private int pause(CommandContext<FabricClientCommandSource> context) {
        if (!sendBaritoneChatCommand("#pause")) {
            context.getSource().sendError(Text.literal(PREFIX + "Failed to send pause command to Baritone"));
            return 0;
        }

        runState = RunState.PAUSED;
        context.getSource().sendFeedback(Text.literal(PREFIX + "Paused"));
        return 1;
    }

    private int resume(CommandContext<FabricClientCommandSource> context) {
        if (!sendBaritoneChatCommand("#resume")) {
            context.getSource().sendError(Text.literal(PREFIX + "Failed to send resume command to Baritone"));
            return 0;
        }

        runState = RunState.RUNNING;
        context.getSource().sendFeedback(Text.literal(PREFIX + "Resumed placement #" + activePlacementIndex));
        return 1;
    }

    private int cancel(CommandContext<FabricClientCommandSource> context) {
        if (!sendBaritoneChatCommand("#cancel")) {
            context.getSource().sendError(Text.literal(PREFIX + "Failed to send cancel command to Baritone"));
            return 0;
        }

        runState = RunState.CANCELLED;
        context.getSource().sendFeedback(Text.literal(PREFIX + "Cancelled run for placement #" + activePlacementIndex));
        return 1;
    }

    private int status(CommandContext<FabricClientCommandSource> context) {
        context.getSource().sendFeedback(Text.literal(
                PREFIX + "State=" + runState + ", activePlacement=#" + activePlacementIndex + ", buildKey=" + (activeBuildSettingsKey == null ? "none" : activeBuildSettingsKey) + ", humanize=" + humanizeModeEnabled + ", orientationStrict=" + orientationStrictMode + ", usage: /abuild start [placement]"
        ));
        return 1;
    }

    private int humanizeStatus(CommandContext<FabricClientCommandSource> context) {
        context.getSource().sendFeedback(Text.literal(PREFIX + "Humanize mode is " + humanizeModeEnabled + ". Use /abuild humanize <true|false>."));
        return 1;
    }

    private int setHumanizeMode(CommandContext<FabricClientCommandSource> context) {
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        humanizeModeEnabled = enabled;

        applyHumanizeProfile(enabled);
        persistActiveBuildSettings();
        context.getSource().sendFeedback(Text.literal(PREFIX + "Humanize mode set to " + enabled));
        return 1;
    }

    private int orientationStatus(CommandContext<FabricClientCommandSource> context) {
        context.getSource().sendFeedback(Text.literal(PREFIX + "Orientation strict mode is " + orientationStrictMode + ". Use /abuild orientation <true|false>."));
        return 1;
    }

    private int setOrientationMode(CommandContext<FabricClientCommandSource> context) {
        boolean strict = BoolArgumentType.getBool(context, "strict");
        orientationStrictMode = strict;
        applyOrientationMode(strict);
        persistActiveBuildSettings();
        context.getSource().sendFeedback(Text.literal(PREFIX + "Orientation strict mode set to " + strict + " (Baritone + Litematica overlay synced)."));
        return 1;
    }

    private void switchToBuildSettingsForPlacement(int placementIndex) {
        String key = null;
        try {
            Object placement = resolvePlacement(placementIndex);
            if (placement != null) {
                key = resolveBuildSettingsKey(placement, placementIndex);
            }
        } catch (Throwable t) {
            LOGGER.debug("Could not resolve placement for build settings, using fallback key", t);
        }

        if (key == null || key.isBlank()) {
            key = "placement-index:" + placementIndex;
        }

        activeBuildSettingsKey = key;
        applySavedBuildSettingsIfPresent(key);
    }

    private String resolveBuildSettingsKey(Object placement, int placementIndex) {
        String placementName = valueAsString(invokeNoThrow(placement, "getName", "getPlacementName", "getDisplayName"));
        String origin = readOriginString(placement);

        String schematicName = "unknown";
        Object schematic = invokeNoThrow(placement, "getSchematic");
        if (schematic != null) {
            Object metadata = invokeNoThrow(schematic, "getMetadata", "getSchematicMetadata");
            String fromMetadata = valueAsString(invokeNoThrow(metadata, "getName", "getDisplayName"));
            if (fromMetadata != null && !fromMetadata.isBlank()) {
                schematicName = fromMetadata;
            } else {
                String direct = valueAsString(invokeNoThrow(schematic, "getName", "getFileName", "getDisplayName"));
                if (direct != null && !direct.isBlank()) {
                    schematicName = direct;
                }
            }
        }

        if (placementName == null || placementName.isBlank()) {
            placementName = "placement-" + placementIndex;
        }

        return "schematic:" + sanitizeSettingsKeyPart(schematicName) + "|placement:" + sanitizeSettingsKeyPart(placementName) + "|origin:" + sanitizeSettingsKeyPart(origin);
    }

    private String readOriginString(Object placement) {
        Object originObj = invokeNoThrow(placement, "getOrigin", "getPosition", "getBlockPos");
        if (originObj == null) {
            return "unknown";
        }

        Number x = valueAsNumber(invokeNoThrow(originObj, "getX", "x"));
        Number y = valueAsNumber(invokeNoThrow(originObj, "getY", "y"));
        Number z = valueAsNumber(invokeNoThrow(originObj, "getZ", "z"));
        if (x == null || y == null || z == null) {
            return "unknown";
        }

        return x.intValue() + "," + y.intValue() + "," + z.intValue();
    }

    private Object invokeNoThrow(Object target, String... methodNames) {
        try {
            return invokeAnyNoArg(target, methodNames);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String valueAsString(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private Number valueAsNumber(Object value) {
        if (value instanceof Number n) {
            return n;
        }
        return null;
    }

    private String sanitizeSettingsKeyPart(String raw) {
        String s = raw == null ? "unknown" : raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return "unknown";
        }
        return s.replaceAll("[^a-z0-9._:-]", "_");
    }

    private void applySavedBuildSettingsIfPresent(String key) {
        BuildSettings settings = buildSettingsByKey.get(key);
        if (settings == null) {
            return;
        }

        humanizeModeEnabled = settings.humanize;
        orientationStrictMode = settings.orientationStrict;
        LOGGER.info("Loaded persisted build settings for key {} (humanize={}, orientationStrict={})", key, humanizeModeEnabled, orientationStrictMode);
    }

    private void persistActiveBuildSettings() {
        if (activeBuildSettingsKey == null || activeBuildSettingsKey.isBlank()) {
            String fallback = "placement-index:" + Math.max(1, activePlacementIndex);
            activeBuildSettingsKey = fallback;
        }

        BuildSettings settings = new BuildSettings();
        settings.humanize = humanizeModeEnabled;
        settings.orientationStrict = orientationStrictMode;
        settings.updatedAt = System.currentTimeMillis();
        buildSettingsByKey.put(activeBuildSettingsKey, settings);
        saveBuildSettings();
    }

    private int hudState(CommandContext<FabricClientCommandSource> context) {
        String drawMethod = drawTextMethod == null ? "unresolved" : drawTextMethod.toGenericString();
        String source = requiredBlocks.isEmpty() ? "baritone-fallback" : "litematica";
        context.getSource().sendFeedback(Text.literal(
            PREFIX + "hudDisabled=" + hudDisabled + ", source=" + source + ", requiredRows=" + requiredBlocks.size() + ", missingRows=" + missingBlocks.size() + ", scrollOffset=" + scrollOffset
        ));
        context.getSource().sendFeedback(Text.literal(PREFIX + "drawMethod=" + drawMethod));
        return 1;
    }

    private int scrollUp(CommandContext<FabricClientCommandSource> context) {
        scrollBy(-1);
        context.getSource().sendFeedback(Text.literal(PREFIX + "Scrolled up"));
        return 1;
    }

    private int scrollDown(CommandContext<FabricClientCommandSource> context) {
        scrollBy(1);
        context.getSource().sendFeedback(Text.literal(PREFIX + "Scrolled down"));
        return 1;
    }

    private int refreshMaterialsCommand(CommandContext<FabricClientCommandSource> context) {
        boolean ok = refreshLitematicaMaterials(activePlacementIndex);
        if (ok) {
            String suffix = recountInProgress ? " (recount scheduled)" : "";
            context.getSource().sendFeedback(Text.literal(PREFIX + "Refreshed materials from Litematica placement #" + activePlacementIndex + " (" + requiredBlocks.size() + " item types)" + suffix));
            recomputeRefillTargets();
            return 1;
        }

        context.getSource().sendError(Text.literal(PREFIX + "Failed to read materials from Litematica placement #" + activePlacementIndex));
        return 0;
    }

    private int prepPathing(CommandContext<FabricClientCommandSource> context) {
        sendBaritoneChatCommand("#set allowParkourPlace true");
        sendBaritoneChatCommand("#set allowPlace true");
        sendBaritoneChatCommand("#set allowSprint true");
        sendBaritoneChatCommand("#set chatDebug false");
        sendBaritoneChatCommand("#set renderPath false");
        sendBaritoneChatCommand("#set renderGoal false");
        applyOrientationMode(orientationStrictMode);

        if (humanizeModeEnabled) {
            applyHumanizeProfile(true);
        }

        context.getSource().sendFeedback(Text.literal(PREFIX + "Applied Baritone prep settings (pathing + quiet debug visuals)"));
        return 1;
    }

    private void applyHumanizeProfile(boolean enabled) {
        if (enabled) {
            sendBaritoneChatCommand("#set allowSprint false");
            sendBaritoneChatCommand("#set sprintAscends false");
            sendBaritoneChatCommand("#set allowParkour false");
            sendBaritoneChatCommand("#set allowParkourPlace false");
            sendBaritoneChatCommand("#set allowDiagonalAscend false");
            sendBaritoneChatCommand("#set allowDiagonalDescend false");
            sendBaritoneChatCommand("#set smoothLook true");
            sendBaritoneChatCommand("#set smoothLookTicks 8");
            sendBaritoneChatCommand("#set rightClickSpeed 6");
            sendBaritoneChatCommand("#set blockBreakSpeed 8");
            sendBaritoneChatCommand("#set ticksBetweenInventoryMoves 2");
            sendBaritoneChatCommand("#set inventoryMoveOnlyIfStationary true");
        } else {
            sendBaritoneChatCommand("#set allowSprint true");
            sendBaritoneChatCommand("#set sprintAscends true");
            sendBaritoneChatCommand("#set allowParkour false");
            sendBaritoneChatCommand("#set allowParkourPlace false");
            sendBaritoneChatCommand("#set allowDiagonalAscend false");
            sendBaritoneChatCommand("#set allowDiagonalDescend false");
            sendBaritoneChatCommand("#set smoothLook false");
            sendBaritoneChatCommand("#set smoothLookTicks 5");
            sendBaritoneChatCommand("#set rightClickSpeed 4");
            sendBaritoneChatCommand("#set blockBreakSpeed 6");
            sendBaritoneChatCommand("#set ticksBetweenInventoryMoves 1");
            sendBaritoneChatCommand("#set inventoryMoveOnlyIfStationary false");
        }
    }

    private void applyOrientationMode(boolean strict) {
        sendBaritoneChatCommand("#set buildIgnoreDirection " + (!strict));

        boolean overlayApplied = applyLitematicaWrongStateOverlay(strict);
        if (!overlayApplied) {
            LOGGER.debug("Could not sync Litematica wrong-state overlay toggle (strict={})", strict);
        }
    }

    private boolean applyLitematicaWrongStateOverlay(boolean enabled) {
        String[] visualClassNames = {
                "litematica.config.Configs$Visuals",
                "fi.dy.masa.litematica.config.Configs$Visuals"
        };

        for (String className : visualClassNames) {
            try {
                Class<?> visualsClass = Class.forName(className);
                Field field = visualsClass.getField("SCHEMATIC_OVERLAY_TYPE_WRONG_STATE");
                Object configObj = field.get(null);
                if (configObj == null) {
                    continue;
                }

                if (!setBooleanConfigValue(configObj, enabled)) {
                    continue;
                }

                triggerLitematicaRendererRefresh();
                return true;
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                LOGGER.debug("Failed to apply Litematica wrong-state overlay setting via {}", className, t);
            }
        }

        return false;
    }

    private boolean setBooleanConfigValue(Object configObj, boolean value) {
        try {
            for (Method method : configObj.getClass().getMethods()) {
                if (!"setBooleanValue".equals(method.getName()) && !"setValue".equals(method.getName())) {
                    continue;
                }

                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && (params[0] == boolean.class || params[0] == Boolean.class)) {
                    method.invoke(configObj, value);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Method getValue = configObj.getClass().getMethod("getBooleanValue");
            Object current = getValue.invoke(configObj);
            if (current instanceof Boolean currentBool) {
                if (currentBool == value) {
                    return true;
                }
                Method toggle = configObj.getClass().getMethod("toggleBooleanValue");
                toggle.invoke(configObj);
                return true;
            }
        } catch (Throwable ignored) {
        }

        return false;
    }

    private void triggerLitematicaRendererRefresh() {
        String[] notifierClassNames = {
                "litematica.world.SchematicWorldRenderingNotifier",
                "fi.dy.masa.litematica.world.SchematicWorldRenderingNotifier"
        };

        for (String className : notifierClassNames) {
            try {
                Class<?> notifierClass = Class.forName(className);
                Field instanceField = notifierClass.getField("INSTANCE");
                Object notifier = instanceField.get(null);
                Method updateAll = notifierClass.getMethod("updateAll");
                updateAll.invoke(notifier);
                return;
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                LOGGER.debug("Failed to refresh Litematica renderer via {}", className, t);
            }
        }
    }

    private int chestAdd(CommandContext<FabricClientCommandSource> context) {
        ensureChestProfileContext();
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.world == null) {
            context.getSource().sendError(Text.literal(PREFIX + "World not ready"));
            return 0;
        }

        String tag = StringArgumentType.getString(context, "tag").trim();
        if (tag.isEmpty()) {
            context.getSource().sendError(Text.literal(PREFIX + "Tag cannot be empty"));
            return 0;
        }

        BlockPos pos = getTargetBlockPos(mc);
        String dim = mc.world.getRegistryKey().getValue().toString();

        RefillPoint point = new RefillPoint();
        point.tag = tag;
        point.dimension = dim;
        point.x = pos.getX();
        point.y = pos.getY();
        point.z = pos.getZ();

        refillPoints.put(tag, point);
        saveRefillPoints();

        context.getSource().sendFeedback(Text.literal(PREFIX + "Saved chest point '" + tag + "' at " + point.x + "," + point.y + "," + point.z + " in " + point.dimension));
        return 1;
    }

    private int chestRemove(CommandContext<FabricClientCommandSource> context) {
        ensureChestProfileContext();
        String tag = StringArgumentType.getString(context, "tag").trim();
        RefillPoint removed = refillPoints.remove(tag);
        if (removed == null) {
            context.getSource().sendError(Text.literal(PREFIX + "No chest point found for tag '" + tag + "'"));
            return 0;
        }

        saveRefillPoints();
        context.getSource().sendFeedback(Text.literal(PREFIX + "Removed chest point '" + tag + "'"));
        return 1;
    }

    private int chestList(CommandContext<FabricClientCommandSource> context) {
        ensureChestProfileContext();
        if (refillPoints.isEmpty()) {
            context.getSource().sendFeedback(Text.literal(PREFIX + "No chest points saved for profile '" + chestProfileKey + "'. Use /abuild chest add <tag> while looking at a chest."));
            return 1;
        }

        context.getSource().sendFeedback(Text.literal(PREFIX + "Chest points for profile '" + chestProfileKey + "' (" + refillPoints.size() + "):"));
        for (RefillPoint point : refillPoints.values()) {
            String summary = summarizePointInventory(point);
            context.getSource().sendFeedback(Text.literal(
                    PREFIX + "- " + point.tag + " @ " + point.x + "," + point.y + "," + point.z + " dim=" + point.dimension + " enabled=" + point.enabled + " priority=" + point.priority + " " + summary
            ));
        }
        return 1;
    }

    private int chestScanTag(CommandContext<FabricClientCommandSource> context) {
        ensureChestProfileContext();
        String tag = StringArgumentType.getString(context, "tag").trim();
        RefillPoint point = refillPoints.get(tag);
        if (point == null) {
            context.getSource().sendError(Text.literal(PREFIX + "No chest point found for tag '" + tag + "'"));
            return 0;
        }

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null) {
            context.getSource().sendError(Text.literal(PREFIX + "World not ready"));
            return 0;
        }

        ScanResult result = scanRefillPoint(mc, point);
        if (result != ScanResult.OK) {
            context.getSource().sendError(Text.literal(PREFIX + "Scan failed for '" + tag + "' (" + result + ")"));
            return 0;
        }

        saveRefillPoints();
        recomputeRefillTargets();
        context.getSource().sendFeedback(Text.literal(PREFIX + "Scanned '" + tag + "': " + summarizePointInventory(point)));
        return 1;
    }

    private int chestScanAll(CommandContext<FabricClientCommandSource> context) {
        ensureChestProfileContext();
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null) {
            context.getSource().sendError(Text.literal(PREFIX + "World not ready"));
            return 0;
        }

        int ok = 0;
        int skippedDim = 0;
        int skippedMissingBlockEntity = 0;
        int skippedUnreadable = 0;
        for (RefillPoint point : refillPoints.values()) {
            ScanResult result = scanRefillPoint(mc, point);
            if (result == ScanResult.OK) {
                ok++;
            } else if (result == ScanResult.DIMENSION_MISMATCH) {
                skippedDim++;
            } else if (result == ScanResult.BLOCK_ENTITY_MISSING) {
                skippedMissingBlockEntity++;
            } else {
                skippedUnreadable++;
            }
        }

        saveRefillPoints();
        recomputeRefillTargets();
        int skipped = skippedDim + skippedMissingBlockEntity + skippedUnreadable;
        context.getSource().sendFeedback(Text.literal(
                PREFIX + "Scan complete: updated=" + ok + ", skipped=" + skipped +
                        " (dim=" + skippedDim + ", missingBE=" + skippedMissingBlockEntity + ", unreadable=" + skippedUnreadable + ")"
        ));
        return ok > 0 ? 1 : 0;
    }

    private enum ScanResult {
        OK,
        DIMENSION_MISMATCH,
        BLOCK_ENTITY_MISSING,
        UNREADABLE_CONTAINER
    }

    private ScanResult scanRefillPoint(MinecraftClient mc, RefillPoint point) {
        String currentDim = mc.world.getRegistryKey().getValue().toString();
        if (!currentDim.equals(point.dimension)) {
            return ScanResult.DIMENSION_MISMATCH;
        }

        BlockPos pos = new BlockPos(point.x, point.y, point.z);
        BlockEntity blockEntity = mc.world.getBlockEntity(pos);
        if (blockEntity == null) {
            return ScanResult.BLOCK_ENTITY_MISSING;
        }

        Map<String, Integer> counted = readContainerItems(blockEntity);
        if (counted == null) {
            return ScanResult.UNREADABLE_CONTAINER;
        }

        point.lastKnownItems.clear();
        point.lastKnownItems.putAll(counted);
        point.lastScanAt = System.currentTimeMillis();
        return ScanResult.OK;
    }

    private Map<String, Integer> readContainerItems(BlockEntity blockEntity) {
        if (blockEntity instanceof Inventory inventory) {
            return readInventory(inventory);
        }

        return readContainerItemsReflective(blockEntity);
    }

    private Map<String, Integer> readInventory(Inventory inventory) {
        try {
            Map<String, Integer> counts = new LinkedHashMap<>();
            int size = inventory.size();

            for (int i = 0; i < size; i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack == null || stack.isEmpty()) {
                    continue;
                }

                Identifier id = Registries.ITEM.getId(stack.getItem());
                if (id == null) {
                    continue;
                }

                String itemId = id.toString();
                counts.put(itemId, counts.getOrDefault(itemId, 0) + stack.getCount());
            }

            return counts;
        } catch (Throwable t) {
            LOGGER.debug("Failed to read inventory via typed API", t);
            return null;
        }
    }

    private Map<String, Integer> readContainerItemsReflective(Object container) {
        try {
            Method sizeMethod = null;
            for (String name : new String[]{"size", "getContainerSize", "getInventorySize"}) {
                try {
                    sizeMethod = container.getClass().getMethod(name);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (sizeMethod == null) {
                return null;
            }

            Method getStackMethod = null;
            for (String name : new String[]{"getStack", "getItem", "getStackInSlot"}) {
                try {
                    getStackMethod = container.getClass().getMethod(name, int.class);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (getStackMethod == null) {
                return null;
            }

            Object sizeObj = sizeMethod.invoke(container);
            if (!(sizeObj instanceof Number sizeNum)) {
                return null;
            }

            int size = sizeNum.intValue();
            Map<String, Integer> counts = new LinkedHashMap<>();

            for (int i = 0; i < size; i++) {
                Object stackObj = getStackMethod.invoke(container, i);
                if (!(stackObj instanceof ItemStack stack) || stack.isEmpty()) {
                    continue;
                }

                Identifier id = Registries.ITEM.getId(stack.getItem());
                if (id == null) {
                    continue;
                }

                String itemId = id.toString();
                counts.put(itemId, counts.getOrDefault(itemId, 0) + stack.getCount());
            }

            return counts;
        } catch (Throwable t) {
            LOGGER.debug("Failed to read container items reflectively", t);
            return null;
        }
    }

    private String summarizePointInventory(RefillPoint point) {
        if (point.lastScanAt <= 0L) {
            return "[not scanned]";
        }

        if (point.lastKnownItems.isEmpty()) {
            return "[scanned: empty]";
        }

        int types = point.lastKnownItems.size();
        int total = 0;
        for (int count : point.lastKnownItems.values()) {
            total += count;
        }

        List<Map.Entry<String, Integer>> rows = new ArrayList<>(point.lastKnownItems.entrySet());
        rows.sort(Collections.reverseOrder(Map.Entry.comparingByValue()));

        StringBuilder sb = new StringBuilder();
        sb.append("[scanned: ").append(types).append(" types, ").append(total).append(" items");
        sb.append(", top: ");

        int limit = Math.min(3, rows.size());
        for (int i = 0; i < limit; i++) {
            Map.Entry<String, Integer> e = rows.get(i);
            String shortName = e.getKey();
            Identifier parsed = Identifier.tryParse(shortName);
            if (parsed != null) {
                shortName = parsed.getPath();
            }
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(shortName).append(" x").append(e.getValue());
        }

        sb.append("]");
        return sb.toString();
    }

    private BlockPos getTargetBlockPos(MinecraftClient mc) {
        HitResult hit = mc.crosshairTarget;
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            return bhr.getBlockPos();
        }

        return mc.player.getBlockPos();
    }

    private Path getChestConfigPath() {
        MinecraftClient mc = MinecraftClient.getInstance();
        Path root = mc != null ? mc.runDirectory.toPath() : Path.of(".");
        return root.resolve("config").resolve("autobuildbridge").resolve("chests.json");
    }

    private Path getBuildSettingsPath() {
        MinecraftClient mc = MinecraftClient.getInstance();
        Path root = mc != null ? mc.runDirectory.toPath() : Path.of(".");
        return root.resolve("config").resolve("autobuildbridge").resolve("build_settings.json");
    }

    private void loadBuildSettings() {
        try {
            Path path = getBuildSettingsPath();
            buildSettingsByKey.clear();
            if (!Files.exists(path)) {
                return;
            }

            String json = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject builds = root.has("builds") && root.get("builds").isJsonObject() ? root.getAsJsonObject("builds") : null;
            if (builds == null) {
                return;
            }

            for (String key : builds.keySet()) {
                if (!builds.get(key).isJsonObject()) {
                    continue;
                }
                JsonObject o = builds.getAsJsonObject(key);
                BuildSettings s = new BuildSettings();
                s.humanize = o.has("humanize") && o.get("humanize").getAsBoolean();
                s.orientationStrict = !o.has("orientationStrict") || o.get("orientationStrict").getAsBoolean();
                s.updatedAt = o.has("updatedAt") ? o.get("updatedAt").getAsLong() : 0L;
                buildSettingsByKey.put(key, s);
            }

            LOGGER.info("Loaded {} persisted build setting profiles", buildSettingsByKey.size());
        } catch (Throwable t) {
            LOGGER.warn("Failed to load persisted build settings", t);
        }
    }

    private void saveBuildSettings() {
        try {
            Path path = getBuildSettingsPath();
            Files.createDirectories(path.getParent());

            JsonObject root = new JsonObject();
            JsonObject builds = new JsonObject();

            for (Map.Entry<String, BuildSettings> e : buildSettingsByKey.entrySet()) {
                BuildSettings s = e.getValue();
                JsonObject o = new JsonObject();
                o.addProperty("humanize", s.humanize);
                o.addProperty("orientationStrict", s.orientationStrict);
                o.addProperty("updatedAt", s.updatedAt);
                builds.add(e.getKey(), o);
            }

            root.add("builds", builds);
            Files.writeString(path, root.toString(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.warn("Failed to save persisted build settings", t);
        }
    }

    private void ensureChestProfileContext() {
        String key = resolveChestProfileKey();
        if (!key.equals(chestProfileKey)) {
            loadRefillPointsForProfile(key);
        }
    }

    private String resolveChestProfileKey() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null) {
            return "global";
        }

        try {
            Object entry = mc.getCurrentServerEntry();
            if (entry != null) {
                Method m = entry.getClass().getMethod("address");
                Object v = m.invoke(entry);
                String addr = v == null ? "unknown" : String.valueOf(v);
                return "mp:" + sanitizeProfileKey(addr);
            }
        } catch (Throwable ignored) {
        }

        try {
            if (mc.getCurrentServerEntry() != null) {
                return "mp:" + sanitizeProfileKey(mc.getCurrentServerEntry().address);
            }
        } catch (Throwable ignored) {
        }

        try {
            if (mc.isInSingleplayer() && mc.getServer() != null) {
                String name = mc.getServer().getSaveProperties().getLevelName();
                if (name != null && !name.isBlank()) {
                    return "sp:" + sanitizeProfileKey(name);
                }
            }
        } catch (Throwable ignored) {
        }

        return "global";
    }

    private String sanitizeProfileKey(String raw) {
        String normalized = raw == null ? "unknown" : raw.toLowerCase(Locale.ROOT).trim();
        if (normalized.isEmpty()) {
            return "unknown";
        }
        return normalized.replaceAll("[^a-z0-9._:-]", "_");
    }

    private void loadRefillPoints() {
        loadRefillPointsForProfile(resolveChestProfileKey());
    }

    private void loadRefillPointsForProfile(String profileKey) {
        try {
            Path path = getChestConfigPath();
            chestProfileKey = profileKey;
            refillPoints.clear();

            if (!Files.exists(path)) {
                return;
            }

            String json = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject profiles = root.has("profiles") && root.get("profiles").isJsonObject() ? root.getAsJsonObject("profiles") : null;
            if (profiles == null || !profiles.has(profileKey) || !profiles.get(profileKey).isJsonObject()) {
                return;
            }

            JsonObject profile = profiles.getAsJsonObject(profileKey);
            JsonArray arr = profile.has("points") && profile.get("points").isJsonArray() ? profile.getAsJsonArray("points") : new JsonArray();

            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject o = arr.get(i).getAsJsonObject();
                if (!o.has("tag") || !o.has("x") || !o.has("y") || !o.has("z") || !o.has("dimension")) {
                    continue;
                }

                RefillPoint point = new RefillPoint();
                point.tag = o.get("tag").getAsString();
                point.x = o.get("x").getAsInt();
                point.y = o.get("y").getAsInt();
                point.z = o.get("z").getAsInt();
                point.dimension = o.get("dimension").getAsString();
                point.enabled = !o.has("enabled") || o.get("enabled").getAsBoolean();
                point.priority = o.has("priority") ? o.get("priority").getAsInt() : 0;
                point.lastScanAt = o.has("lastScanAt") ? o.get("lastScanAt").getAsLong() : 0L;

                if (o.has("items") && o.get("items").isJsonObject()) {
                    JsonObject items = o.getAsJsonObject("items");
                    for (String itemId : items.keySet()) {
                        try {
                            point.lastKnownItems.put(itemId, items.get(itemId).getAsInt());
                        } catch (Throwable ignored) {
                        }
                    }
                }

                refillPoints.put(point.tag, point);
            }

            LOGGER.info("Loaded {} chest refill points for profile {}", refillPoints.size(), chestProfileKey);
        } catch (Throwable t) {
            LOGGER.warn("Failed to load chest refill points", t);
        }
    }

    private void saveRefillPoints() {
        try {
            Path path = getChestConfigPath();
            Files.createDirectories(path.getParent());

            JsonObject root;
            if (Files.exists(path)) {
                String json = Files.readString(path, StandardCharsets.UTF_8);
                root = JsonParser.parseString(json).getAsJsonObject();
            } else {
                root = new JsonObject();
            }

            JsonObject profiles = root.has("profiles") && root.get("profiles").isJsonObject()
                    ? root.getAsJsonObject("profiles")
                    : new JsonObject();

            JsonArray arr = new JsonArray();
            for (RefillPoint point : refillPoints.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("tag", point.tag);
                o.addProperty("x", point.x);
                o.addProperty("y", point.y);
                o.addProperty("z", point.z);
                o.addProperty("dimension", point.dimension);
                o.addProperty("enabled", point.enabled);
                o.addProperty("priority", point.priority);
                o.addProperty("lastScanAt", point.lastScanAt);

                JsonObject items = new JsonObject();
                for (Map.Entry<String, Integer> e : point.lastKnownItems.entrySet()) {
                    items.addProperty(e.getKey(), e.getValue());
                }
                o.add("items", items);
                arr.add(o);
            }

            JsonObject profile = new JsonObject();
            profile.add("points", arr);
            profiles.add(chestProfileKey, profile);
            root.add("profiles", profiles);
            Files.writeString(path, root.toString(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.warn("Failed to save chest refill points", t);
        }
    }

    private boolean sendBaritoneChatCommand(String command) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.player.networkHandler == null) {
            return false;
        }

        mc.player.networkHandler.sendChatMessage(command);
        return true;
    }

    private void consumeBaritoneMaterialLine(String lineRaw) {
        String line = lineRaw == null ? "" : lineRaw.trim();

        if (line.contains("Missing materials for at least:")) {
            missingBlocks.clear();
            parsingMissingList = true;
            parseMisses = 0;
            scrollOffset = 0;
            return;
        }

        if (!parsingMissingList) {
            return;
        }

        Matcher m = MISSING_LINE.matcher(line);
        if (m.find()) {
            int count = Integer.parseInt(m.group(1));
            String blockText = m.group(2);
            String itemId = extractItemId(blockText);
            missingBlocks.put(itemId, count + missingBlocks.getOrDefault(itemId, 0));
            parseMisses = 0;
            return;
        }

        if (line.contains("Unreplaceable liquids") || line.isEmpty()) {
            parsingMissingList = false;
            parseMisses = 0;
            return;
        }

        parseMisses++;
        if (parseMisses >= 2) {
            parsingMissingList = false;
            parseMisses = 0;
        }
    }

    private String extractItemId(String text) {
        Matcher matcher = ITEM_ID_IN_TEXT.matcher(text);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return text;
    }

    private void scrollBy(int delta) {
        int size = requiredBlocks.isEmpty() ? missingBlocks.size() : requiredBlocks.size();
        int max = Math.max(0, size - 8);
        scrollOffset = Math.max(0, Math.min(scrollOffset + delta, max));
    }

    private int countInInventory(String itemId) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null) {
            return 0;
        }

        Identifier wantedId = Identifier.tryParse(itemId);
        if (wantedId == null) {
            return 0;
        }

        int total = 0;
        int size = mc.player.getInventory().size();
        for (int i = 0; i < size; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.isEmpty()) {
                continue;
            }

            Identifier stackId = Registries.ITEM.getId(stack.getItem());
            if (wantedId.equals(stackId)) {
                total += stack.getCount();
            }
        }

        return total;
    }

    private void renderHud(net.minecraft.client.gui.DrawContext drawContext) {
        if (hudDisabled) {
            return;
        }

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.textRenderer == null || mc.getWindow() == null) {
            return;
        }

        try {
            int screenW = mc.getWindow().getScaledWidth();
            int screenH = mc.getWindow().getScaledHeight();

            int panelWidth = 230;
            int x0 = screenW - panelWidth - 8;
            int y0 = screenH - 150;
            int y = Math.max(8, y0);
            String source = requiredBlocks.isEmpty() ? "Baritone" : "Litematica";

            drawContext.fill(x0, y, x0 + panelWidth, y + 142, 0x90000000);
            drawTextCompat(drawContext, mc, "AutoBuild " + runState + "  #" + activePlacementIndex + "  (" + source + ")", x0 + 6, y + 6, opaque(0xFFFFFF));

            Map<String, Integer> dataSource = requiredBlocks.isEmpty() ? missingBlocks : requiredBlocks;
            if (dataSource.isEmpty()) {
                drawTextCompat(drawContext, mc, "Missing list not available yet", x0 + 6, y + 22, opaque(0xAAAAAA));
                drawTextCompat(drawContext, mc, "Run /abuild refreshmaterials", x0 + 6, y + 34, opaque(0x888888));
                return;
            }

            List<Map.Entry<String, Integer>> rows = new ArrayList<>(dataSource.entrySet());
            rows.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> e.getValue()).reversed());

            int visible = 8;
            int maxOffset = Math.max(0, rows.size() - visible);
            if (scrollOffset > maxOffset) {
                scrollOffset = maxOffset;
            }

            drawTextCompat(drawContext, mc, "Need / Have / Chest", x0 + 6, y + 20, opaque(0xE0E0E0));

            int rowY = y + 34;
            for (int i = 0; i < visible; i++) {
                int idx = i + scrollOffset;
                if (idx >= rows.size()) {
                    break;
                }

                Map.Entry<String, Integer> e = rows.get(idx);
                String itemId = e.getKey();
                int need = e.getValue();
                int have = countInInventory(itemId);
                int chest = countInScannedChests(itemId);
                int color = opaque(have >= need ? 0x55FF55 : 0xFF5555);

                String shortName = itemId;
                Identifier parsed = Identifier.tryParse(itemId);
                if (parsed != null) {
                    shortName = parsed.getPath();
                }

                drawTextCompat(drawContext, mc, shortName + "  " + need + "/" + have + "/" + chest, x0 + 6, rowY, color);
                rowY += 13;
            }

            drawTextCompat(drawContext, mc,
                    "Rows " + (scrollOffset + 1) + "-" + Math.min(scrollOffset + visible, rows.size()) + " / " + rows.size(),
                    x0 + 6,
                    y + 126,
                    opaque(0xB0B0B0));
        } catch (Throwable t) {
            if (!hudFailureLogged) {
                LOGGER.error("HUD render failed; disabling HUD for this session", t);
                hudFailureLogged = true;
            }
            hudDisabled = true;
        }
    }

    private void drawTextCompat(net.minecraft.client.gui.DrawContext drawContext, MinecraftClient mc, String text, int x, int y, int color) throws Exception {
        if (!drawMethodResolved) {
            resolveDrawTextMethods(drawContext.getClass());
            drawMethodResolved = true;
        }

        List<Method> methods = new ArrayList<>();
        if (drawTextMethod != null) {
            methods.add(drawTextMethod);
        }
        methods.addAll(drawTextCandidates);

        if (methods.isEmpty()) {
            throw new NoSuchMethodException("No compatible DrawContext text draw method found");
        }

        List<Object> textCandidates = textArgCandidates(text);
        List<Object> xCandidates = Arrays.asList(x, (float) x);
        List<Object> yCandidates = Arrays.asList(y, (float) y);

        Throwable last = null;
        for (Method m : methods) {
            Class<?>[] p = m.getParameterTypes();
            for (Object textArg : textCandidates) {
                if (!isAssignable(p[1], textArg)) {
                    continue;
                }
                for (Object xArg : xCandidates) {
                    if (!isAssignable(p[2], xArg)) {
                        continue;
                    }
                    for (Object yArg : yCandidates) {
                        if (!isAssignable(p[3], yArg)) {
                            continue;
                        }
                        try {
                            if (p.length == 6) {
                                m.invoke(drawContext, mc.textRenderer, textArg, xArg, yArg, color, true);
                            } else {
                                m.invoke(drawContext, mc.textRenderer, textArg, xArg, yArg, color);
                            }
                            drawTextMethod = m;
                            return;
                        } catch (Throwable t) {
                            last = t;
                        }
                    }
                }
            }
        }

        if (last instanceof Exception e) {
            throw e;
        }
        throw new NoSuchMethodException("No compatible DrawContext text draw invocation found");
    }

    private void resolveDrawTextMethods(Class<?> drawContextClass) {
        drawTextCandidates.clear();
        for (Method m : drawContextClass.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 5 && p.length != 6) {
                continue;
            }
            if (p[0].isPrimitive() || p[1].isPrimitive()) {
                continue;
            }
            boolean xOk = p[2] == int.class || p[2] == float.class || p[2] == Integer.class || p[2] == Float.class;
            boolean yOk = p[3] == int.class || p[3] == float.class || p[3] == Integer.class || p[3] == Float.class;
            if (!xOk || !yOk || p[4] != int.class) {
                continue;
            }
            if (p.length == 6 && p[5] != boolean.class) {
                continue;
            }
            if (m.getReturnType() != int.class && m.getReturnType() != void.class) {
                continue;
            }
            m.setAccessible(true);
            drawTextCandidates.add(m);
        }

        if (!drawTextCandidates.isEmpty()) {
            drawTextMethod = drawTextCandidates.get(0);
            LOGGER.info("Resolved {} DrawContext text candidates; first={}", drawTextCandidates.size(), drawTextMethod.toGenericString());
        } else {
            LOGGER.warn("Unable to resolve compatible DrawContext text method; HUD text rendering will fail");
        }
    }

    private List<Object> textArgCandidates(String text) {
        List<Object> out = new ArrayList<>();
        out.add(text);
        Text literal = Text.literal(text);
        out.add(literal);
        try {
            Method asOrderedText = literal.getClass().getMethod("asOrderedText");
            Object ordered = asOrderedText.invoke(literal);
            if (ordered != null) {
                out.add(ordered);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private boolean isAssignable(Class<?> target, Object value) {
        if (value == null) {
            return !target.isPrimitive();
        }
        Class<?> source = value.getClass();
        if (target.isAssignableFrom(source)) {
            return true;
        }
        if ((target == int.class || target == Integer.class) && (source == Integer.class || source == Float.class)) {
            return source == Integer.class;
        }
        if ((target == float.class || target == Float.class) && (source == Integer.class || source == Float.class)) {
            return true;
        }
        if ((target == String.class || CharSequence.class.isAssignableFrom(target)) && source == String.class) {
            return true;
        }
        return false;
    }

    private int opaque(int rgbOrArgb) {
        return rgbOrArgb | 0xFF000000;
    }

    private int countInScannedChests(String itemId) {
        MinecraftClient mc = MinecraftClient.getInstance();
        String currentDim = (mc != null && mc.world != null) ? mc.world.getRegistryKey().getValue().toString() : "";

        int total = 0;
        for (RefillPoint point : refillPoints.values()) {
            if (!point.enabled) {
                continue;
            }
            if (!currentDim.isEmpty() && !currentDim.equals(point.dimension)) {
                continue;
            }
            total += point.lastKnownItems.getOrDefault(itemId, 0);
        }

        return total;
    }

    private void recomputeRefillTargets() {
        refillTargets.clear();

        Map<String, Integer> source = requiredBlocks.isEmpty() ? missingBlocks : requiredBlocks;
        if (source.isEmpty()) {
            return;
        }

        List<Map.Entry<String, Integer>> rows = new ArrayList<>(source.entrySet());
        rows.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> e.getValue()).reversed());

        int added = 0;
        for (Map.Entry<String, Integer> e : rows) {
            if (added >= REFILL_TARGET_LIMIT) {
                break;
            }

            int need = e.getValue();
            int have = countInInventory(e.getKey());
            int shortfall = Math.max(0, need - have);
            if (shortfall <= 0) {
                continue;
            }

            refillTargets.put(e.getKey(), shortfall);
            added++;
        }
    }

    private boolean refreshLitematicaMaterials(int placementIndex) {
        Map<String, Integer> collected = new LinkedHashMap<>();

        try {
            Object placement = resolvePlacement(placementIndex);
            if (placement == null) {
                return false;
            }

            ensurePlacementPersisted(placement);

            // Preferred path: placement recount (world-vs-schematic) and use MISSING counts.
            boolean ok = collectViaPlacementRecount(placement, collected);

            // Fallback path #1: synchronous total computation from schematic.
            if (!ok || collected.isEmpty()) {
                ok = collectViaMaterialListUtils(placement, collected);
            }

            // Fallback path #2: existing placement material list totals.
            if (!ok || collected.isEmpty()) {
                ok = collectViaPlacementMaterialList(placement, collected, false);
            }

            if (!ok || collected.isEmpty()) {
                return false;
            }

            requiredBlocks.clear();
            requiredBlocks.putAll(collected);
            scrollOffset = 0;
            recomputeRefillTargets();

            saveLitematicaDataBestEffort();
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Failed to refresh material list from Litematica", t);
            return false;
        }
    }

    private Object resolvePlacement(int placementIndex) throws Exception {
        Object placementManager = resolvePlacementManager();
        if (placementManager == null) {
            return null;
        }

        Object listObj = invokeAnyNoArg(placementManager, "getAllSchematicPlacements", "getAllSchematicsPlacements");
        if (listObj instanceof List<?> placements && !placements.isEmpty()) {
            int idx = Math.max(1, placementIndex) - 1;
            if (idx >= placements.size()) {
                idx = 0;
            }
            return placements.get(idx);
        }

        return invokeAnyNoArg(placementManager, "getSelectedSchematicPlacement");
    }

    private Object resolvePlacementManager() throws Exception {
        String[] dataManagerClasses = {
                "litematica.data.DataManager",
                "fi.dy.masa.litematica.data.DataManager"
        };

        for (String className : dataManagerClasses) {
            try {
                Class<?> dataManagerClass = Class.forName(className);
                Method m = dataManagerClass.getMethod("getSchematicPlacementManager");
                Object manager = m.invoke(null);
                if (manager != null) {
                    return manager;
                }
            } catch (ClassNotFoundException ignored) {
            }
        }

        return null;
    }

    private boolean collectViaMaterialListUtils(Object placement, Map<String, Integer> out) throws Exception {
        Object schematic = invokeAnyNoArg(placement, "getSchematic");
        if (schematic == null) {
            return false;
        }

        List<String> enabledSubRegions = new ArrayList<>();
        Object subRegionsObj = invokeAnyNoArg(placement, "getEnabledSubRegions");
        if (subRegionsObj instanceof List<?> list) {
            for (Object region : list) {
                if (region == null) {
                    continue;
                }
                Object nameObj = invokeAnyNoArg(region, "getName");
                if (nameObj instanceof String name && !name.isBlank()) {
                    enabledSubRegions.add(name);
                }
            }
        }

        String[] utilsClassNames = {
                "litematica.materials.MaterialListUtils",
                "fi.dy.masa.litematica.materials.MaterialListUtils"
        };

        for (String className : utilsClassNames) {
            try {
                Class<?> utilsClass = Class.forName(className);
                for (Method method : utilsClass.getMethods()) {
                    if (!"createMaterialListFor".equals(method.getName())) {
                        continue;
                    }
                    if ((method.getModifiers() & java.lang.reflect.Modifier.STATIC) == 0) {
                        continue;
                    }

                    Object entriesObj;
                    if (method.getParameterCount() == 2 && method.getParameterTypes()[1].isAssignableFrom(List.class)) {
                        entriesObj = method.invoke(null, schematic, enabledSubRegions);
                    } else if (method.getParameterCount() == 1) {
                        entriesObj = method.invoke(null, schematic);
                    } else {
                        continue;
                    }

                    if (collectFromEntries(entriesObj, out, false)) {
                        return true;
                    }
                }
            } catch (ClassNotFoundException ignored) {
            }
        }

        return false;
    }

    private boolean collectViaPlacementRecount(Object placement, Map<String, Integer> out) throws Exception {
        Object materialList = invokeAnyNoArg(placement, "getMaterialList");
        if (materialList == null) {
            return false;
        }

        hookMaterialListCompletion(materialList);
        invokeAnyNoArg(materialList, "reCreateMaterialList");

        Object entriesObj = invokeAnyNoArg(materialList, "getAllMaterials", "getMaterialsAll");
        return collectFromEntries(entriesObj, out, true);
    }

    private void hookMaterialListCompletion(Object materialList) {
        try {
            Class<?> listenerClass = Class.forName("malilib.listener.TaskCompletionListener");
            Method setCompletion = materialList.getClass().getMethod("setCompletionListener", listenerClass);

            Object listener = Proxy.newProxyInstance(
                    listenerClass.getClassLoader(),
                    new Class<?>[]{listenerClass},
                    (proxy, method, args) -> {
                        if ("onTaskCompleted".equals(method.getName())) {
                            onLitematicaRecountCompleted(materialList);
                        }
                        return null;
                    }
            );

            recountInProgress = true;
            setCompletion.invoke(materialList, listener);
        } catch (Throwable t) {
            LOGGER.debug("Could not hook Litematica material list completion listener", t);
        }
    }

    private void onLitematicaRecountCompleted(Object materialList) {
        try {
            Map<String, Integer> refreshed = new LinkedHashMap<>();
            Object entriesObj = invokeAnyNoArg(materialList, "getAllMaterials", "getMaterialsAll");
            if (collectFromEntries(entriesObj, refreshed, true) && !refreshed.isEmpty()) {
                requiredBlocks.clear();
                requiredBlocks.putAll(refreshed);
                scrollOffset = 0;
                recomputeRefillTargets();
                LOGGER.info("Updated required blocks from Litematica recount ({} item types)", requiredBlocks.size());
            }
        } catch (Throwable t) {
            LOGGER.debug("Failed to process Litematica recount completion", t);
        } finally {
            recountInProgress = false;
        }
    }

    private boolean collectViaPlacementMaterialList(Object placement, Map<String, Integer> out, boolean preferMissing) throws Exception {
        Object materialList = invokeAnyNoArg(placement, "getMaterialList");
        if (materialList == null) {
            return false;
        }

        Object entriesObj = invokeAnyNoArg(materialList, "getAllMaterials", "getMaterialsAll");
        return collectFromEntries(entriesObj, out, preferMissing);
    }

    private boolean collectFromEntries(Object entriesObj, Map<String, Integer> out, boolean useMissingCount) throws Exception {
        if (!(entriesObj instanceof List<?> entries) || entries.isEmpty()) {
            return false;
        }

        for (Object entry : entries) {
            if (entry == null) {
                continue;
            }

            Object stackObj = invokeAnyNoArg(entry, "getStack");
            Object amountObj = useMissingCount
                    ? invokeAnyNoArg(entry, "getMissingCount", "getCountMissing")
                    : invokeAnyNoArg(entry, "getTotalCount", "getCountTotal");

            if (!(stackObj instanceof ItemStack stack) || !(amountObj instanceof Number amount)) {
                continue;
            }

            if (stack.isEmpty() || amount.longValue() <= 0L) {
                continue;
            }

            Identifier itemId = Registries.ITEM.getId(stack.getItem());
            if (itemId == null) {
                continue;
            }

            addRequired(out, itemId.toString(), amount.longValue());
        }

        return !out.isEmpty();
    }

    private void addRequired(Map<String, Integer> out, String itemId, long amount) {
        if (amount <= 0L) {
            return;
        }

        long current = out.getOrDefault(itemId, 0);
        long next = current + amount;
        if (next > Integer.MAX_VALUE) {
            next = Integer.MAX_VALUE;
        }
        out.put(itemId, (int) next);
    }

    private Object invokeAnyNoArg(Object target, String... methodNames) throws Exception {
        if (target == null) {
            return null;
        }

        for (String methodName : methodNames) {
            try {
                Method method = target.getClass().getMethod(methodName);
                return method.invoke(target);
            } catch (NoSuchMethodException ignored) {
            }
        }

        return null;
    }

    private void ensurePlacementPersisted(Object placement) {
        try {
            Method saveFlag = placement.getClass().getMethod("setShouldBeSaved", boolean.class);
            saveFlag.invoke(placement, true);
        } catch (Throwable ignored) {
        }

        try {
            Method saveToFileIfChanged = placement.getClass().getMethod("saveToFileIfChanged");
            saveToFileIfChanged.invoke(placement);
        } catch (Throwable ignored) {
        }
    }

    private void saveLitematicaDataBestEffort() {
        String[] dataManagerClasses = {
                "litematica.data.DataManager",
                "fi.dy.masa.litematica.data.DataManager"
        };

        for (String className : dataManagerClasses) {
            try {
                Class<?> dataManagerClass = Class.forName(className);
                Method save = dataManagerClass.getMethod("save", boolean.class);
                save.invoke(null, false);
                return;
            } catch (Throwable ignored) {
            }
        }
    }
}
