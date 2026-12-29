package game.data.save;

import static util.ExceptionHandling.attempt;

import game.data.LevelData;
import game.data.WorldManager;
import game.data.dimension.Dimension;
import game.data.dimension.DimensionRegistry;
import game.data.maps.MapRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.io.IOUtils;

/**
 * A world folder on disk that can be opened in Minecraft, together with the data that is stored once per world rather
 * than per dimension. Which folder a chunk is written to follows from its {@link Dimension}, so a chunk that is still
 * being processed while the player changes worlds always ends up in the world it came from.
 */
public class WorldSave {
    private final Path root;
    private final String folder;

    // dimensions of this save by the name the server uses for them. Empty for a save that isn't one of several, the
    // dimensions are then the ones in the DimensionRegistry.
    private final Map<String, Dimension> dimensions = new LinkedHashMap<>();

    private LevelData levelData;
    private MapRegistry mapRegistry;
    private DimensionRegistry writtenRegistry;

    WorldSave(Path root, String folder) {
        this.root = root;
        this.folder = folder;
    }

    public Path getRoot() {
        return root;
    }

    /**
     * Name of the world's folder.
     */
    public String getFolder() {
        return folder;
    }

    /**
     * Whether this is the folder the dimension gets if there is no other world with the same name.
     */
    public boolean isFirstChoiceFor(Dimension dimension) {
        boolean partOfMainWorld = Dimension.DEFAULTS.stream().anyMatch(el -> el.getName().equals(dimension.getName()))
            || dimension.getPath().startsWith("dimensions");
        return folder.equals(partOfMainWorld ? WorldSaves.MAIN_FOLDER : WorldSaves.folderName(dimension.getName()));
    }

    synchronized Dimension getDimension(String serverName) {
        return dimensions.get(serverName);
    }

    synchronized void addDimension(String serverName, Dimension dimension) {
        dimensions.put(serverName, dimension);
    }

    /**
     * The dimensions the level.dat has to define. Minecraft always needs the three default ones, whether or not they
     * have been visited.
     */
    public synchronized Collection<Dimension> getLevelDimensions() {
        List<Dimension> res = new ArrayList<>();
        for (Dimension standard : Dimension.DEFAULTS) {
            res.add(dimensions.values().stream()
                .filter(el -> el.getLocalName().equals(standard.getLocalName()))
                .findFirst().orElse(standard));
        }
        dimensions.values().stream()
            .filter(el -> Dimension.DEFAULTS.stream().noneMatch(standard -> standard.getLocalName().equals(el.getLocalName())))
            .forEach(res::add);
        return res;
    }

    public synchronized LevelData getLevelData(WorldManager worldManager) {
        if (levelData == null) {
            levelData = new LevelData(worldManager, this);
        }
        return levelData;
    }

    /**
     * Read level.dat again if it has been read before, as its contents depend on the game version.
     */
    synchronized void reloadLevelData() {
        if (levelData != null) {
            attempt(levelData::load);
        }
    }

    public synchronized MapRegistry getMapRegistry() {
        if (mapRegistry == null) {
            mapRegistry = new MapRegistry(root.resolve("data"));
        }
        return mapRegistry;
    }

    synchronized void saveMaps() {
        if (mapRegistry != null && mapRegistry.hasUnsavedMaps()) {
            attempt(mapRegistry::save);
        }
    }

    public Path getDatapackPath() {
        return root.resolve(Path.of("datapacks", "downloaded", "data"));
    }

    /**
     * Write the dimension types, biomes and dimensions the server told us about as a datapack in the world.
     */
    public synchronized void writeDatapack(DimensionRegistry registry) {
        if (registry != writtenRegistry) {
            writtenRegistry = registry;
            writeDatapack(registry, getLevelDimensions());
        }
    }

    public void writeDatapack(DimensionRegistry registry, Collection<Dimension> dimensions) {
        try {
            Path path = getDatapackPath();
            if (registry.write(path, dimensions)) {
                // we need to copy that pack.mcmeta file from so that Minecraft will recognise the datapack
                try (InputStream in = WorldSave.class.getClassLoader().getResourceAsStream("pack.mcmeta")) {
                    Files.write(path.resolveSibling("pack.mcmeta"), IOUtils.toByteArray(in));
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
            System.err.println("Could not write dimension codec. Custom dimensions may not work properly.");
        }
    }

    @Override
    public String toString() {
        return folder;
    }
}
