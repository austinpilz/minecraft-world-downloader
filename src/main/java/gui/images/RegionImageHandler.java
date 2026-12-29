package gui.images;

import static gui.images.RegionImage.NORMAL_PREFIX;
import static gui.images.RegionImage.SMALL_PREFIX;
import static util.ExceptionHandling.attempt;
import static util.ExceptionHandling.attemptQuiet;

import config.Config;
import game.data.WorldManager;
import game.data.coordinates.Coordinate2D;
import game.data.coordinates.CoordinateDim2D;
import game.data.dimension.Dimension;
import gui.Bounds;
import gui.ChunkImageState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javafx.scene.image.Image;
import javafx.scene.paint.Color;
import org.apache.commons.io.FileUtils;

/**
 * Class to manage overlay images.
 */
public class RegionImageHandler {
    private static final String CACHE_PATH = "image-cache";
    private static final String EMPTY_CHUNKS_PATH = "empty-chunks";
    private static final String WORLD_BORDER_PATH = "world-border";
    // side length of a region in blocks (32 chunks * 16 blocks) - kept in sync with Bounds.overlaps()
    private static final int REGION_BLOCK_SIZE = 512;

    private volatile Map<Coordinate2D, RegionImages> regions;
    private volatile Dimension activeDimension;
    // images of dimensions the player just left
    private final Map<Dimension, Map<Coordinate2D, RegionImages>> closing = new ConcurrentHashMap<>();

    // draws are cheap, in-memory pixel writes and need to keep up with incoming chunks, so they get
    // their own executor. Saving/resampling involves disk I/O and PNG encode/decode and can take a
    // while on large worlds - if it shared a thread with draws, a slow save would back up every
    // pending chunk draw behind it and the whole preview would visibly stutter/lag.
    private final ExecutorService drawExecutor;
    private final ScheduledExecutorService ioExecutor;
    private static ImageMode overrideMode;
    private ImageMode imageMode = ImageMode.NORMAL;

    // bounds/scale from the most recent drawAll() call, used by the periodic off-screen shrink sweep
    private volatile Bounds lastBounds;
    private volatile double lastBlocksPerPixel = 1;

    private final EmptyChunkTracker emptyChunks = new EmptyChunkTracker(RegionImageHandler::emptyChunksPath);

    public RegionImageHandler() {
        this.regions = new ConcurrentHashMap<>();

        drawExecutor = Executors.newSingleThreadExecutor(
            (r) -> new Thread(r, "Region Draw Handler")
        );
        ioExecutor = Executors.newSingleThreadScheduledExecutor(
            (r) -> new Thread(r, "Region IO Handler")
        );
        ioExecutor.scheduleWithFixedDelay(this::save, 20, 20, TimeUnit.SECONDS);
        ioExecutor.scheduleWithFixedDelay(this::flushPendingRegions, 2, 2, TimeUnit.SECONDS);
        ioExecutor.scheduleWithFixedDelay(this::shrinkOffscreenRegions, 5, 5, TimeUnit.SECONDS);
    }

    /**
     * Merge any chunk updates that were buffered (rather than written straight to disk) because their
     * region was displayed below full resolution at the time.
     */
    private void flushPendingRegions() {
        regions.values().forEach(RegionImages::flushPendingChunks);
    }

    /**
     * Regularly shrink regions that have fallen outside the current view back down, since drawAll()
     * only visits regions that are currently visible.
     */
    private void shrinkOffscreenRegions() {
        Bounds bounds = this.lastBounds;
        if (bounds == null) {
            return;
        }

        regions.forEach((coordinate, images) -> {
            if (bounds.overlaps(coordinate)) {
                return;
            }

            if (images.updateSize(false, imageMode, lastBlocksPerPixel)) {
                images.allowResample();
            }
        });
    }

    public static ImageMode getOverrideMode() {
        return overrideMode;
    }

    public static void setOverrideMode(ImageMode imageMode) {
        overrideMode = imageMode;
    }

    public void clear() {
        unload();
        emptyChunks.clear();
        WorldManager.getInstance().getWorldBorders().clear();
        attemptQuiet(() -> FileUtils.deleteDirectory(activeDimension.getSaveRoot().resolve(CACHE_PATH).toFile()));
    }

    public void drawChunk(CoordinateDim2D coordinate, Map<ImageMode, Image> imageMap, Boolean isSaved) {
        Dimension dimension = coordinate.getDimension();
        boolean isActive = dimension.equals(activeDimension);
        Map<Coordinate2D, RegionImages> regions = isActive ? this.regions : closing.get(dimension);
        if (regions == null) {
            return;
        }

        Coordinate2D region = coordinate.chunkToRegion();
        RegionImages images = regions.computeIfAbsent(region, el -> createRegion(dimension, el));

        Coordinate2D local = coordinate.toRegionLocal();

        drawExecutor.execute(() -> imageMap.forEach((mode, image) -> images.getImage(mode).drawChunk(local, image)));

        setChunkState(images, local, isEmpty(coordinate) ? ChunkImageState.EMPTY : ChunkImageState.isSaved(isSaved));
    }

    /**
     * Record whether the server sent this chunk without any blocks. Chunks that were empty are coloured as such once
     * drawn, and stay that way in later sessions. If the server later sends blocks for the chunk, the mark is removed.
     */
    public void setChunkEmpty(CoordinateDim2D coordinate, boolean empty) {
        if (!Config.markEmptyChunks()) {
            return;
        }
        boolean changed = emptyChunks.setEmpty(coordinate, empty);

        // chunks the server didn't send at all are never drawn, so colour them straight away
        if (changed && empty && coordinate.getDimension().equals(activeDimension)) {
            Dimension dimension = coordinate.getDimension();
            RegionImages images = regions.computeIfAbsent(coordinate.chunkToRegion(), el -> createRegion(dimension, el));
            setChunkState(images, coordinate.toRegionLocal(), ChunkImageState.EMPTY);
        }
    }

    private boolean isEmpty(CoordinateDim2D coordinate) {
        return Config.markEmptyChunks() && emptyChunks.isEmpty(coordinate);
    }

    public int countEmptyChunks() {
        return emptyChunks.count();
    }

    /**
     * Load the images for a region and colour the chunks in it that were received empty.
     */
    private RegionImages createRegion(Dimension dimension, Coordinate2D region) {
        RegionImages images = RegionImages.loadRegion(dimension, region);
        if (dimension.equals(activeDimension)) {
            markEmptyChunks(images, region);
        }
        return images;
    }

    private void markEmptyChunks(RegionImages images, Coordinate2D region) {
        if (!Config.markEmptyChunks()) {
            return;
        }
        for (Coordinate2D chunk : emptyChunks.getChunksInRegion(region)) {
            setChunkState(images, chunk.toRegionLocal(), ChunkImageState.EMPTY);
        }
    }

    /**
     * Make sure regions with empty chunks are shown, even if no chunk with blocks was ever drawn in them (e.g. a region
     * that is entirely ungenerated).
     */
    private void loadEmptyChunkRegions(Dimension dimension, Map<Coordinate2D, RegionImages> regions) {
        if (!Config.markEmptyChunks()) {
            return;
        }
        for (Coordinate2D region : emptyChunks.getRegions()) {
            if (!dimension.equals(activeDimension)) {
                return;
            }
            regions.computeIfAbsent(region, el -> createRegion(dimension, el));
        }
    }

    public void setChunkState(Coordinate2D coords, ChunkImageState state) {
        Coordinate2D region = coords.chunkToRegion();

        RegionImages images = regions.get(region);
        if (images == null) {
            return;
        }

        setChunkState(images, coords.toRegionLocal(), state);
    }

    private void setChunkState(RegionImages image, Coordinate2D local, ChunkImageState state) {
        image.colourChunk(local, state.getColor());
    }


    public void markChunkSaved(CoordinateDim2D coordinate) {
        if (!coordinate.getDimension().equals(activeDimension)) {
            return;
        }
        setChunkState(coordinate, isEmpty(coordinate) ? ChunkImageState.EMPTY : ChunkImageState.SAVED);
    }

    private synchronized void save(Map<Coordinate2D, RegionImages> regions, Dimension dim) {
        // don't create a folder for a dimension nothing has been downloaded in
        if (regions.isEmpty()) {
            emptyChunks.save();
            return;
        }

        for (ImageMode mode : ImageMode.values()) {
            attempt(() -> Files.createDirectories(dimensionPath(dim, mode)));
        }

        regions.forEach((coordinate, image) -> {
            attempt(image::save);
        });
        emptyChunks.save();
    }

    public void save() {
        List.copyOf(closing.keySet()).forEach(this::finishClosing);
        save(this.regions, this.activeDimension);
    }

    /**
     * Save the images of a dimension the player left and forget them. They are only forgotten once they are saved, so
     * that they are either still here or can be read from disk if the player comes back.
     */
    private void finishClosing(Dimension dimension) {
        Map<Coordinate2D, RegionImages> regions = closing.get(dimension);
        if (regions != null) {
            save(regions, dimension);
            closing.computeIfPresent(dimension, (el, current) -> current == regions ? null : current);
        }
    }

    private void unload() {
        this.regions = new ConcurrentHashMap<>();
    }

    /**
     * Searches for all region files in a directory to load them in.
     */
    private void loadFromFile(Dimension dimension, Map<Coordinate2D, RegionImages> regions) {
        new Thread(() -> {
            attemptQuiet(() -> {
                // walk one of the modes, check for the others if we find one
                try (Stream<Path> images = Files.walk(dimensionPath(dimension, ImageMode.NORMAL), 1)) {
                    images.limit(32000)
                        .takeWhile(image -> dimension.equals(this.activeDimension))
                        .forEach(image -> attempt(() -> loadFromFile(image, dimension, regions)));
                }
            });
            loadEmptyChunkRegions(dimension, regions);
        }).start();
    }

    private void loadFromFile(Path image, Dimension dimension, Map<Coordinate2D, RegionImages> regions) {
        if (!image.toString().toLowerCase().endsWith("png") || image.getFileName().startsWith(SMALL_PREFIX)) {
            return;
        }

        String[] parts = image.getFileName().toString().split("\\.");

        int x = Integer.parseInt(parts[1]);
        int z = Integer.parseInt(parts[2]);
        Coordinate2D regionCoordinate = new Coordinate2D(x, z);

        regions.computeIfAbsent(regionCoordinate, el -> createRegion(dimension, el));
    }

    public void setDimension(Dimension dimension) {
        Dimension previous = this.activeDimension;
        if (dimension.equals(previous)) {
            return;
        }

        // Chunks of the previous dimension may still be waiting to be drawn, see closeDimension.
        if (previous != null) {
            closing.put(previous, regions);
        }

        // if the player came straight back, the images are still there
        Map<Coordinate2D, RegionImages> existing = closing.remove(dimension);
        this.regions = existing == null ? new ConcurrentHashMap<>() : existing;
        this.activeDimension = dimension;
        emptyChunks.setDimension(dimension);
        loadFromFile(dimension, this.regions);
    }

    /**
     * Save and forget the images of a dimension the player left, once its last chunk has been drawn. This takes a while,
     * so it isn't done on the thread that passes on the server's packets.
     */
    public void closeDimension(Dimension dimension) {
        attemptQuiet(() -> drawExecutor.execute(() ->
            attemptQuiet(() -> ioExecutor.execute(() -> finishClosing(dimension)))));
    }

    static Path dimensionPath(Dimension dim, ImageMode mode) {
        return dim.getSaveRoot().resolve(Path.of(CACHE_PATH, mode.path(), dim.getPath()));
    }

    /**
     * Empty chunks are stored with the map images rather than in the world, so Minecraft never reads them.
     */
    static Path emptyChunksPath(Dimension dim) {
        return cacheFile(EMPTY_CHUNKS_PATH, dim);
    }

    /**
     * The world border the server sent, stored next to the empty chunks for the same reason.
     */
    public static Path worldBorderPath(Dimension dim) {
        return cacheFile(WORLD_BORDER_PATH, dim);
    }

    private static Path cacheFile(String folder, Dimension dim) {
        String name = dim.getName().replaceAll("[^A-Za-z0-9_.-]", "_");
        return dim.getSaveRoot().resolve(Path.of(CACHE_PATH, folder, name + ".txt"));
    }

    private void updateRenderMode() {
        boolean isNether = WorldManager.getInstance().getDimension().isNether();

        if (overrideMode != null) {
            imageMode = isNether ? overrideMode.other() : overrideMode;
            return;
        }

        if (Config.enableCaveRenderMode()) {
            imageMode = WorldManager.getInstance().isBelowGround() ? ImageMode.CAVES : ImageMode.NORMAL;
        } else {
            imageMode = isNether ? ImageMode.CAVES : ImageMode.NORMAL;
        }
    }

    /**
     * Draws only the regions currently overlapping the view. Previously this walked every region ever
     * loaded this session on every single animation frame (60/sec) just to test visibility - on a large
     * world with thousands of regions loaded, that fixed per-frame cost alone was enough to make the
     * preview stutter, on top of everything else. Instead, compute the (small) rectangle of region
     * coordinates the view can possibly overlap and look those up directly.
     */
    public void drawAll(Bounds bounds, double blocksPerPixel, BiConsumer<Coordinate2D, Image> drawRegion) {
        updateRenderMode();

        this.lastBounds = bounds;
        this.lastBlocksPerPixel = blocksPerPixel;

        int minRegionX = (int) Math.floor(bounds.getMinX() / REGION_BLOCK_SIZE) - 1;
        int maxRegionX = (int) Math.floor(bounds.getMaxX() / REGION_BLOCK_SIZE) + 1;
        int minRegionZ = (int) Math.floor(bounds.getMinZ() / REGION_BLOCK_SIZE) - 1;
        int maxRegionZ = (int) Math.floor(bounds.getMaxZ() / REGION_BLOCK_SIZE) + 1;

        for (int x = minRegionX; x <= maxRegionX; x++) {
            for (int z = minRegionZ; z <= maxRegionZ; z++) {
                Coordinate2D coordinate = new Coordinate2D(x, z);
                if (!bounds.overlaps(coordinate)) {
                    continue;
                }

                RegionImages images = regions.get(coordinate);
                if (images == null) {
                    continue;
                }

                if (images.updateSize(true, imageMode, blocksPerPixel)) {
                    ioExecutor.execute(images::allowResample);
                }

                RegionImage image = images.getImage(imageMode);
                if (image == null) {
                    continue;
                }

                drawRegion.accept(coordinate, image.getImage());
                drawRegion.accept(coordinate, image.getChunkOverlay());
            }
        }
    }

    public String stats() {
        int size = regions.size() * 2;

        Map<Integer, Integer> counts = new HashMap<>();
        regions.forEach((k, v) -> {
            int sizeNormal = v.normal.getSize();;
            int sizeCave = v.caves.getSize();;

            counts.put(sizeNormal, counts.getOrDefault(sizeNormal, 0) + 1);
            counts.put(sizeCave, counts.getOrDefault(sizeCave, 0) + 1);
        });

        String stats = counts.entrySet().stream().sorted(Comparator.comparing(Map.Entry::getKey))
            .map(e -> e.getValue() + "x" + e.getKey() + "px")
            .collect(Collectors.joining(", "));

        return size + " (" + stats + ")";
    }

    public void shutdown() {
        if (drawExecutor != null) {
            drawExecutor.shutdown();
        }
        if (ioExecutor != null) {
            ioExecutor.shutdown();
        }
    }

    public void resetRegion(Coordinate2D region) {
        attemptQuiet(() -> FileUtils.delete(RegionImage.getFile(dimensionPath(this.activeDimension, ImageMode.NORMAL), NORMAL_PREFIX, region)));
        attemptQuiet(() -> FileUtils.delete(RegionImage.getFile(dimensionPath(this.activeDimension, ImageMode.CAVES), NORMAL_PREFIX, region)));

        attemptQuiet(() -> FileUtils.delete(RegionImage.getFile(dimensionPath(this.activeDimension, ImageMode.NORMAL), SMALL_PREFIX, region)));
        attemptQuiet(() -> FileUtils.delete(RegionImage.getFile(dimensionPath(this.activeDimension, ImageMode.CAVES), SMALL_PREFIX, region)));
        regions.remove(region);
    }
}

class RegionImages {
    final RegionImage normal;
    final RegionImage caves;

    public RegionImages(Coordinate2D coordinate, RegionImage normal, RegionImage caves) {
        this.normal = normal;
        this.caves = caves;
    }

    public static RegionImages loadRegion(Dimension dimension, Coordinate2D coordinate) {
        RegionImage normal = RegionImage.of(RegionImageHandler.dimensionPath(dimension, ImageMode.NORMAL), coordinate);
        RegionImage caves = RegionImage.of(RegionImageHandler.dimensionPath(dimension, ImageMode.CAVES), coordinate);

        return new RegionImages(coordinate, normal, caves);
    }

    public RegionImage getImage(ImageMode mode) {
        return switch (mode) {
            case NORMAL -> normal;
            case CAVES -> caves;
        };
    }

    public void colourChunk(Coordinate2D local, Color color) {
        normal.colourChunk(local, color);
        if (caves != null) {
            caves.colourChunk(local, color);
        }
    }

    public void save() throws IOException {
        normal.save();
        caves.save();
    }

    public void flushPendingChunks() {
        normal.flushPendingChunks();
        if (caves != null) {
            caves.flushPendingChunks();
        }
    }

    public boolean updateSize(boolean isVisible, ImageMode mode, double blocksPerPixel) {
        boolean shouldResize = caves.setTargetSize(isVisible && mode == ImageMode.CAVES, blocksPerPixel);
        shouldResize |= normal.setTargetSize(isVisible && mode == ImageMode.NORMAL, blocksPerPixel);

        return shouldResize;
    }

    public void allowResample() {
        caves.allowResample();
        normal.allowResample();
    }
}

