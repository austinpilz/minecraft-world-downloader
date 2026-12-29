package game.data.save;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import game.data.dimension.Dimension;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Decides which folder each of the server's worlds is saved in.
 * <p>
 * Normally the output directory holds one folder per world, named after the world, and a worlds.json that remembers
 * which folder belongs to which world. Worlds are recognised by the name and hashed seed the server sends. If separate
 * worlds are turned off, or the output directory already holds a world, everything is saved in the output directory
 * itself.
 */
public class WorldSaves {
    static final String INDEX_FILE = "worlds.json";
    static final String MAIN_FOLDER = "world";

    // things found in the root of a world folder, but never in a folder of world folders
    private static final List<String> WORLD_CONTENTS = List.of(
        "level.dat", "region", "DIM-1", "DIM1", "dimensions", "download-session.json", "image-cache"
    );
    private static final Pattern RESERVED_NAMES = Pattern.compile("(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?");

    private final Path output;
    private final boolean separate;
    private final boolean matchNamesOnly;
    private final boolean foundSingleWorld;

    private final Map<String, WorldSave> saves = new LinkedHashMap<>();
    private final List<WorldEntry> entries = new ArrayList<>();
    // set if worlds.json couldn't be read, so it isn't overwritten without a copy being kept
    private boolean unreadableIndex;

    /**
     * @param output         output directory chosen by the user
     * @param separate       whether to save each world in its own folder
     * @param matchNamesOnly recognise worlds by name only, for servers that send a different seed every time
     */
    public WorldSaves(Path output, boolean separate, boolean matchNamesOnly) {
        this.output = output;
        this.matchNamesOnly = matchNamesOnly;
        this.foundSingleWorld = separate && isSingleWorld(output);
        this.separate = separate && !foundSingleWorld;

        if (this.separate) {
            readIndex();
        }
    }

    /**
     * True if the directory is itself a world, as is the case for downloads made before worlds were saved separately.
     */
    public static boolean isSingleWorld(Path directory) {
        return !Files.exists(directory.resolve(INDEX_FILE))
            && WORLD_CONTENTS.stream().anyMatch(el -> Files.exists(directory.resolve(el)));
    }

    /**
     * Whether each world is saved in its own folder.
     */
    public boolean isSeparate() {
        return separate;
    }

    /**
     * True if worlds would be saved separately, had the output directory not already been a world.
     */
    public boolean foundSingleWorld() {
        return foundSingleWorld;
    }

    /**
     * The save a dimension is part of.
     */
    public WorldSave getSave(Dimension dimension) {
        return dimension.getSave() == null ? getOrCreateSave("") : dimension.getSave();
    }

    private synchronized WorldSave getOrCreateSave(String folder) {
        return saves.computeIfAbsent(folder, el -> el.isEmpty()
            ? new WorldSave(output, output.getFileName() == null ? "" : output.getFileName().toString())
            : new WorldSave(output.resolve(el), el));
    }

    public synchronized Collection<WorldSave> getSaves() {
        return new ArrayList<>(saves.values());
    }

    /**
     * All worlds that have been visited, including in earlier sessions.
     */
    public synchronized List<WorldEntry> getEntries() {
        return new ArrayList<>(entries);
    }

    public synchronized Dimension getDimension(WorldEntry entry) {
        return dimensionOf(entry);
    }

    /**
     * The world to show before joining the server: the one visited last, or the server's main world if there is none.
     */
    public synchronized Dimension getInitialDimension() {
        return entries.stream()
            .filter(el -> el.lastVisit != null)
            .reduce((a, b) -> b.lastVisit.compareTo(a.lastVisit) >= 0 ? b : a)
            .map(this::dimensionOf)
            .orElseGet(() -> Dimension.inSave(getOrCreateSave(MAIN_FOLDER), Dimension.OVERWORLD.getName(), null, ""));
    }

    /**
     * Find the folder of the world the player enters, or pick one if it's a new world.
     *
     * @param serverName name the server gives the world
     * @param type       dimension type of the world, null if not known
     * @param seed       hashed seed of the world, null if the server doesn't send it
     */
    public synchronized Dimension enter(String serverName, String type, Long seed) {
        String name = serverName.contains(":") ? serverName : "minecraft:" + serverName;

        WorldEntry entry = find(name, seed);
        if (entry == null) {
            entry = create(name, type, seed);
            entries.add(entry);
            System.out.println("New world: " + entry);
        }
        if (seed != null && (entry.hashedSeed == null || matchNamesOnly)) {
            entry.hashedSeed = seed.toString();
        }
        if (type != null) {
            entry.type = type;
        }
        entry.lastVisit = now();
        writeIndex();

        Dimension dimension = dimensionOf(entry);
        dimension.updateType(entry.type);
        return dimension;
    }

    private WorldEntry find(String name, Long seed) {
        return entries.stream()
            .filter(el -> el.name.equals(name) && (matchNamesOnly || el.hasSeed(seed)))
            .findFirst().orElse(null);
    }

    private WorldEntry create(String name, String type, Long seed) {
        WorldEntry entry = new WorldEntry();
        entry.name = name;
        entry.type = type;
        entry.hashedSeed = seed == null ? null : seed.toString();
        entry.firstVisit = now();

        String mainFolder = findMainFolder(name, seed);
        Dimension standard = Dimension.DEFAULTS.stream().filter(el -> el.getName().equals(name)).findFirst().orElse(null);
        if (standard != null) {
            entry.folder = mainFolder == null ? uniqueFolder(MAIN_FOLDER) : mainFolder;
            entry.path = standard.getPath();
        } else if (!name.startsWith("minecraft:") && mainFolder != null) {
            // a dimension added by a mod or datapack. It shares its seed with the main world and is a part of it.
            entry.folder = mainFolder;
            entry.path = "dimensions/" + sanitizePath(name);
        } else {
            entry.folder = uniqueFolder(folderName(name));
            entry.path = Dimension.pathOfType(type);
        }
        return entry;
    }

    /**
     * Find the folder that holds the default dimensions (overworld, nether, end) with the given seed, if it doesn't
     * have a dimension with the given name yet.
     */
    private String findMainFolder(String name, Long seed) {
        return entries.stream()
            .filter(el -> Dimension.DEFAULTS.stream().anyMatch(standard -> standard.getName().equals(el.name)))
            .filter(el -> matchNamesOnly || el.hasSeed(seed))
            .map(el -> el.folder)
            .filter(folder -> entries.stream().noneMatch(el -> el.folder.equals(folder) && el.name.equals(name)))
            .findFirst().orElse(null);
    }

    /**
     * Folder name for a world: its name without the default namespace, as Bukkit servers call the folder.
     */
    static String folderName(String name) {
        String folder = name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
        return sanitize(folder.replace(':', '_'));
    }

    /**
     * Replace what can't be used in a file name on Windows.
     */
    static String sanitize(String name) {
        String res = name.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1f]", "_").replaceAll("[. ]+$", "_");
        if (res.isEmpty()) {
            return "_";
        }
        return RESERVED_NAMES.matcher(res.toLowerCase(Locale.ROOT)).matches() ? "_" + res : res;
    }

    private static String sanitizePath(String name) {
        List<String> parts = new ArrayList<>();
        for (String part : name.split("[:/]")) {
            parts.add(sanitize(part));
        }
        return String.join("/", parts);
    }

    private String uniqueFolder(String base) {
        String folder = base;
        for (int i = 2; isTaken(folder); i++) {
            folder = base + "-" + i;
        }
        return folder;
    }

    /**
     * A folder that exists but isn't in worlds.json isn't touched, as there's no telling which world it holds. File
     * systems may not distinguish case.
     */
    private boolean isTaken(String folder) {
        return folder.equalsIgnoreCase(INDEX_FILE)
            || entries.stream().anyMatch(el -> el.folder.equalsIgnoreCase(folder))
            || isSingleWorld(output.resolve(folder));
    }

    private Dimension dimensionOf(WorldEntry entry) {
        WorldSave save = getOrCreateSave(entry.folder);
        Dimension dimension = save.getDimension(entry.name);
        if (dimension == null) {
            dimension = Dimension.inSave(save, entry.name, entry.type, entry.path);
            save.addDimension(entry.name, dimension);
        }
        return dimension;
    }

    public void reloadLevelData() {
        getSaves().forEach(WorldSave::reloadLevelData);
    }

    public void saveMaps() {
        getSaves().forEach(WorldSave::saveMaps);
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private void readIndex() {
        Path file = output.resolve(INDEX_FILE);
        if (!Files.exists(file)) {
            return;
        }

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            WorldIndex index = new Gson().fromJson(reader, WorldIndex.class);
            for (WorldEntry entry : index.worlds) {
                Objects.requireNonNull(entry.name, "world without a name");
                Objects.requireNonNull(entry.folder, "world without a folder");
                entry.path = entry.path == null ? "" : entry.path;
                if (!output.resolve(entry.folder).resolve(entry.path).normalize().startsWith(output.normalize())) {
                    throw new IOException("folder outside of the output directory: " + entry.folder);
                }
                entries.add(entry);
            }
        } catch (IOException | RuntimeException ex) {
            // with the folders not being known, every world gets a new folder rather than ending up in the wrong one
            entries.clear();
            unreadableIndex = true;
            System.err.println("Could not read " + file + ", worlds will be saved in new folders. Reason: " + ex.getMessage());
        }
    }

    /**
     * Written next to the old file first and then moved over it, so a crash while saving doesn't lose the old one.
     */
    private void writeIndex() {
        Path file = output.resolve(INDEX_FILE);
        try {
            Files.createDirectories(output);
            if (unreadableIndex) {
                Files.copy(file, output.resolve(INDEX_FILE + ".unreadable"), StandardCopyOption.REPLACE_EXISTING);
                unreadableIndex = false;
            }

            WorldIndex index = new WorldIndex();
            index.worlds = entries;
            Path temp = output.resolve(INDEX_FILE + ".tmp");
            Files.writeString(temp, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(index));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            System.err.println("Could not write " + file + ". Reason: " + ex.getMessage());
        }
    }

    private static class WorldIndex {
        int version = 1;
        List<WorldEntry> worlds = new ArrayList<>();
    }
}
