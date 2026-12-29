package game.data.region;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import config.Config;
import game.data.WorldManager;
import game.data.chunk.Chunk;
import game.data.chunk.ChunkBinary;
import game.data.coordinates.Coordinate2D;
import game.data.coordinates.CoordinateDim2D;
import game.data.dimension.Dimension;
import game.data.entity.EntityRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionSaveTest {
    private static final CoordinateDim2D REGION = new CoordinateDim2D(0, 0, Dimension.OVERWORLD);

    @TempDir
    Path output;

    @BeforeEach
    void setUp() {
        WorldManager worldManager = mock(WorldManager.class);
        when(worldManager.getEntityRegistry()).thenReturn(mock(EntityRegistry.class));
        WorldManager.setInstance(worldManager);

        Config config = new Config();
        config.worldOutputDir = output.toString();
        Config.setInstance(config);
    }

    /**
     * After the player leaves a dimension no chunk is in range anymore, but some may still have to be parsed.
     */
    @Test
    void chunkThatIsBeingParsedIsKept() throws IOException {
        Region region = new Region(REGION, new ReentrantLock());
        Chunk chunk = mock(Chunk.class);
        Coordinate2D location = new Coordinate2D(3, 4);
        region.addChunk(location, chunk, false);

        when(chunk.isBeingParsed()).thenReturn(true);
        region.save(List.of());
        assertThat(region.countChunks()).isEqualTo(1);

        when(chunk.isBeingParsed()).thenReturn(false);
        when(chunk.isSaved()).thenReturn(true);
        region.save(List.of());
        assertThat(region.canRemove()).isTrue();
    }

    /**
     * A region holding one small chunk is ignored when showing existing regions, but must not be when adding to it.
     */
    @Test
    void singleSmallChunkIsNotLostWhenMerging() throws IOException {
        McaFile first = new McaFile(REGION);
        first.addChunks(Map.of(0, new ChunkBinary(1, 2, 1, new byte[McaFile.SECTOR_SIZE])));
        first.write();

        McaFile second = new McaFile(REGION);
        second.addChunks(Map.of(4, new ChunkBinary(1, 2, 1, new byte[McaFile.SECTOR_SIZE])));
        second.write();

        assertThat(new McaFile(REGION).countChunks()).isEqualTo(2);
    }
}
