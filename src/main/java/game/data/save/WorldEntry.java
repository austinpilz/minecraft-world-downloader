package game.data.save;

/**
 * One of the server's worlds as stored in worlds.json. Public fields as it's read and written by Gson.
 */
public class WorldEntry {
    /** Name the server uses for the world, e.g. minecraft:overworld or minecraft:survival_nether. */
    public String name;
    /** Folder the world is saved in, next to worlds.json. */
    public String folder;
    /** Path of the dimension within the folder: empty, DIM-1, DIM1 or dimensions/[namespace]/[name]. */
    public String path;
    /** Dimension type the server gave the world, which decides the path above. Null before 1.16. */
    public String type;
    /** Hashed seed the server sends, as text since not every JSON reader can handle 64-bit numbers. Null before 1.15. */
    public String hashedSeed;
    public String firstVisit;
    public String lastVisit;

    boolean hasSeed(Long seed) {
        return seed == null || hashedSeed == null || hashedSeed.equals(seed.toString());
    }

    @Override
    public String toString() {
        return name + " -> " + folder + (path == null || path.isEmpty() ? "" : "/" + path);
    }
}
