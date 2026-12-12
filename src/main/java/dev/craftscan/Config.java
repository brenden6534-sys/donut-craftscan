package dev.craftscan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** User-editable settings, stored in config/craftscan/config.json. */
public class Config {
    /** Minimum profit margin, 0.20 = 20%. */
    public double minMargin = 0.20;
    /** Max crafting steps in a chain (1 = single craft, 3 = e.g. nugget -> ingot -> block -> ...). */
    public int maxDepth = 3;
    /**
     * Minimum speed for inputs you have to source: FAST, LIKELY, UNKNOWN or ANY.
     * FAST = observed delivery rate at or above minItemsPerHour.
     * LIKELY = no rate yet, but its orders are already partly filled.
     */
    public String minInputSpeed = "LIKELY";
    /** Items per hour across all orders for an input to count as FAST. */
    public double minItemsPerHour = 64;
    /** Minimum time between two sightings of an order before a rate is computed. */
    public int minRateMinutes = 10;
    /** LIKELY needs the average delivered/requested ratio of an item's orders to reach this. */
    public double likelyFillRatio = 0.25;
    /** Allow buying inputs from the auction house (lowest unit price seen) as well as via buy orders. */
    public boolean useAuctionHouse = true;
    /** Ignore prices older than this many hours. */
    public double maxDataAgeHours = 24;
    /** How many results /craftscan top prints and the overlay shows. */
    public int topCount = 10;
    /** Draw the results panel next to the orders / auction screens. */
    public boolean overlay = true;

    /** Screen titles (normalised, lower case) that count as the public order list. */
    public List<String> orderTitleContains = new ArrayList<>(List.of("order"));
    /** Titles to skip even if they match above (your own orders, confirm screens). */
    public List<String> orderTitleExcludes = new ArrayList<>(List.of("your", "my order", "confirm", "deliver", "create", "review", "edit"));
    public List<String> auctionTitleContains = new ArrayList<>(List.of("auction", "ah "));
    public List<String> auctionTitleExcludes = new ArrayList<>(List.of("your", "confirm", "sell", "purchase", "buy item"));

    /** Regex with one group for the per-item price on an order. Applied to normalised (lower case) lore lines. */
    public String orderPriceRegex = "\\$\\s*([0-9][0-9,.]*\\s*[kmbt]?)\\s*each";
    /** Regex with two groups: delivered, requested. */
    public String orderDeliveredRegex = "([0-9][0-9,.]*\\s*[kmbt]?)\\s*/\\s*([0-9][0-9,.]*\\s*[kmbt]?)";
    /** The delivered/requested line must contain this word. */
    public String orderDeliveredKeyword = "deliver";
    /** Regex with one group for the price of an auction listing (whole stack). */
    public String auctionPriceRegex = "price[^$]*\\$\\s*([0-9][0-9,.]*\\s*[kmbt]?)";

    private static Path file() {
        return CraftScanClient.dataDir().resolve("config.json");
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static Config load() {
        Path f = file();
        try {
            if (Files.exists(f)) {
                Config c = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Config.class);
                if (c != null) {
                    c.save();
                    return c;
                }
            }
        } catch (Exception e) {
            CraftScanClient.LOG.warn("Could not read craftscan config, using defaults", e);
        }
        Config c = new Config();
        c.save();
        return c;
    }

    public void save() {
        try {
            Files.createDirectories(file().getParent());
            Files.writeString(file(), GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            CraftScanClient.LOG.warn("Could not save craftscan config", e);
        }
    }
}
