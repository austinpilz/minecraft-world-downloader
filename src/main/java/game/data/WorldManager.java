package game.data;

import static util.ExceptionHandling.attempt;

import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import game.data.chunk.version.Chunk_1_17;
import game.data.dimension.DimensionType;
import gui.ChunkImageState;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import java.util.function.Consumer;
import org.apache.commons.io.FileUtils;

import config.Config;
import config.Version;
import game.data.chunk.Chunk;
import game.data.chunk.ChunkBinary;
import game.data.chunk.ChunkEntities;
import game.data.chunk.ChunkFactory;
import game.data.chunk.IncompleteChunkException;
import game.data.chunk.MissingChunkDetector;
import game.data.chunk.palette.BlockColors;
import game.data.chunk.palette.BlockState;
import game.data.commandblock.CommandBlockManager;
import game.data.container.ContainerManager;
import game.data.coordinates.Coordinate2D;
import game.data.coordinates.Coordinate3D;
import game.data.coordinates.CoordinateDim2D;
import game.data.coordinates.CoordinateDouble3D;
import game.data.dimension.Dimension;
import game.data.dimension.DimensionRegistry;
import game.data.entity.EntityNames;
import game.data.entity.EntityRegistry;
import game.data.maps.MapRegistry;
import game.data.region.McaFile;
import game.data.region.Region;
import game.data.region.RegionStore;
import game.data.save.WorldSave;
import game.data.save.WorldSaves;
import game.data.villagers.VillagerManager;
import gui.GuiManager;
import gui.images.RegionImageHandler;
import packets.DataTypeProvider;
import packets.builder.PacketBuilder;
import proxy.PacketInjector;
import se.llbit.nbt.Tag;
import util.PathUtils;

/**
 * Manage the world, including saving, parsing and updating the GUI.
 */
public class WorldManager {
    private static final int INIT_SAVE_DELAY = 5 * 1000;
    private static final int SAVE_DELAY = 12 * 1000;
    private static WorldManager instance;
    private final WorldSaves worldSaves;
    private final List<Consumer<Tag>> levelDataModifiers = new CopyOnWriteArrayList<>();
    private final Map<CoordinateDim2D, Queue<Runnable>> chunkLoadCallbacks = new ConcurrentHashMap<>();
    private final RegionStore regionStore = new RegionStore();
    // a save pass writes every dimension, only one runs at a time
    private final Object saveLock = new Object();

    private EntityNames entityMap;
    private BlockColors blockColors;

    private boolean markNewChunks;
    private boolean writeChunks;
    private boolean isStarted;
    private volatile boolean isPaused;
    private volatile boolean pausedForWorldSwitch;
    private volatile Long knownWorldSeed;
    private volatile Long pendingWorldSeed;

    private ContainerManager containerManager;
    private CommandBlockManager commandBlockManager;
    private VillagerManager villagerManager;
    private DimensionRegistry dimensionCodec;
    private final RenderDistanceExtender renderDistanceExtender;

    private BiConsumer<CoordinateDouble3D, Double> playerPosListener;
    private final CoordinateDouble3D playerPosition;
    private boolean isBelowGround = false;
    private double playerRotation = 0;
    private volatile Dimension dimension;
    // whether the player has joined a world this session, before that the dimension is the one visited last
    private volatile boolean hasEnteredWorld;
    private final EntityRegistry entityRegistry;
    private final ChunkFactory chunkFactory;

    private ScheduledExecutorService saveService;

    private final MissingChunkDetector missingChunkDetector = new MissingChunkDetector();
    private final SessionStats sessionStats = new SessionStats();
    private final WorldBorderTracker worldBorders = new WorldBorderTracker(RegionImageHandler::worldBorderPath);
    private ScheduledExecutorService missingChunkService;
    // view distance the server told us it uses, 0 if not known yet
    private volatile int serverViewDistance;
    // whether the player's position in the current world has been received, before that it is the one from level.dat or
    // from the previous world
    private volatile boolean playerPositionKnown;
    private boolean reportedMissingChunks;

    public WorldManager() {
        this.isStarted = false;
        this.entityMap = new EntityNames();
        this.entityRegistry = new EntityRegistry(this);
        this.chunkFactory = new ChunkFactory();
        this.worldSaves = new WorldSaves(
            PathUtils.toPath(Config.getWorldOutputDir()), Config.separateWorlds(), Config.matchWorldNamesOnly()
        );
        if (worldSaves.foundSingleWorld()) {
            System.out.println("The output folder already holds a downloaded world, so all worlds are saved in it. Choose "
                + "a different output folder to save each world separately.");
        }

        if (worldSaves.isSeparate()) {
            this.dimension = worldSaves.getInitialDimension();
            this.playerPosition = getLevelData(dimension).getPlayerPosition();
        } else {
            LevelData levelData = worldSaves.getSave(Dimension.OVERWORLD).getLevelData(this);
            this.playerPosition = levelData.getPlayerPosition();
            this.dimension = levelData.getPlayerDimension();
        }
        this.renderDistanceExtender = new RenderDistanceExtender(this);
    }

    public void registerLevelDataModifier(Consumer<Tag> fn) {
        this.levelDataModifiers.add(fn);
    }

    public List<Consumer<Tag>> getLevelDataModifiers() {
        return levelDataModifiers;
    }

    private LevelData getLevelData(Dimension dimension) {
        return worldSaves.getSave(dimension).getLevelData(this);
    }

    /**
     * The folders the server's worlds are saved in.
     */
    public WorldSaves getWorldSaves() {
        return worldSaves;
    }

    /**
     * The dimensions the given world's level.dat should define.
     */
    public Collection<Dimension> getLevelDimensions(WorldSave save) {
        return worldSaves.isSeparate() ? save.getLevelDimensions() : getDimensionRegistry().getDimensions();
    }

    public static WorldManager getInstance() {
        if (instance == null) {
            instance = new WorldManager();
        }
        return instance;
    }

    public static void setInstance(WorldManager worldManager) {
        instance = worldManager;
    }

    public void registerChunkLoadCallback(CoordinateDim2D coordinate, Runnable r) {
        chunkLoadCallbacks.putIfAbsent(coordinate, new ConcurrentLinkedQueue<>());
        chunkLoadCallbacks.get(coordinate).add(r);
    }

    public void deregisterChunkLoadCallback(CoordinateDim2D coordinate, Runnable r) {
        if (chunkLoadCallbacks.containsKey(coordinate)) {
            Queue<Runnable> queue = chunkLoadCallbacks.get(coordinate);
            queue.remove(r);
            if (queue.isEmpty()) {
                chunkLoadCallbacks.remove(coordinate);
            }
        }
    }

    public void updateExtendedRenderDistance(int val) {
        this.renderDistanceExtender.setExtendedDistance(val);
    }

    public Dimension getDimension() {
        return dimension;
    }

    /**
     * Called when the server puts the player in a world, whether by joining, changing worlds or respawning. Everything
     * received after this belongs to that world.
     *
     * @param name name of the world, e.g. minecraft:overworld
     * @param type type of the dimension, or null if not known
     * @param seed hashed seed of the world, or null if the server doesn't send it
     */
    public void enterWorld(String name, DimensionType type, Long seed) {
        Dimension next;
        if (worldSaves.isSeparate()) {
            next = worldSaves.enter(name, type == null || !type.isRegistered() ? null : type.getName(), seed);
        } else {
            next = getDimensionRegistry().getDimension(name);
            if (type != null && type.isRegistered()) {
                next.updateType(type.getName());
            }
        }

        // the height has to be known before the first chunk is parsed
        if (type != null && type.hasHeight()) {
            Chunk_1_17.setWorldHeight(next, type.getDimensionMinHeight(), type.getDimensionMaxHeight());
        }
        writeDatapack(next);

        setDimension(next);
        if (!worldSaves.isSeparate() && seed != null) {
            checkWorldSeed(seed);
        }
        hasEnteredWorld = true;
    }

    private void setDimension(Dimension next) {
        Dimension previous = this.dimension;
        boolean isSame = previous.equals(next);

        // the server starts over with the entities, also if the player respawned in the same world
        closeWorld(previous, !isSame);
        if (isSame) {
            this.dimension = next;
            return;
        }

        playerPositionKnown = false;
        getContainerManager().worldChanged();
        this.dimension = next;
        this.renderDistanceExtender.reset();

        GuiManager.setDimension(next);
        if (worldSaves.isSeparate()) {
            System.out.println("Now saving to " + next.getOutputPath());
            GuiManager.flashStatusMessage("Now saving to " + next.getSave().getFolder());
        }
    }

    private void saveAndUnloadChunks() {
        closeWorld(this.dimension, true);
    }

    /**
     * Save everything received for the world so far, then forget about it. Chunks and entities that are still waiting
     * to be parsed are handled first. Regions are only forgotten once their last chunk is written, so a region can't be
     * read from disk again before that if the player comes straight back.
     *
     * @param unloadChunks false if the player stays in the world, in which case only the entities are forgotten
     */
    private void closeWorld(Dimension dimension, boolean unloadChunks) {
        int entityGeneration = entityRegistry.reset();
        if (saveService == null) {
            entityRegistry.purge(entityGeneration);
            return;
        }

        Coordinate3D position = playerPositionKnown ? getPlayerPosition() : null;
        // before joining, the dimension is just the one that's shown on the map
        boolean saveLevelData = unloadChunks && (hasEnteredWorld || !worldSaves.isSeparate());
        chunkFactory.runOnFactoryThread(() -> {
            if (unloadChunks) {
                regionStore.regions(dimension).forEach(Region::unloadAll);
                GuiManager.closeDimension(dimension);
            }
            attempt(() -> saveService.execute(() -> attempt(() -> {
                if (saveLevelData) {
                    saveLevelData(dimension, position);
                }
                save(true);
                entityRegistry.purge(entityGeneration);
            })));
        });
    }

    private void checkAboveSurface() {
        Coordinate3D discrete = this.playerPosition.discretize();

        Coordinate3D local = discrete.globalToChunkLocal();

        if (dimension.isNether()) {
            isBelowGround = local.getY() < 128;
            return;
        }

        Chunk c = getChunk(discrete.globalToChunk());
        // a chunk that just arrived doesn't have its heights yet
        if (c == null || c.getChunkHeightHandler() == null) {
            return;
        }

        int height = c.getChunkHeightHandler().heightAt(local.getX(), local.getZ()) - 5;
        isBelowGround = local.getY() < height;
    }

    public double getPlayerRotation() {
        return playerRotation;
    }

    public void setPlayerRotation(double playerRotation) {
        this.playerRotation = playerRotation;

        if (this.playerPosListener != null) {
            this.playerPosListener.accept(this.playerPosition, this.playerRotation);
        }
    }

    /**
     * Draw all previously-downloaded chunks in the GUI. Some limits in place
     * @param center center region around which to find neighbouring regions
     */
    public void drawExistingChunks(Coordinate2D center) {
        Collection<McaFile> files = McaFile.getFiles(center, this.dimension, 16).toList();

        for (McaFile file : files) {
            drawRegion(file);
        }
    }

    public void drawExistingRegion(Coordinate2D coords) {
        CoordinateDim2D regionCoordinates = coords.addDimension(this.dimension);
        drawRegion(new McaFile(regionCoordinates));
    }

    /**
     * Draw a region from a given MCA file. We can't just load them all and immediately draw them to
     * the GUI, as the shading requires that we look at neighbouring chunks. We first add them all
     * to the world manager, then draw them, and then delete them. This is more work but ensures
     * proper shading on all chunks.
     * @return the number of chunks drawn
     */
    private void drawRegion(McaFile file) {
        GuiManager.resetRegion(file.getRegionLocation());
        Map<CoordinateDim2D, Chunk> chunks = file.getParsedChunks(this.dimension);

        // add all chunks to the WorldManager if it doesn't have them yet
        Set<CoordinateDim2D> toDelete = new HashSet<>();
        for (Map.Entry<CoordinateDim2D, Chunk> entry : chunks.entrySet()) {
            CoordinateDim2D coord = entry.getKey();
            Chunk chunk = entry.getValue();
            Chunk existing = getChunk(coord);
            if (existing == null) {
                toDelete.add(coord);
                loadChunk(chunk, false, false);
            } else {
                existing.getChunkImageFactory().requestImage();
            }
        }

        // draw to GUI
        chunks.forEach(GuiManager::setChunkLoaded);

        // delete the newly added chunks
        toDelete.forEach(this::unloadChunk);
    }

    /**
     * Set the config variables for the save service.
     */
    public void setWorldManagerVariables(boolean markNewChunks, Boolean writeChunks) {
        this.markNewChunks = markNewChunks;
        this.writeChunks = writeChunks;
    }

    /**
     * Start the periodic saving service.
     */
    public void startSaveService() {
        if (isStarted) {
            return;
        }
        isStarted = true;

        this.start();
    }

    /**
     * Add a parsed chunk to the correct region.
     *
     * @param chunk the chunk
     */
    public void loadChunk(Chunk chunk, boolean drawInGui, boolean overrideExisting) {
        if (!drawInGui || writeChunks) {
            CoordinateDim2D regionCoordinates = chunk.location.chunkToDimRegion();

            regionStore.withRegion(regionCoordinates, r -> r.addChunk(chunk.location, chunk, overrideExisting));
        }

        if (drawInGui) {
            // draw the chunk once its been parsed
            chunk.whenParsed(() -> GuiManager.setChunkLoaded(chunk.location, chunk));
        }

        // chunks from the previous world may still be coming in after the player changed worlds
        if (chunk.location.getDimension().equals(dimension)) {
            this.renderDistanceExtender.notifyLoaded(chunk.location.stripDimension());
        }
    }

    public void chunkLoadedCallback(Chunk c) {
        // run callbacks
        Queue<Runnable> callbacks = chunkLoadCallbacks.remove(c.location);
        if (callbacks != null) {
            while (!callbacks.isEmpty()) {
                callbacks.remove().run();
            }
        }
    }

    /**
     * Get a chunk from the region its in.
     *
     * @param coordinate the global chunk coordinates
     * @return the chunk
     */
    public Chunk getChunk(CoordinateDim2D coordinate) {
        Region region = regionStore.get(coordinate.chunkToDimRegion());
        return region == null ? null : region.getChunk(coordinate);
    }

    public Chunk getChunk(Coordinate2D coords) {
        return getChunk(coords.addDimension(this.dimension));
    }

    public void unloadChunk(CoordinateDim2D coordinate) {
        chunkFactory.unloadChunk(coordinate);

        CoordinateDim2D regionCoordinate = coordinate.chunkToDimRegion();
        Region r = regionStore.get(regionCoordinate);
        if (r != null) {
            r.removeChunk(coordinate);
            regionStore.removeIfEmpty(regionCoordinate);
        }
        this.renderDistanceExtender.notifyUnloaded(coordinate.stripDimension());
    }

    public BlockState blockStateAt(Coordinate3D coordinate3D) {
        Chunk c = this.getChunk(coordinate3D.globalToChunk().addDimension(this.dimension));

        if (c == null) {
            return null;
        }

        Coordinate3D pos = coordinate3D.withinChunk();
        return c.getBlockStateAt(pos);
    }

    public EntityNames getEntityMap() {
        return entityMap;
    }

    public void setEntityMap(EntityNames names) {
        entityMap = names;
    }

    public BlockColors getBlockColors() {
        if (blockColors == null) {
            blockColors = BlockColors.create();
        }
        return blockColors;
    }


    public boolean markNewChunks() {
        return markNewChunks;
    }


    /**
     * Mark a chunk and it's region as having unsaved changes.
     */
    public void touchChunk(ChunkEntities c) {
        c.touch();
        Region region = regionStore.get(c.getLocation().chunkToDimRegion());
        if (region != null) {
            region.touch();
        }
    }

    public DimensionRegistry getDimensionRegistry() {
        if (dimensionCodec == null) {
            this.dimensionCodec = DimensionRegistry.empty();
        }
        return dimensionCodec;
    }

    /**
     * Set the dimension registry, used to store information about the dimensions that this server supports.
     */
    public void setDimensionRegistry(DimensionRegistry registry) {
        dimensionCodec = registry;

        // We can immediately try to write the dimension data to the proper directory. When worlds are saved separately,
        // we don't know which one the player will be in yet.
        if (!worldSaves.isSeparate()) {
            worldSaves.getSave(Dimension.OVERWORLD).writeDatapack(registry, registry.getDimensions());
        }
    }

    /**
     * Write the dimension data of the world the player enters.
     */
    private void writeDatapack(Dimension dimension) {
        // from 1.20.5 the server doesn't send the contents of the registry, unless the client asks for it
        if (Config.versionReporter().isAtLeast(Version.V1_20_6) || !Config.versionReporter().isAtLeast(Version.V1_16)) {
            return;
        }

        DimensionRegistry registry = getDimensionRegistry();
        WorldSave save = worldSaves.getSave(dimension);
        Runnable write = () -> attempt(() -> {
            if (worldSaves.isSeparate()) {
                save.writeDatapack(registry);
            }
            // the type of a dimension is only known once the player has been there
            dimension.write(save.getDatapackPath());
        });

        // these are quite some files, so don't hold up the server's packets if possible
        if (saveService == null) {
            write.run();
        } else {
            attempt(() -> saveService.execute(write));
        }
    }

    /**
     * Periodically save the world.
     */
    public void start() {
        ThreadFactory namedThreadFactory = r -> new Thread(r, "World Save Service");
        saveService = Executors.newScheduledThreadPool(1, namedThreadFactory);
        saveService.scheduleWithFixedDelay(() -> attempt(this::save), INIT_SAVE_DELAY, SAVE_DELAY, TimeUnit.MILLISECONDS);
    }

    /**
     * Write the chunks of every dimension.
     *
     * @param flush also write chunks while saving is paused. Used when chunks are unloaded: they were all received
     *              before the pause, as chunks are dropped on arrival while paused.
     */
    private void save(boolean flush) {
        attempt(this::checkAboveSurface);

        if (!writeChunks || (isPaused && !flush)) {
            return;
        }

        synchronized (saveLock) {
            if (!worldSaves.isSeparate() || hasEnteredWorld) {
                saveLevelData(dimension, playerPositionKnown || !worldSaves.isSeparate() ? getPlayerPosition() : null);
            }
            worldSaves.saveMaps();

            for (Dimension dimension : List.copyOf(regionStore.dimensions())) {
                Collection<Coordinate2D> players = playerChunks(dimension);
                for (Region region : regionStore.regions(dimension)) {
                    attempt(() -> region.save(players));
                    regionStore.removeIfEmpty(region.getRegionCoordinates());
                }
            }
        }

        // No System.gc() here: saving runs every 12 seconds, and forcing a full, stop-the-world collection of a heap
        // that can be many GB each time also froze the map while it ran. The garbage collector frees the saved chunks
        // on its own.
    }

    /**
     * Save the level.dat of the world the given dimension is part of. It holds the player's position, which may be in a
     * different world while paused.
     */
    private void saveLevelData(Dimension dimension, Coordinate3D position) {
        if (writeChunks && !isPaused) {
            attempt(() -> getLevelData(dimension).save(dimension, position));
            attempt(getMapRegistry(dimension)::save);
        }
    }

    /**
     * Chunk positions of the players in the given dimension, chunks far from all of them are unloaded once saved. Null
     * if the player just arrived and their position isn't known yet.
     */
    private Collection<Coordinate2D> playerChunks(Dimension dimension) {
        if (!dimension.equals(this.dimension)) {
            return List.of();
        }
        if (!playerPositionKnown) {
            return null;
        }
        return List.of(getPlayerPosition().globalToChunk());
    }

    /**
     * Save the world. Will tell all regions to save their chunks. Does nothing while saving is paused.
     */
    public void save() {
        save(false);
    }

    /**
     * Save the world when exiting, including chunks received before saving was paused.
     */
    public void flush() {
        save(true);
    }

    public ContainerManager getContainerManager() {
        if (containerManager == null) {
            containerManager = new ContainerManager();
        }
        return containerManager;
    }
    
    public CommandBlockManager getCommandBlockManager() {
        if (commandBlockManager == null) {
            commandBlockManager = new CommandBlockManager();
        }
        return commandBlockManager;
    }
    
    public VillagerManager getVillagerManager() {
        if (villagerManager == null) {
            villagerManager = new VillagerManager();
        }
        return villagerManager;
    }

    public void pauseSaving() {
        isPaused = true;
        sessionStats.endSession();
        System.out.println("Pausing");
    }

    public void resumeSaving() {
        if (pausedForWorldSwitch && pendingWorldSeed != null) {
            knownWorldSeed = pendingWorldSeed;
            writeWorldSeedMarker(pendingWorldSeed);
            pendingWorldSeed = null;
        }
        isPaused = false;
        pausedForWorldSwitch = false;
        sessionStats.startSession();
        System.out.println("Resuming");
    }

    public boolean isPausedForWorldSwitch() {
        return pausedForWorldSwitch;
    }

    /**
     * Compare the world's hashed seed (read from a Login/Respawn packet) against the seed we last saw for this
     * output directory. A mismatch means the player has been moved to a different world without the connection
     * ever dropping (e.g. a hub/network server) - pause saving so the new world's chunks can't get merged into
     * the old world's data at colliding coordinates, until the user confirms they want to keep saving here.
     */
    public void checkWorldSeed(long seed) {
        if (knownWorldSeed == null) {
            knownWorldSeed = readWorldSeedMarker();
        }

        if (knownWorldSeed == null) {
            knownWorldSeed = seed;
            writeWorldSeedMarker(seed);
            return;
        }

        if (knownWorldSeed == seed || (pausedForWorldSwitch && pendingWorldSeed != null && pendingWorldSeed == seed)) {
            return;
        }

        pendingWorldSeed = seed;
        saveAndUnloadChunks();
        isPaused = true;
        pausedForWorldSwitch = true;
        sessionStats.endSession();
        System.out.println("Auto-paused: a different world was detected");
        GuiManager.setStatusMessage("");
    }

    private Path worldSeedMarkerPath() {
        return PathUtils.toPath(Config.getWorldOutputDir(), "download-session.json");
    }

    private Long readWorldSeedMarker() {
        try {
            File file = worldSeedMarkerPath().toFile();
            if (!file.exists()) {
                return null;
            }
            WorldSeedMarker marker = new GsonBuilder().create()
                .fromJson(new JsonReader(new FileReader(file)), WorldSeedMarker.class);
            return marker == null ? null : marker.seed;
        } catch (Exception ex) {
            ex.printStackTrace();
            return null;
        }
    }

    private void writeWorldSeedMarker(long seed) {
        try {
            Path path = worldSeedMarkerPath();
            Files.createDirectories(path.getParent());
            String contents = new GsonBuilder().create().toJson(new WorldSeedMarker(seed));
            Files.write(path, Collections.singleton(contents));
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    public void deleteAllExisting() {
        regionStore.clear(this.dimension);
        chunkFactory.clear();

        try {
            File dir = this.dimension.getOutputPath().resolve("region").toFile();

            if (dir.isDirectory()) {
                FileUtils.cleanDirectory(dir);
            }
        } catch (IOException ex) {
            System.out.println("Could not delete region files. Reason: " + ex.getMessage());
        }

        GuiManager.clearChunks();
    }

    public boolean isPaused() {
        return isPaused;
    }

    public void setPlayerPosListener(BiConsumer<CoordinateDouble3D, Double> playerPosListener) {
        this.playerPosListener = playerPosListener;
    }

    public Coordinate3D getPlayerPosition() {
        return playerPosition.discretize();
    }

    public void setPlayerPosition(double x, double y, double z) {
        this.playerPosition.setTo(x, y, z);
        this.playerPositionKnown = true;

        if (this.renderDistanceExtender != null) {
            this.renderDistanceExtender.updatePlayerPos(getPlayerPosition());
        }
        if (this.playerPosListener != null) {
            this.playerPosListener.accept(this.playerPosition, this.playerRotation);
        }
    }

    /**
     * Send unload chunk packets to the client for each of the coordinates. Currently not used as chunk unloading is
     * not really important, the client can figure it out.
     *
     * @param toUnload the set of chunks to unload.
     */
    public void unloadChunks(Collection<Coordinate2D> toUnload) {
        for (Coordinate2D coords : toUnload) {
            unloadChunk(coords.addDimension(getDimension()));
        }
    }

    /**
     * Load chunks from their MCA files and send them to the client.
     *
     * @param desired the set of chunk coordinates which we want to send to the client.
     * @return the set of chunks that was actually sent to the client.
     */
    public Set<Coordinate2D> sendChunksToPlayer(Collection<Coordinate2D> desired) {
        PacketInjector injector = Config.getPacketInjector();
        Set<Coordinate2D> loaded = new HashSet<>();

        int chunksSent = 0;
        Map<Coordinate2D, McaFile> loadedFiles = new HashMap<>();
        for (Coordinate2D coords : desired) {
            // since there is delay in this loop, it's possible some of the chunks were sent to the client by the time
            // we get to them.
            if (!this.renderDistanceExtender.isStillNeeded(coords)) {
                continue;
            }

            McaFile mca = loadedFiles.computeIfAbsent(coords.chunkToRegion(), (c) -> McaFile.ofCoords(c.addDimension(this.dimension)));

            if (mca == null) {
                continue;
            }

            CoordinateDim2D withDim = coords.addDimension(this.dimension);
            ChunkBinary chunkBinary = mca.getChunkBinary(withDim);

            // skip any chunks not in the MCA file
            if (chunkBinary == null) {
                continue;
            }

            // send a packet with the chunk to the client
            Chunk chunk = chunkBinary.toChunk(withDim);

            // skip chunks loaded in an earlier version
            if (chunk.getDataVersion() != Config.versionReporter().getDataVersion()) {
                continue;
            }

            try {
                PacketBuilder chunkData = chunk.toPacket();
                PacketBuilder light = chunk.toLightPacket();
                if (light != null) {
                    injector.enqueuePacket(light);
                }
                injector.enqueuePacket(chunkData);
                chunksSent++;

            } catch (IncompleteChunkException ex) {
                ex.printStackTrace();
                // chunk was not complete
                continue;
            }
            loaded.add(coords);

            if (Config.drawExtendedChunks()) {
                GuiManager.setChunkState(coords, ChunkImageState.EXTENDED);
            }

            // periodically sleep so the client doesn't stutter from receiving too many chunks
            chunksSent = (chunksSent + 1) % 5;
            if (chunksSent == 0) {
                attempt(() -> Thread.sleep(48));
            }
        }
        return loaded;
    }

    public void resetConnection() {
        this.renderDistanceExtender.reset();
        this.saveAndUnloadChunks();
        this.chunkFactory.runOnFactoryThread(this.chunkFactory::reset);
        this.playerPositionKnown = false;
    }

    public EntityRegistry getEntityRegistry() {
        return entityRegistry;
    }
    public ChunkFactory getChunkFactory() {
        return chunkFactory;
    }

    /**
     * The maps of the world the player is in.
     */
    public MapRegistry getMapRegistry() {
        return getMapRegistry(dimension);
    }

    private MapRegistry getMapRegistry(Dimension dimension) {
        return worldSaves.getSave(dimension).getMapRegistry();
    }

    public void unloadEntities(CoordinateDim2D coord) {
        this.entityRegistry.unloadChunk(coord);
        this.chunkFactory.unloadChunk(coord);
    }

    public int countActiveChunks() {
        int total = 0;
        for (Region r : regionStore.allRegions()) {
            total += r.countChunks();
        }
        return total;
    }

    public void blockChange(DataTypeProvider provider) {
        if (!Config.handleBlockChanges() || isPaused) {
            return;
        }
        Dimension dimension = this.dimension;
        chunkFactory.runOnFactoryThread(() -> {
            Coordinate3D coords = provider.readCoordinates();
            Chunk c = getChunk(coords.globalToChunk().addDimension(dimension));
            if (c == null) {
                return;
            }

            c.updateBlock(coords.globalToChunkLocal(), provider.readVarInt());
            touchChunk(c);
        });
    }

    public void multiBlockChange(Coordinate3D pos, DataTypeProvider provider) {
        if (!Config.handleBlockChanges() || isPaused) {
            return;
        }
        Dimension dimension = this.dimension;
        chunkFactory.runOnFactoryThread(() -> {
            Chunk c = getChunk(pos.addDimension(dimension));
            if (c == null) {
                return;
            }
            c.updateBlocks(pos, provider);
        });

    }


    /**
     * Update a chunk with lighting data. If the chunk is not known yet, give it to the chunk factory. If it is known,
     * it is given to the chunk to parse immediately.
     */
    public void updateLight(DataTypeProvider provider) {
        if (isPaused) {
            return;
        }
        Dimension dimension = this.dimension;
        chunkFactory.runOnFactoryThread(() -> {
            int chunkX = provider.readVarInt();
            int chunkZ = provider.readVarInt();
            CoordinateDim2D coords = new CoordinateDim2D(chunkX, chunkZ, dimension);
            Chunk c = getChunk(coords);
            if (c == null) {
                chunkFactory.updateLight(coords, provider);
            } else {
                c.updateLight(provider);
                touchChunk(c);
            }
        });

    }

    public int countActiveRegions() {
        return regionStore.countRegions();
    }

    public int countQueuedChunks() {
        return this.chunkFactory.countQueuedChunks();
    }


    public int countActiveBinaryChunks() {
        return regionStore.allRegions().stream().mapToInt(el -> el.getFile().countChunks()).sum();
    }

    public void loadLevelData() {
        worldSaves.reloadLevelData();
    }

    public void shutdown() {
        if (saveService != null) {
            saveService.shutdown();
        }
        if (missingChunkService != null) {
            missingChunkService.shutdown();
        }
    }

    /**
     * Called for every chunk packet the server sends, including ones that are discarded because saving is paused.
     */
    public void chunkReceived(CoordinateDim2D chunk) {
        missingChunkDetector.chunkReceived(chunk);
        sessionStats.chunkReceived(isPaused);
    }

    public SessionStats getSessionStats() {
        return sessionStats;
    }

    /**
     * World borders sent by the server, per dimension. Only shown on the map, never written to the world.
     */
    public WorldBorderTracker getWorldBorders() {
        return worldBorders;
    }

    /**
     * Set the view distance the server uses, from the login packet or when it changes. Chunks within this distance
     * that the server doesn't send are marked as empty on the map.
     */
    public void setServerViewDistance(int viewDistance) {
        this.serverViewDistance = viewDistance;

        synchronized (missingChunkDetector) {
            if (missingChunkService == null) {
                missingChunkService = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread thread = new Thread(r, "Missing Chunk Detector");
                    thread.setDaemon(true);
                    return thread;
                });
                missingChunkService.scheduleWithFixedDelay(() -> {
                    // an exception would stop the scheduled task, so catch everything
                    try {
                        findMissingChunks();
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                }, 1, 1, TimeUnit.SECONDS);
            }
        }
    }

    private void findMissingChunks() {
        // chunks are discarded while paused, and before the position is known we'd be looking in the wrong place
        if (!Config.markEmptyChunks() || isPaused || !playerPositionKnown || serverViewDistance <= 0 || dimension == null) {
            missingChunkDetector.pause();
            return;
        }

        int radius = MissingChunkDetector.detectionRadius(serverViewDistance);
        List<CoordinateDim2D> missing = missingChunkDetector.tick(
            dimension, getPlayerPosition().globalToChunk(), radius, System.currentTimeMillis()
        );
        if (missing.isEmpty()) {
            return;
        }

        if (!reportedMissingChunks) {
            reportedMissingChunks = true;
            System.out.println("The server didn't send some chunks near the player within "
                + (MissingChunkDetector.WAIT_MILLIS / 1000) + "s, they are marked as empty (orange) on the map. "
                + "Chunks within " + radius + " chunks of the player are checked.");
        }
        missing.forEach(GuiManager::markChunkEmpty);
    }

    public boolean canForget(CoordinateDim2D co) {
        return renderDistanceExtender.canUnload(co);
    }

    public int countExtendedChunks() {
        return renderDistanceExtender.countLoaded();
    }

    public boolean isBelowGround() {
        return isBelowGround;
    }
}

/**
 * Small marker persisted in the world output directory to remember which world (by hashed seed)
 * was last saved there, so a switch to a different world can be detected on a later Login/Respawn.
 */
class WorldSeedMarker {
    long seed;

    WorldSeedMarker(long seed) {
        this.seed = seed;
    }
}

