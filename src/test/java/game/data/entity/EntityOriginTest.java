package game.data.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import config.Config;
import config.Version;
import game.data.WorldManager;
import game.data.coordinates.CoordinateDim2D;
import game.data.dimension.Dimension;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import packets.UUID;
import se.llbit.nbt.CompoundTag;

/**
 * Entities are parsed on another thread and written along with their chunk, while the player may already be in a
 * different world.
 */
class EntityOriginTest {
    private static final CoordinateDim2D OVERWORLD_CHUNK = new CoordinateDim2D(0, 0, Dimension.OVERWORLD);
    private static final CoordinateDim2D NETHER_CHUNK = new CoordinateDim2D(0, 0, Dimension.NETHER);

    private final WorldManager worldManager = mock(WorldManager.class);
    private EntityRegistry registry;

    static class TestEntity extends Entity {
        TestEntity(int id) {
            this.id = id;
            this.uuid = new UUID(1, id);
            this.typeName = "minecraft:cow";
            incrementPosition(0, 0, 0);
        }

        @Override
        protected void addNbtData(CompoundTag root) { }
    }

    @BeforeEach
    void setUp() {
        WorldManager.setInstance(worldManager);
        Config.setInstance(new Config());
        Config.setProtocolVersion(Version.V1_19.protocolVersion);
        when(worldManager.getDimension()).thenReturn(Dimension.OVERWORLD);
        registry = new EntityRegistry(worldManager);
    }

    private void waitForParser() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        registry.addEntity(null, provider -> {
            done.countDown();
            return null;
        });
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void entityBelongsToTheWorldItWasSentIn() throws InterruptedException {
        CountDownLatch hop = new CountDownLatch(1);
        registry.addEntity(null, provider -> {
            try {
                hop.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                throw new RuntimeException(ex);
            }
            return new TestEntity(1);
        });

        // the player changes worlds before the entity is parsed
        when(worldManager.getDimension()).thenReturn(Dimension.NETHER);
        registry.reset();
        hop.countDown();
        waitForParser();

        assertThat(registry.getEntitiesNbt(NETHER_CHUNK)).isEmpty();
        assertThat(registry.getEntitiesNbt(OVERWORLD_CHUNK)).hasSize(1);
        assertThat(registry.getMovableEntity(1)).isNull();
    }

    @Test
    void entitiesAreKeptUntilTheirChunkIsSaved() throws InterruptedException {
        registry.addEntity(null, provider -> new TestEntity(1));
        waitForParser();

        int closed = registry.reset();
        assertThat(registry.countActiveEntities()).isZero();
        assertThat(registry.getEntitiesNbt(OVERWORLD_CHUNK)).hasSize(1);

        registry.purge(closed);
        assertThat(registry.getEntitiesNbt(OVERWORLD_CHUNK)).isEmpty();
    }

    @Test
    void comingStraightBackKeepsTheNewEntity() throws InterruptedException {
        registry.addEntity(null, provider -> new TestEntity(1));
        int closed = registry.reset();
        registry.addEntity(null, provider -> new TestEntity(1));
        waitForParser();
        assertThat(registry.getEntitiesNbt(OVERWORLD_CHUNK)).hasSize(1);

        registry.purge(closed);
        assertThat(registry.getEntitiesNbt(OVERWORLD_CHUNK)).hasSize(1);
        assertThat(registry.getMovableEntity(1)).isNotNull();
    }
}
