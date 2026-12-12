package dev.craftscan;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Loads vanilla crafting and stonecutting recipes straight from the Minecraft jar's data folder,
 * so the recipe list always matches the game version you run.
 */
public final class Recipes {
    public static final class Ing {
        public final List<String> options;
        public final int count;
        Ing(List<String> options, int count) { this.options = options; this.count = count; }
    }

    public static final class Recipe {
        public final String id;
        public final String type;   // "craft" or "stonecut"
        public final String out;
        public final int outCount;
        public final List<Ing> ings;
        Recipe(String id, String type, String out, int outCount, List<Ing> ings) {
            this.id = id; this.type = type; this.out = out; this.outCount = outCount; this.ings = ings;
        }
    }

    /** output item id -> recipes producing it */
    public final Map<String, List<Recipe>> byOutput = new HashMap<>();
    public int total;

    private final Map<String, List<String>> rawTags = new HashMap<>();
    private final Map<String, List<String>> resolvedTags = new HashMap<>();

    public void load() {
        byOutput.clear();
        total = 0;
        ModContainer mc = FabricLoader.getInstance().getModContainer("minecraft").orElse(null);
        if (mc == null) {
            CraftScanClient.LOG.error("craftscan: minecraft container not found, no recipes loaded");
            return;
        }
        for (Path root : mc.getRootPaths()) {
            for (String tagDir : new String[]{"data/minecraft/tags/item", "data/minecraft/tags/items"}) {
                Path dir = root.resolve(tagDir);
                if (Files.isDirectory(dir)) readTags(dir);
            }
        }
        for (Path root : mc.getRootPaths()) {
            for (String recipeDir : new String[]{"data/minecraft/recipe", "data/minecraft/recipes"}) {
                Path dir = root.resolve(recipeDir);
                if (Files.isDirectory(dir)) readRecipes(dir);
            }
        }
        CraftScanClient.LOG.info("craftscan: loaded {} recipes for {} items", total, byOutput.size());
    }

    private void readTags(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                String name = "minecraft:" + rel.substring(0, rel.length() - 5);
                try {
                    JsonObject o = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
                    List<String> vals = new ArrayList<>();
                    for (JsonElement e : o.getAsJsonArray("values")) {
                        if (e.isJsonPrimitive()) vals.add(e.getAsString());
                        else if (e.isJsonObject() && e.getAsJsonObject().has("id")) vals.add(e.getAsJsonObject().get("id").getAsString());
                    }
                    rawTags.put(name, vals);
                } catch (Exception ex) {
                    CraftScanClient.LOG.debug("craftscan: bad tag {}", p, ex);
                }
            });
        } catch (Exception e) {
            CraftScanClient.LOG.warn("craftscan: could not read tags in {}", dir, e);
        }
    }

    private List<String> tag(String name) {
        if (!name.contains(":")) name = "minecraft:" + name;
        List<String> cached = resolvedTags.get(name);
        if (cached != null) return cached;
        Set<String> out = new HashSet<>();
        resolveInto(name, out, new HashSet<>());
        List<String> list = new ArrayList<>(out);
        resolvedTags.put(name, list);
        return list;
    }

    private void resolveInto(String name, Set<String> out, Set<String> seen) {
        if (!seen.add(name)) return;
        List<String> vals = rawTags.get(name);
        if (vals == null) return;
        for (String v : vals) {
            if (v.startsWith("#")) resolveInto(v.substring(1), out, seen);
            else out.add(v.contains(":") ? v : "minecraft:" + v);
        }
    }

    private void readRecipes(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                try {
                    JsonObject o = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
                    Recipe r = parse(p.getFileName().toString().replace(".json", ""), o);
                    if (r != null && !r.ings.isEmpty()) {
                        byOutput.computeIfAbsent(r.out, k -> new ArrayList<>()).add(r);
                        total++;
                    }
                } catch (Exception ex) {
                    CraftScanClient.LOG.debug("craftscan: skipped recipe {}", p, ex);
                }
            });
        } catch (Exception e) {
            CraftScanClient.LOG.warn("craftscan: could not read recipes in {}", dir, e);
        }
    }

    private Recipe parse(String id, JsonObject o) {
        String type = o.has("type") ? o.get("type").getAsString() : "";
        if (!type.contains(":")) type = "minecraft:" + type;
        JsonElement resEl = o.get("result");
        if (resEl == null) return null;
        String out;
        int outCount = 1;
        if (resEl.isJsonPrimitive()) {
            out = resEl.getAsString();
            if (o.has("count")) outCount = o.get("count").getAsInt();
        } else {
            JsonObject res = resEl.getAsJsonObject();
            out = res.has("id") ? res.get("id").getAsString() : res.has("item") ? res.get("item").getAsString() : null;
            if (res.has("count")) outCount = res.get("count").getAsInt();
        }
        if (out == null) return null;
        if (!out.contains(":")) out = "minecraft:" + out;

        // Group identical ingredient slots so "9x gold nugget" is one entry.
        Map<String, Ing> grouped = new LinkedHashMap<>();
        switch (type) {
            case "minecraft:crafting_shaped" -> {
                JsonObject key = o.getAsJsonObject("key");
                Map<Character, List<String>> keyOpts = new HashMap<>();
                for (Map.Entry<String, JsonElement> e : key.entrySet()) keyOpts.put(e.getKey().charAt(0), options(e.getValue()));
                Map<Character, Integer> counts = new LinkedHashMap<>();
                for (JsonElement row : o.getAsJsonArray("pattern")) {
                    for (char c : row.getAsString().toCharArray()) {
                        if (c == ' ') continue;
                        counts.merge(c, 1, Integer::sum);
                    }
                }
                for (Map.Entry<Character, Integer> e : counts.entrySet()) {
                    List<String> opts = keyOpts.get(e.getKey());
                    if (opts == null || opts.isEmpty()) return null;
                    add(grouped, opts, e.getValue());
                }
                return new Recipe(id, "craft", out, outCount, new ArrayList<>(grouped.values()));
            }
            case "minecraft:crafting_shapeless" -> {
                for (JsonElement e : o.getAsJsonArray("ingredients")) {
                    List<String> opts = options(e);
                    if (opts.isEmpty()) return null;
                    add(grouped, opts, 1);
                }
                return new Recipe(id, "craft", out, outCount, new ArrayList<>(grouped.values()));
            }
            case "minecraft:stonecutting" -> {
                List<String> opts = options(o.get("ingredient"));
                if (opts.isEmpty()) return null;
                add(grouped, opts, 1);
                return new Recipe(id, "stonecut", out, outCount, new ArrayList<>(grouped.values()));
            }
            default -> {
                return null;
            }
        }
    }

    private static void add(Map<String, Ing> grouped, List<String> opts, int n) {
        List<String> sorted = new ArrayList<>(opts);
        sorted.sort(null);
        String k = String.join(",", sorted);
        Ing prev = grouped.get(k);
        grouped.put(k, new Ing(sorted, (prev == null ? 0 : prev.count) + n));
    }

    private List<String> options(JsonElement e) {
        List<String> out = new ArrayList<>();
        if (e == null || e.isJsonNull()) return out;
        if (e.isJsonPrimitive()) {
            String s = e.getAsString();
            if (s.startsWith("#")) out.addAll(tag(s.substring(1)));
            else out.add(s.contains(":") ? s : "minecraft:" + s);
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            for (JsonElement x : a) out.addAll(options(x));
        } else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("item")) out.add(o.get("item").getAsString());
            else if (o.has("tag")) out.addAll(tag(o.get("tag").getAsString()));
        }
        return out;
    }
}
