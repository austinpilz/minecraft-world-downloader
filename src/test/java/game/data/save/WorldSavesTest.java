package game.data.save;

import static org.assertj.core.api.Assertions.assertThat;

import config.Config;
import game.data.dimension.Dimension;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldSavesTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final String END = "minecraft:the_end";

    @TempDir
    Path output;

    @BeforeEach
    void setUp() {
        Config.setInstance(new Config());
    }

    private WorldSaves saves() {
        return new WorldSaves(output, true, false);
    }

    private Path enter(WorldSaves saves, String name, String type, Long seed) {
        return output.relativize(saves.enter(name, type, seed).getOutputPath());
    }

    private void assertPath(Path actual, String expected) {
        assertThat(actual).isEqualTo(Path.of(expected));
    }

    @Test
    void ordinaryServerIsOneWorld() {
        WorldSaves saves = saves();
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
        assertPath(enter(saves, NETHER, NETHER, 1L), "world/DIM-1");
        assertPath(enter(saves, END, END, 1L), "world/DIM1");
        assertThat(saves.getSaves()).extracting(WorldSave::getFolder).containsExactly("world");
    }

    @Test
    void joiningInTheNetherStillGivesOneWorld() {
        WorldSaves saves = saves();
        assertPath(enter(saves, NETHER, NETHER, 1L), "world/DIM-1");
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
    }

    @Test
    void otherWorldsGetTheirOwnFolder() {
        WorldSaves saves = saves();
        assertPath(enter(saves, "minecraft:tgf1.18", OVERWORLD, 1L), "tgf1.18");
        assertPath(enter(saves, "minecraft:tgf1.18_nether", NETHER, 1L), "tgf1.18_nether/DIM-1");
        assertPath(enter(saves, "minecraft:tgf1.18_the_end", END, 1L), "tgf1.18_the_end/DIM1");
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
    }

    @Test
    void sameNameWithAnotherSeedIsAnotherWorld() {
        WorldSaves saves = saves();
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 2L), "world-2");
        assertPath(enter(saves, NETHER, NETHER, 2L), "world-2/DIM-1");
        assertPath(enter(saves, NETHER, NETHER, 1L), "world/DIM-1");
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
    }

    @Test
    void nameOnlyIgnoresTheSeed() {
        WorldSaves saves = new WorldSaves(output, true, true);
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world");
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 2L), "world");
        assertPath(enter(saves, NETHER, NETHER, 3L), "world/DIM-1");
        assertPath(enter(saves, "minecraft:games", OVERWORLD, 4L), "games");
        assertPath(enter(saves, "minecraft:games", OVERWORLD, 5L), "games");
    }

    @Test
    void worldsAreRememberedAcrossSessions() {
        WorldSaves first = saves();
        enter(first, OVERWORLD, OVERWORLD, 1L);
        enter(first, OVERWORLD, OVERWORLD, 2L);
        enter(first, "minecraft:tgf1.18_nether", NETHER, 3L);

        WorldSaves second = saves();
        assertThat(second.isSeparate()).isTrue();
        assertPath(output.relativize(second.getInitialDimension().getOutputPath()), "tgf1.18_nether/DIM-1");
        assertPath(enter(second, OVERWORLD, OVERWORLD, 2L), "world-2");
        // the type isn't needed to find the folder again
        assertPath(enter(second, "minecraft:tgf1.18_nether", null, 3L), "tgf1.18_nether/DIM-1");
        assertThat(second.getEntries()).hasSize(3);
    }

    @Test
    void dimensionsStayTheSameWhenVisitedAgain() {
        WorldSaves saves = saves();
        Dimension initial = saves.getInitialDimension();
        Dimension overworld = saves.enter(OVERWORLD, OVERWORLD, 1L);
        Dimension other = saves.enter(OVERWORLD, OVERWORLD, 2L);

        assertThat(initial).isEqualTo(overworld).hasSameHashCodeAs(overworld);
        assertThat(saves.enter(OVERWORLD, OVERWORLD, 1L)).isSameAs(overworld).isNotEqualTo(other);
    }

    @Test
    void serversThatDontSendSeedsAreMatchedByName() {
        WorldSaves saves = saves();
        assertPath(enter(saves, OVERWORLD, null, null), "world");
        assertPath(enter(saves, NETHER, null, null), "world/DIM-1");
        assertPath(enter(saves, OVERWORLD, null, null), "world");
        assertThat(saves.enter(NETHER, null, null).isNether()).isTrue();
    }

    @Test
    void moddedDimensionsArePartOfTheMainWorld() {
        WorldSaves saves = saves();
        enter(saves, OVERWORLD, OVERWORLD, 1L);
        assertPath(enter(saves, "twilightforest:twilight_forest", "twilightforest:type", 1L),
            "world/dimensions/twilightforest/twilight_forest");
        // a plugin's world has a seed of its own
        assertPath(enter(saves, "worlds:arena", OVERWORLD, 2L), "worlds_arena");
    }

    @Test
    void namesAreMadeSafeForWindows() {
        assertThat(WorldSaves.folderName("minecraft:tgf1.18")).isEqualTo("tgf1.18");
        assertThat(WorldSaves.folderName("minecraft:maps/spleef")).isEqualTo("maps_spleef");
        assertThat(WorldSaves.folderName("minecraft:aux")).isEqualTo("_aux");
        assertThat(WorldSaves.folderName("minecraft:com1.old")).isEqualTo("_com1.old");
        assertThat(WorldSaves.folderName("minecraft:..")).isEqualTo("_");
        assertThat(WorldSaves.folderName("minecraft:v1.")).isEqualTo("v1_");
        assertThat(WorldSaves.folderName("plugin:a")).isEqualTo("plugin_a");
    }

    @Test
    void existingDownloadKeepsWorkingAsSingleWorld() throws IOException {
        Files.createDirectories(output.resolve("region"));

        WorldSaves saves = saves();
        assertThat(saves.isSeparate()).isFalse();
        assertThat(saves.foundSingleWorld()).isTrue();
        assertThat(saves.getSave(Dimension.OVERWORLD).getRoot()).isEqualTo(output);
        assertThat(output.resolve("worlds.json")).doesNotExist();
    }

    @Test
    void unknownExistingFolderIsLeftAlone() throws IOException {
        Files.createDirectories(output.resolve("games/region"));
        assertPath(enter(saves(), "minecraft:games", OVERWORLD, 1L), "games-2");
    }

    @Test
    void unreadableIndexIsKeptAndNotTrusted() throws IOException {
        Files.writeString(output.resolve("worlds.json"), "{\"worlds\": [{\"name\": \"minecraft:over");
        Files.createDirectories(output.resolve("world/region"));

        WorldSaves saves = saves();
        assertThat(saves.isSeparate()).isTrue();
        assertPath(enter(saves, OVERWORLD, OVERWORLD, 1L), "world-2");
        assertThat(output.resolve("worlds.json.unreadable")).content().contains("minecraft:over");
    }

    @Test
    void indexCantPointOutsideOfTheOutput() throws IOException {
        Files.writeString(output.resolve("worlds.json"),
            "{\"worlds\": [{\"name\": \"minecraft:overworld\", \"folder\": \"../elsewhere\"}]}");
        assertPath(enter(saves(), OVERWORLD, OVERWORLD, 1L), "world");
    }

    @Test
    void localNameIsWhatMinecraftOpens() {
        WorldSaves saves = saves();
        assertThat(saves.enter("minecraft:tgf1.18", OVERWORLD, 1L).getLocalName()).isEqualTo(OVERWORLD);
        Dimension nether = saves.enter("minecraft:tgf1.18_nether", NETHER, 1L);
        assertThat(nether.getLocalName()).isEqualTo(NETHER);
        assertThat(nether.getName()).isEqualTo("minecraft:tgf1.18_nether");
        assertThat(nether.isNether()).isTrue();
        assertThat(nether.getSave().getLevelDimensions()).extracting(Dimension::getLocalName)
            .containsExactly(OVERWORLD, NETHER, END);
    }

    @Test
    void keysTellWorldsApart() {
        WorldSaves saves = saves();
        // overlays imported for the overworld keep belonging to the main world
        assertThat(saves.enter(OVERWORLD, OVERWORLD, 1L).getKey()).isEqualTo(Dimension.OVERWORLD.getKey());
        assertThat(saves.enter(OVERWORLD, OVERWORLD, 2L).getKey()).isEqualTo("minecraft:overworld@world-2");
        assertThat(saves.enter("minecraft:tgf1.18", OVERWORLD, 1L).getKey()).isEqualTo("minecraft:tgf1.18");
        assertThat(saves.enter("minecraft:tgf1.18", OVERWORLD, 2L).getKey()).isEqualTo("minecraft:tgf1.18@tgf1.18-2");
    }
}
