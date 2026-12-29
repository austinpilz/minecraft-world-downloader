package game.data.dimension;

import static org.assertj.core.api.Assertions.assertThat;

import game.data.coordinates.CoordinateDim2D;
import org.junit.jupiter.api.Test;

class DimensionRegistryTest {
    /**
     * Unknown worlds used to be treated as the overworld, so their chunks overwrote those of the overworld.
     */
    @Test
    void unknownWorldIsNotTheOverworld() {
        DimensionRegistry registry = DimensionRegistry.empty();

        Dimension loadedLater = registry.getDimension("minecraft:tgf1.18");
        assertThat(loadedLater).isNotEqualTo(Dimension.OVERWORLD);
        assertThat(loadedLater.getPath()).isEqualTo("tgf1.18");
        assertThat(registry.getDimension("minecraft:tgf1.18")).isSameAs(loadedLater);
        assertThat(registry.getDimension("no_namespace").getName()).isEqualTo("minecraft:no_namespace");
    }

    @Test
    void defaultDimensionsAreKept() {
        DimensionRegistry registry = DimensionRegistry.empty();
        registry.setDimensionNames(new String[] { "minecraft:overworld", "minecraft:the_nether", "minecraft:games" });

        assertThat(registry.getDimension("minecraft:the_nether")).isSameAs(Dimension.NETHER);
        assertThat(registry.getDimensions()).hasSize(4);
    }

    /**
     * The server sends a new list of dimensions every time the player joins.
     */
    @Test
    void coordinatesMatchAfterReconnecting() {
        Dimension before = DimensionRegistry.empty().getDimension("minecraft:games");
        Dimension after = DimensionRegistry.empty().getDimension("minecraft:games");

        assertThat(new CoordinateDim2D(1, 2, before)).isEqualTo(new CoordinateDim2D(1, 2, after))
            .hasSameHashCodeAs(new CoordinateDim2D(1, 2, after));
    }
}
