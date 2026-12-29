package packets.handler.version;

import config.Config;
import config.Version;
import game.data.WorldManager;
import game.data.coordinates.Coordinate3D;
import game.data.dimension.DimensionRegistry;
import game.data.dimension.DimensionType;
import game.protocol.Protocol;
import packets.builder.PacketBuilder;
import packets.handler.PacketOperator;
import proxy.ConnectionManager;
import se.llbit.nbt.SpecificTag;

import java.util.Map;

import static packets.builder.NetworkType.*;

public class ClientBoundGamePacketHandler_1_16 extends ClientBoundGamePacketHandler_1_14 {
    public ClientBoundGamePacketHandler_1_16(ConnectionManager connectionManager) {
        super(connectionManager);

        Protocol protocol = Config.versionReporter().getProtocol();

        Map<String, PacketOperator> operators = getOperators();
        operators.put("Login", provider -> {
            PacketBuilder replacement = new PacketBuilder(protocol.clientBound("Login"));

            replacement.copy(provider, INT, BOOL, BYTE, BYTE);

            // handle dimension codec
            int numDimensions = provider.readVarInt();
            String[] dimensionNames = provider.readStringArray(numDimensions);

            SpecificTag dimensionCodec = provider.readNbtTag();

            DimensionRegistry registry = DimensionRegistry.fromNbt(dimensionCodec);
            registry.setDimensionNames(dimensionNames);
            WorldManager.getInstance().setDimensionRegistry(registry);

            SpecificTag dimensionNbt = provider.readNbtTag();

            // current active dimension
            String worldName = provider.readString();

            replacement.writeVarInt(numDimensions);
            replacement.writeStringArray(dimensionNames);
            replacement.writeNbt(dimensionCodec);
            replacement.writeNbt(dimensionNbt);
            replacement.writeString(worldName);

            long hashedSeed = provider.readLong();
            replacement.writeLong(hashedSeed);
            WorldManager.getInstance().enterWorld(worldName, findType(dimensionNbt), hashedSeed);
            replacement.copy(provider, VARINT);

            // extend view distance communicated to the client to the given value
            int viewDist = provider.readVarInt();
            WorldManager.getInstance().setServerViewDistance(viewDist);
            replacement.writeVarInt(Math.max(viewDist, Config.getExtendedRenderDistance()));

            if (Config.versionReporter().isAtLeast(Version.V1_18)) {
                replacement.copy(provider, VARINT, BOOL, BOOL, BOOL, BOOL);
            } else {
                replacement.copy(provider, BOOL, BOOL, BOOL, BOOL);
            }

            getConnectionManager().getEncryptionManager().sendImmediately(replacement);
            return false;
        });

        operators.put("Respawn", provider -> {
            SpecificTag dimensionNbt = provider.readNbtTag();
            String worldName = provider.readString();
            long hashedSeed = provider.readLong();
            WorldManager.getInstance().enterWorld(worldName, findType(dimensionNbt), hashedSeed);

            return true;
        });

        operators.put("SectionBlocksUpdate", provider -> {
            Coordinate3D pos = provider.readSectionCoordinates();
            WorldManager.getInstance().multiBlockChange(pos, provider);

            return true;
        });
    }

    /**
     * The server only sends the properties of the current dimension's type, which can be used to find the type in the
     * registry it sent before.
     */
    private static DimensionType findType(SpecificTag dimensionNbt) {
        DimensionType type = WorldManager.getInstance().getDimensionRegistry().getDimensionType(dimensionNbt.hashCode());
        return type != null ? type : DimensionType.unregistered(dimensionNbt.asCompound());
    }
}
