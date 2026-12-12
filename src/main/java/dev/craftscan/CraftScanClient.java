package dev.craftscan;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DonutSMP market scanner. It reads item tooltips in screens you open yourself and never sends chat or
 * commands. The only click it ever makes is the Next Page button, and only with /craftscan autopage on.
 */
public class CraftScanClient implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("craftscan");

    static Config cfg;
    static MarketData market;
    static Recipes recipes;
    static List<Analyzer.Opportunity> results = new ArrayList<>();
    static long lastAnalysis;
    static boolean analysisStale = true;

    private enum Kind { ORDERS, AUCTION, OTHER }

    private static int tick;
    private static String lastSignature = "";
    private static long lastRecord;
    private static long lastSave;
    private static Kind lastKind = Kind.OTHER;
    private static int lastParsed;
    private static final List<String> lastSnapshot = new ArrayList<>();

    private static Pattern orderPrice, orderDelivered, auctionPrice;

    // Auto-paging state (only used when cfg.autoPage is on).
    private static long lastOrdersSeen;
    private static boolean pagingActive;
    private static int pagesTurned;
    private static long lastClick;
    private static long nextDelay;
    private static String clickSignature;
    private static String pagingStatus = "";
    private static final java.util.Random RNG = new java.util.Random();

    public static Path dataDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("craftscan");
    }

    @Override
    public void onInitializeClient() {
        cfg = Config.load();
        compilePatterns();
        market = new MarketData(cfg);
        market.load();
        recipes = new Recipes();
        recipes.load();

        ClientTickEvents.END_CLIENT_TICK.register(CraftScanClient::onTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(c -> market.saveIfDirty());
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
            if (screen instanceof AbstractContainerScreen<?>) {
                ScreenEvents.afterRender(screen).register((s, g, mx, my, delta) -> drawOverlay(s, g));
            }
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommandManager.literal("craftscan")
                        .executes(c -> top(c, cfg.topCount, false))
                        .then(ClientCommandManager.literal("top")
                                .executes(c -> top(c, cfg.topCount, false))
                                .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 50))
                                        .executes(c -> top(c, IntegerArgumentType.getInteger(c, "n"), false))))
                        .then(ClientCommandManager.literal("profit")
                                .executes(c -> top(c, cfg.topCount, true)))
                        .then(ClientCommandManager.literal("item")
                                .then(ClientCommandManager.argument("name", StringArgumentType.greedyString())
                                        .executes(c -> item(c, StringArgumentType.getString(c, "name")))))
                        .then(ClientCommandManager.literal("status").executes(CraftScanClient::status))
                        .then(ClientCommandManager.literal("dump").executes(CraftScanClient::dump))
                        .then(ClientCommandManager.literal("autopage").executes(c -> {
                            cfg.autoPage = !cfg.autoPage;
                            cfg.save();
                            if (cfg.autoPage) {
                                say(c, "Auto-paging ON. Open /orders and it clicks Next Page every ~"
                                        + (cfg.autoPageDelayMs / 1000.0) + "s until the last page or until you close the menu.", ChatFormatting.YELLOW);
                                say(c, "Warning: DonutSMP bans market macros. This can get you banned.", ChatFormatting.RED);
                            } else {
                                say(c, "Auto-paging OFF", ChatFormatting.YELLOW);
                            }
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("overlay").executes(c -> {
                            cfg.overlay = !cfg.overlay;
                            cfg.save();
                            say(c, "Overlay " + (cfg.overlay ? "on" : "off"), ChatFormatting.YELLOW);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("margin")
                                .then(ClientCommandManager.argument("percent", DoubleArgumentType.doubleArg(0, 10000))
                                        .executes(c -> {
                                            cfg.minMargin = DoubleArgumentType.getDouble(c, "percent") / 100.0;
                                            cfg.save();
                                            analysisStale = true;
                                            say(c, "Minimum margin set to " + fmtPct(cfg.minMargin), ChatFormatting.YELLOW);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("speed")
                                .then(ClientCommandManager.argument("level", StringArgumentType.word())
                                        .suggests((c, b) -> {
                                            for (String s : new String[]{"FAST", "LIKELY", "UNKNOWN", "ANY"}) b.suggest(s);
                                            return b.buildFuture();
                                        })
                                        .executes(c -> {
                                            String lvl = StringArgumentType.getString(c, "level").toUpperCase(Locale.ROOT);
                                            if (!List.of("FAST", "LIKELY", "UNKNOWN", "ANY").contains(lvl)) {
                                                say(c, "Use FAST, LIKELY, UNKNOWN or ANY", ChatFormatting.RED);
                                                return 0;
                                            }
                                            cfg.minInputSpeed = lvl;
                                            cfg.save();
                                            analysisStale = true;
                                            say(c, "Inputs must now be at least " + lvl, ChatFormatting.YELLOW);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("reload").executes(c -> {
                            cfg = Config.load();
                            compilePatterns();
                            market = new MarketData(cfg);
                            market.load();
                            recipes.load();
                            analysisStale = true;
                            say(c, "Reloaded config, data and " + recipes.total + " recipes", ChatFormatting.YELLOW);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("clear").executes(c -> {
                            market.clear();
                            market.saveIfDirty();
                            analysisStale = true;
                            say(c, "Cleared all scanned prices", ChatFormatting.YELLOW);
                            return 1;
                        }))
        ));
        LOG.info("craftscan ready: {} recipes", recipes.total);
    }

    private static void compilePatterns() {
        orderPrice = Pattern.compile(cfg.orderPriceRegex, Pattern.CASE_INSENSITIVE);
        orderDelivered = Pattern.compile(cfg.orderDeliveredRegex, Pattern.CASE_INSENSITIVE);
        auctionPrice = Pattern.compile(cfg.auctionPriceRegex, Pattern.CASE_INSENSITIVE);
    }

    // ---------------------------------------------------------------- scanning

    private static Kind classify(String title) {
        if (matches(title, cfg.orderTitleContains) && !matches(title, cfg.orderTitleExcludes)) return Kind.ORDERS;
        if (matches(title, cfg.auctionTitleContains) && !matches(title, cfg.auctionTitleExcludes)) return Kind.AUCTION;
        return Kind.OTHER;
    }

    private static boolean matches(String title, List<String> needles) {
        for (String n : needles) if (!n.isEmpty() && title.contains(n.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    private static void onTick(Minecraft mc) {
        long now = System.currentTimeMillis();
        if (now - lastSave > 30_000) {
            market.saveIfDirty();
            lastSave = now;
        }
        if (++tick % 10 != 0) return;
        Screen screen = mc.screen;
        if (!(screen instanceof AbstractContainerScreen<?> acs)) return;

        String title = TextParse.normalize(acs.getTitle().getString());
        Kind kind = classify(title);

        List<String> snapshot = new ArrayList<>();
        snapshot.add("TITLE: " + acs.getTitle().getString() + "   (normalised: " + title + ", detected as " + kind + ")");
        StringBuilder sig = new StringBuilder(title);
        List<Object[]> stacks = new ArrayList<>();
        for (Slot slot : acs.getMenu().slots) {
            if (slot.container instanceof Inventory) continue;
            ItemStack st = slot.getItem();
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            List<String> lines = new ArrayList<>();
            ItemLore lore = st.get(DataComponents.LORE);
            if (lore != null) for (Component c : lore.lines()) lines.add(c.getString());
            String name = st.getHoverName().getString();
            stacks.add(new Object[]{id, name, lines, st.getCount()});
            sig.append('|').append(id).append(st.getCount()).append(lines.hashCode());
            snapshot.add("slot " + slot.index + ": " + id + " x" + st.getCount() + " name=\"" + name + "\"");
            for (String l : lines) snapshot.add("    " + l + "   =>   " + TextParse.normalize(l));
        }
        lastSnapshot.clear();
        lastSnapshot.addAll(snapshot);
        lastKind = kind;
        if (kind == Kind.OTHER) {
            pagingActive = false;
            return;
        }

        String signature = sig.toString();
        if (kind == Kind.ORDERS) autoPage(mc, acs, signature, now);
        else pagingActive = false;
        // Re-record unchanged pages once a minute so delivery rates keep their timestamps fresh.
        if (signature.equals(lastSignature) && now - lastRecord < 60_000) return;
        lastSignature = signature;
        lastRecord = now;

        int parsed = 0;
        for (Object[] o : stacks) {
            String id = (String) o[0];
            String name = (String) o[1];
            @SuppressWarnings("unchecked") List<String> lines = (List<String>) o[2];
            int count = (Integer) o[3];
            if (kind == Kind.ORDERS) {
                if (parseOrder(id, name, lines, now)) parsed++;
            } else {
                if (parseListing(id, name, lines, count, now)) parsed++;
            }
        }
        lastParsed = parsed;
        if (parsed > 0) analysisStale = true;
    }

    private static boolean parseOrder(String id, String name, List<String> lines, long now) {
        if (cfg.ignoreItems.contains(id)) return false;
        double price = -1, delivered = -1, requested = -1;
        for (String raw : lines) {
            String l = TextParse.normalize(raw);
            if (price < 0) {
                Matcher m = orderPrice.matcher(l);
                if (m.find()) price = TextParse.parseAmount(m.group(1));
            }
            if (delivered < 0 && l.contains(cfg.orderDeliveredKeyword)) {
                Matcher m = orderDelivered.matcher(l);
                if (m.find()) {
                    delivered = TextParse.parseAmount(m.group(1));
                    requested = TextParse.parseAmount(m.group(2));
                }
            }
        }
        if (price <= 0 || delivered < 0 || requested <= 0) return false;
        market.name(id, cleanName(name));
        market.recordOrder(id, price, delivered, requested, now);
        return true;
    }

    private static boolean parseListing(String id, String name, List<String> lines, int count, long now) {
        if (cfg.ignoreItems.contains(id)) return false;
        double price = -1;
        for (String raw : lines) {
            Matcher m = auctionPrice.matcher(TextParse.normalize(raw));
            if (m.find()) {
                price = TextParse.parseAmount(m.group(1));
                break;
            }
        }
        if (price <= 0 || count <= 0) return false;
        market.name(id, cleanName(name));
        market.recordListing(id, price / count, count, now);
        return true;
    }

    // ---------------------------------------------------------------- auto-paging

    /**
     * Clicks the Next Page arrow, and nothing else, once the current page has loaded and the delay has passed.
     * Starts each time an order list is opened with autoPage on; stops on the last page, when the page stops
     * changing, after autoPageMaxPages, or when the menu is closed.
     */
    private static void autoPage(Minecraft mc, AbstractContainerScreen<?> acs, String signature, long now) {
        if (!cfg.autoPage || mc.gameMode == null || mc.player == null) {
            pagingActive = false;
            return;
        }
        boolean newSession = now - lastOrdersSeen > 3000; // menu was closed for a while
        lastOrdersSeen = now;
        if (newSession) {
            pagingActive = true;
            pagesTurned = 0;
            clickSignature = null;
            lastClick = now;
            nextDelay = cfg.autoPageDelayMs + RNG.nextInt(500);
            pagingStatus = "Auto-paging...";
        }
        if (!pagingActive) return;
        if (clickSignature != null) {
            if (signature.equals(clickSignature)) {
                if (now - lastClick > 8000) stopPaging(mc, "page stopped changing, probably the last one");
                return;
            }
            clickSignature = null; // new page loaded
            lastClick = now;      // start the delay from when it loaded
        }
        if (now - lastClick < nextDelay) return;
        if (pagesTurned >= cfg.autoPageMaxPages) {
            stopPaging(mc, "reached " + cfg.autoPageMaxPages + " pages");
            return;
        }
        Slot next = null;
        for (Slot slot : acs.getMenu().slots) {
            if (slot.container instanceof Inventory) continue;
            ItemStack st = slot.getItem();
            if (st.isEmpty()) continue;
            if (TextParse.normalize(st.getHoverName().getString()).contains(cfg.nextPageName)) {
                next = slot;
                break;
            }
        }
        if (next == null) {
            stopPaging(mc, "no Next Page button, last page reached");
            return;
        }
        mc.gameMode.handleInventoryMouseClick(acs.getMenu().containerId, next.index, 0, ClickType.PICKUP, mc.player);
        pagesTurned++;
        lastClick = now;
        clickSignature = signature;
        nextDelay = cfg.autoPageDelayMs + RNG.nextInt(500);
        pagingStatus = "Auto-paging: page " + (pagesTurned + 1) + " (close the menu to stop)";
    }

    private static void stopPaging(Minecraft mc, String why) {
        pagingActive = false;
        pagingStatus = "Auto-paging done: " + pagesTurned + " pages, " + why;
        mc.gui.getChat().addMessage(Component.literal("[Craft Scanner] " + pagingStatus + ". Type /craftscan for results.")
                .withStyle(ChatFormatting.YELLOW));
    }

    private static String cleanName(String name) {
        // Keep vanilla-looking names only. Custom GUI labels would make chat output confusing.
        if (name == null || name.length() > 40 || name.contains("$")) return null;
        return name;
    }

    // ---------------------------------------------------------------- analysis

    static List<Analyzer.Opportunity> results() {
        long now = System.currentTimeMillis();
        if (analysisStale && now - lastAnalysis > 1500) {
            try {
                results = new Analyzer(cfg, market, recipes).run();
            } catch (Exception e) {
                LOG.error("craftscan analysis failed", e);
            }
            lastAnalysis = now;
            analysisStale = false;
        }
        return results;
    }

    private static List<Analyzer.Opportunity> sorted(boolean byProfit) {
        List<Analyzer.Opportunity> r = new ArrayList<>(results());
        if (byProfit) {
            r.sort((a, b) -> Double.compare(potential(b), potential(a)));
        }
        return r;
    }

    /** Profit you could make filling the room left at the top order price. */
    static double potential(Analyzer.Opportunity o) {
        return (o.sellPrice - o.cost) * o.roomAtTop;
    }

    // ---------------------------------------------------------------- overlay

    private static void drawOverlay(Screen s, GuiGraphics g) {
        if (!cfg.overlay || lastKind == Kind.OTHER) return;
        if (!(s instanceof AbstractContainerScreen<?>)) return;
        Font font = Minecraft.getInstance().font;
        List<String> lines = new ArrayList<>();
        lines.add("Craft Scanner  " + market.orderCount() + " orders, " + market.listingCount() + " AH seen");
        if (lastParsed == 0) lines.add("This page: nothing parsed (/craftscan dump)");
        if (cfg.autoPage && lastKind == Kind.ORDERS && !pagingStatus.isEmpty()) lines.add(pagingStatus);
        List<Analyzer.Opportunity> r = results();
        if (r.isEmpty()) lines.add("No chains over " + fmtPct(cfg.minMargin) + " yet. Page through more orders.");
        int n = Math.min(cfg.topCount, r.size());
        for (int i = 0; i < n; i++) {
            Analyzer.Opportunity o = r.get(i);
            lines.add("+" + fmtPct(o.margin) + " " + o.name + " " + TextParse.money(o.sellPrice) + " [" + o.worstInputSpeed + "]");
        }
        int maxW = Math.max(80, s.width / 2 - 100);
        int x = 4, y = 4, w = 0;
        List<String> clipped = new ArrayList<>();
        for (String l : lines) {
            String c = font.plainSubstrByWidth(l, maxW);
            clipped.add(c);
            w = Math.max(w, font.width(c));
        }
        g.fill(x - 2, y - 2, x + w + 2, y + clipped.size() * 10, 0xB0000000);
        for (int i = 0; i < clipped.size(); i++) {
            int color = i == 0 ? 0xFFFFD34D : (clipped.get(i).startsWith("+") ? 0xFF7CFC7C : 0xFFCCCCCC);
            g.drawString(font, clipped.get(i), x, y + i * 10, color);
        }
    }

    // ---------------------------------------------------------------- commands

    private static int top(CommandContext<FabricClientCommandSource> c, int n, boolean byProfit) {
        List<Analyzer.Opportunity> r = sorted(byProfit);
        say(c, "Craft chains over " + fmtPct(cfg.minMargin) + " margin (inputs at least " + cfg.minInputSpeed + "), "
                + (byProfit ? "by total profit:" : "by margin:"), ChatFormatting.GOLD);
        if (r.isEmpty()) {
            say(c, "Nothing yet. Open /orders and page through it (sort by Most Money Per Item helps). "
                    + market.orderCount() + " orders and " + market.listingCount() + " AH listings stored.", ChatFormatting.GRAY);
            return 1;
        }
        for (int i = 0; i < Math.min(n, r.size()); i++) printOpportunity(c, i + 1, r.get(i));
        return 1;
    }

    private static void printOpportunity(CommandContext<FabricClientCommandSource> c, int idx, Analyzer.Opportunity o) {
        MutableComponent head = Component.literal(idx + ". ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("+" + fmtPct(o.margin) + " ").withStyle(ChatFormatting.GREEN))
                .append(Component.literal(o.name).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("  sells " + TextParse.money(o.sellPrice) + " ea, costs " + TextParse.money(o.cost)
                        + ", room " + TextParse.count(o.roomAtTop) + " at top").withStyle(ChatFormatting.GRAY));
        c.getSource().sendFeedback(head);
        c.getSource().sendFeedback(Component.literal("    " + o.path).withStyle(ChatFormatting.DARK_AQUA));
        StringBuilder src = new StringBuilder("    buy: ");
        for (int i = 0; i < o.leaves.size(); i++) {
            Analyzer.Leaf l = o.leaves.get(i);
            if (i > 0) src.append(", ");
            src.append(trimQty(l.qty)).append("x ").append(market.displayName(l.item)).append(' ')
                    .append(l.route.equals("ah") ? "AH " : "order ").append(TextParse.money(l.unitCost))
                    .append(" [").append(l.speed).append(speedDetail(l.item)).append(']');
        }
        c.getSource().sendFeedback(Component.literal(src.toString()).withStyle(ChatFormatting.DARK_GRAY));
    }

    private static String speedDetail(String item) {
        MarketData.ItemStats st = market.buildStats().get(item);
        if (st == null) return "";
        if (st.itemsPerHour >= 0) return " " + TextParse.count(st.itemsPerHour) + "/h";
        return " " + Math.round(st.bestFill * 100) + "% filled";
    }

    private static int item(CommandContext<FabricClientCommandSource> c, String query) {
        String q = query.toLowerCase(Locale.ROOT).trim().replace(' ', '_');
        var stats = market.buildStats();
        int shown = 0;
        for (var e : stats.entrySet()) {
            String id = e.getKey();
            String name = market.displayName(id).toLowerCase(Locale.ROOT).replace(' ', '_');
            if (!id.contains(q) && !name.contains(q)) continue;
            var st = e.getValue();
            say(c, market.displayName(id) + " (" + id + ")", ChatFormatting.GOLD);
            say(c, "  top order " + (st.topOrderPrice > 0 ? TextParse.money(st.topOrderPrice) : "none")
                    + ", room at top " + TextParse.count(st.roomAtTop) + ", total room " + TextParse.count(st.totalRoom)
                    + ", " + st.orderCount + " orders", ChatFormatting.GRAY);
            say(c, "  speed " + st.speed + (st.itemsPerHour >= 0 ? ", " + TextParse.count(st.itemsPerHour) + " delivered/h" : ", rate not measured yet")
                    + ", best fill " + Math.round(st.bestFill * 100) + "%"
                    + (st.ahUnitPrice > 0 ? ", AH low " + TextParse.money(st.ahUnitPrice) + " ea" : ""), ChatFormatting.GRAY);
            var rs = recipes.byOutput.get(id);
            say(c, "  " + (rs == null ? 0 : rs.size()) + " recipes make it", ChatFormatting.GRAY);
            for (Analyzer.Opportunity o : results()) if (o.item.equals(id)) printOpportunity(c, 1, o);
            if (++shown >= 5) break;
        }
        if (shown == 0) say(c, "No scanned data for \"" + query + "\"", ChatFormatting.RED);
        return 1;
    }

    private static int status(CommandContext<FabricClientCommandSource> c) {
        say(c, "Craft Scanner: " + recipes.total + " recipes, " + market.orderCount() + " orders, "
                + market.listingCount() + " AH listings stored. Last screen: " + lastKind + ", parsed " + lastParsed
                + ". Min margin " + fmtPct(cfg.minMargin) + ", inputs at least " + cfg.minInputSpeed
                + ", max chain " + cfg.maxDepth + " crafts.", ChatFormatting.YELLOW);
        return 1;
    }

    private static int dump(CommandContext<FabricClientCommandSource> c) {
        Path f = dataDir().resolve("dump.txt");
        try {
            Files.createDirectories(f.getParent());
            Files.write(f, lastSnapshot, StandardCharsets.UTF_8);
            say(c, "Wrote the last opened container's items and tooltips to " + f.toAbsolutePath(), ChatFormatting.YELLOW);
        } catch (Exception e) {
            say(c, "Could not write dump: " + e.getMessage(), ChatFormatting.RED);
        }
        return 1;
    }

    private static void say(CommandContext<FabricClientCommandSource> c, String msg, ChatFormatting color) {
        c.getSource().sendFeedback(Component.literal(msg).withStyle(color));
    }

    static String fmtPct(double v) {
        return Math.round(v * 100) + "%";
    }

    private static String trimQty(double q) {
        if (Math.abs(q - Math.round(q)) < 1e-6) return String.valueOf(Math.round(q));
        return String.format(Locale.ROOT, "%.2f", q);
    }
}
