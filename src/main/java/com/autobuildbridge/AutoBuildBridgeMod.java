package com.autobuildbridge;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    @Override
    public void onInitializeClient() {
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
                        .then(ClientCommandManager.literal("hudstate")
                            .executes(this::hudState))
                        .then(ClientCommandManager.literal("refreshmaterials")
                            .executes(this::refreshMaterialsCommand))
                        .then(ClientCommandManager.literal("prep")
                            .executes(this::prepPathing))
                    .then(ClientCommandManager.literal("scrollup")
                            .executes(this::scrollUp))
                    .then(ClientCommandManager.literal("scrolldown")
                            .executes(this::scrollDown))
            );
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            this.consumeBaritoneMaterialLine(message.getString());
        });

        HudRenderCallback.EVENT.register((drawContext, tickDelta) -> {
            renderHud(drawContext);
        });
    }

    private int start(CommandContext<FabricClientCommandSource> context, int placementIndex) {
        if (placementIndex < 1) {
            context.getSource().sendError(Text.literal(PREFIX + "Placement index must be >= 1"));
            return 0;
        }

        prepPathing(context);
        boolean refreshed = refreshLitematicaMaterials(placementIndex);

        if (!sendBaritoneChatCommand("#litematica " + placementIndex)) {
            context.getSource().sendError(Text.literal(PREFIX + "Failed to send start command to Baritone"));
            return 0;
        }

        activePlacementIndex = placementIndex;
        runState = RunState.RUNNING;
        scrollOffset = 0;
        context.getSource().sendFeedback(Text.literal(PREFIX + "Started build using Litematica placement #" + placementIndex));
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
                PREFIX + "State=" + runState + ", activePlacement=#" + activePlacementIndex + ", usage: /abuild start [placement]"
        ));
        return 1;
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
            context.getSource().sendFeedback(Text.literal(PREFIX + "Refreshed materials from Litematica placement #" + activePlacementIndex + " (" + requiredBlocks.size() + " item types)"));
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
        context.getSource().sendFeedback(Text.literal(PREFIX + "Applied Baritone prep settings (pathing + quiet debug visuals)"));
        return 1;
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

            drawTextCompat(drawContext, mc, "Need / Have (/abuild scrollup|scrolldown)", x0 + 6, y + 20, opaque(0xE0E0E0));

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
                int color = opaque(have >= need ? 0x55FF55 : 0xFF5555);

                String shortName = itemId;
                Identifier parsed = Identifier.tryParse(itemId);
                if (parsed != null) {
                    shortName = parsed.getPath();
                }

                drawTextCompat(drawContext, mc, shortName + "  " + need + "/" + have, x0 + 6, rowY, color);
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

    private boolean refreshLitematicaMaterials(int placementIndex) {
        Map<String, Integer> collected = new LinkedHashMap<>();

        try {
            Object placement = resolvePlacement(placementIndex);
            if (placement == null) {
                return false;
            }

            ensurePlacementPersisted(placement);

            // Preferred path: synchronous material computation from the placement's schematic + enabled sub-regions.
            boolean ok = collectViaMaterialListUtils(placement, collected);

            // Fallback path: existing placement material list object if available.
            if (!ok || collected.isEmpty()) {
                ok = collectViaPlacementMaterialList(placement, collected);
            }

            if (!ok || collected.isEmpty()) {
                return false;
            }

            requiredBlocks.clear();
            requiredBlocks.putAll(collected);
            scrollOffset = 0;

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

                    if (collectFromEntries(entriesObj, out)) {
                        return true;
                    }
                }
            } catch (ClassNotFoundException ignored) {
            }
        }

        return false;
    }

    private boolean collectViaPlacementMaterialList(Object placement, Map<String, Integer> out) throws Exception {
        Object materialList = invokeAnyNoArg(placement, "getMaterialList");
        if (materialList == null) {
            return false;
        }

        Object entriesObj = invokeAnyNoArg(materialList, "getAllMaterials", "getMaterialsAll");
        return collectFromEntries(entriesObj, out);
    }

    private boolean collectFromEntries(Object entriesObj, Map<String, Integer> out) throws Exception {
        if (!(entriesObj instanceof List<?> entries) || entries.isEmpty()) {
            return false;
        }

        for (Object entry : entries) {
            if (entry == null) {
                continue;
            }

            Object stackObj = invokeAnyNoArg(entry, "getStack");
            Object totalObj = invokeAnyNoArg(entry, "getTotalCount", "getCountTotal");

            if (!(stackObj instanceof ItemStack stack) || !(totalObj instanceof Number total)) {
                continue;
            }

            if (stack.isEmpty() || total.longValue() <= 0L) {
                continue;
            }

            Identifier itemId = Registries.ITEM.getId(stack.getItem());
            if (itemId == null) {
                continue;
            }

            addRequired(out, itemId.toString(), total.longValue());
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
