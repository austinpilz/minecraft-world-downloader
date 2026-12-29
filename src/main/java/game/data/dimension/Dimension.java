package game.data.dimension;

import com.google.gson.Gson;
import config.Config;
import game.data.save.WorldSave;
import util.PathUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Class to hold both custom and default dimensions. For custom dimensions, it can write a partial definition file.
 * Server does not tell us how the world is generated, but we can use an empty superflat generator which ensures
 * no new chunks are generated.
 * <p>
 * When the server's worlds are saved separately, a dimension also knows which {@link WorldSave} it's a part of. Two
 * worlds with the same name in different saves are different dimensions.
 */
public class Dimension {
    public static final Dimension OVERWORLD = new Dimension("minecraft", "overworld", "minecraft:overworld");
    public static final Dimension NETHER = new Dimension("minecraft", "the_nether", "minecraft:the_nether");
    public static final Dimension END = new Dimension("minecraft", "the_end", "minecraft:the_end");
    public static final List<Dimension> DEFAULTS = Arrays.asList(OVERWORLD, NETHER, END);

    private final String namespace;
    private final String name;
    private volatile String type;

    // null if everything is saved in the output directory itself
    private final WorldSave save;
    private final String path;
    private final int hash;

    Dimension(String namespace, String name, String type) {
        this(namespace, name, type, null, defaultPath(namespace, name));
    }

    Dimension(String namespace, String name) {
        this(namespace, name, null);
    }

    private Dimension(String namespace, String name, String type, WorldSave save, String path) {
        this.namespace = namespace;
        this.name = name;
        this.type = type;
        this.save = save;
        this.path = path;
        // dimensions are part of the key of nearly every map, so the hash is only computed once
        this.hash = Objects.hash(namespace, name, save);
    }

    /**
     * A dimension that is part of one of several saves.
     *
     * @param fullName name the server uses, including the namespace
     * @param path     path of the dimension within the save
     */
    public static Dimension inSave(WorldSave save, String fullName, String type, String path) {
        String[] parts = splitName(fullName);
        if (type == null) {
            // before 1.16 the server only sends which of the default dimensions it is
            type = DEFAULTS.stream().map(Dimension::toString).filter(fullName::equals).findFirst().orElse(null);
        }
        return new Dimension(parts[0], parts[1], type, save, path);
    }

    static Dimension fromName(String fullName) {
        String[] parts = splitName(fullName);
        return new Dimension(parts[0], parts[1]);
    }

    private static String[] splitName(String fullName) {
        int separator = fullName.indexOf(':');
        return separator < 0
            ? new String[] { "minecraft", fullName }
            : new String[] { fullName.substring(0, separator), fullName.substring(separator + 1) };
    }

    /**
     * The save this dimension is part of, or null if there is only one.
     */
    public WorldSave getSave() {
        return save;
    }

    public String getType() {
        if (type == null) { return "minecraft:overworld"; }
        return type;
    }

    /**
     * In pre-1.16 versions the dimension used to be identified by a numeric ID.
     */
    public static Dimension fromId(int id) {
        switch (id) {
            case -1: return NETHER;
            case 1: return END;
            default: return OVERWORLD;
        }
    }

    public static Dimension standardDimensionFromString(String string) {
        switch (string) {
            case "minecraft:the_end": return END;
            case "minecraft:the_nether": return NETHER;
            default: return OVERWORLD;
        }
    }

    /**
     * Path where the dimension should be saved to, within the save it's part of.
     */
    public String getPath() {
        return path;
    }

    /**
     * For custom dimensions the path depends on the name and namespace.
     */
    private static String defaultPath(String namespace, String name) {
        if (namespace.equals("minecraft")) {
            switch (name) {
                case "the_nether": return "DIM-1";
                case "the_end": return "DIM1";
                case "overworld": return "";
            }
            return name;
        }

        return Paths.get("dimensions", namespace, name).toString();
    }

    /**
     * Path of a dimension with the given type in a save of its own. A nether world goes where Minecraft looks for the
     * nether, so that it opens with the right sky and light.
     */
    public static String pathOfType(String type) {
        if (NETHER.type.equals(type)) { return NETHER.path; }
        if (END.type.equals(type)) { return END.path; }
        return OVERWORLD.path;
    }

    /**
     * Folder of the save this dimension is part of.
     */
    public Path getSaveRoot() {
        return save == null ? PathUtils.toPath(Config.getWorldOutputDir()) : save.getRoot();
    }

    /**
     * Folder this dimension is saved in, which holds the region and entities folders.
     */
    public Path getOutputPath() {
        return getSaveRoot().resolve(path);
    }

    /**
     * Name of this dimension in the downloaded world, which is not the name on the server for a world that has a save
     * of its own: it's the overworld, nether or end of that save.
     */
    public String getLocalName() {
        if (save != null) {
            for (Dimension standard : DEFAULTS) {
                if (standard.path.equals(path)) {
                    return standard.toString();
                }
            }
        }
        return toString();
    }

    /**
     * Identifies the dimension in settings. The same as its name, unless another world by that name was there first.
     */
    public String getKey() {
        return save == null || save.isFirstChoiceFor(this) ? toString() : this + "@" + save.getFolder();
    }

    /**
     * Write the dimension data to the dimension directory.
     */
    public void write(Path prefix) throws IOException {
        String[] parts = splitName(getLocalName());
        Path destination = PathUtils.toPath(prefix.toString(), parts[0], "dimension", parts[1] + ".json");
        Files.createDirectories(destination.getParent());

        DimensionDefinition definition = new DimensionDefinition(type);

        Files.write(destination, Collections.singleton(new Gson().toJson(definition)));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Dimension dimension = (Dimension) o;

        return hash == dimension.hash
            && Objects.equals(namespace, dimension.namespace)
            && Objects.equals(name, dimension.name)
            && Objects.equals(save, dimension.save);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return namespace + ":" + name;
    }

    public String getName() {
        return this.toString();
    }

    /**
     * Set the dimension type, which is only known once the player enters the dimension.
     */
    public void updateType(String type) {
        if (type != null) {
            this.type = type;
        }
    }

    public boolean isNether() {
        return NETHER.type.equals(type);
    }
}

/**
 * Class to hold a dimension definition file. We need to be able to modify the type so storing it in a resource file is
 * more hassle than this.
 */
class DimensionDefinition {
    private String type = "minecraft:overworld";
    private final Generator generator = new Generator();

    public DimensionDefinition(String type) {
        if (type != null) {
            this.type = type;
        }
    }

    static class Generator {
        private final String type = "minecraft:flat";
        private final int seed = 0;
        private final Settings settings = new Settings();

        static class Settings {
            private final byte[] layers = new byte[0];
            private final HashMap<String, HashMap> structures;

            public Settings() {
                structures = new HashMap<>();
                structures.put("structures", new HashMap<>());
            }
        }
    }
}
