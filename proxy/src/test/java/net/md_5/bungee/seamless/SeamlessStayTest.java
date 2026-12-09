package net.md_5.bungee.seamless;

import static org.junit.jupiter.api.Assertions.*;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.md_5.bungee.protocol.DefinedPacket;
import net.md_5.bungee.protocol.ProtocolConstants;
import net.md_5.bungee.seamless.SeamlessSwitch.Ids;
import org.junit.jupiter.api.Test;

public class SeamlessStayTest
{

    // Aufbau wie ClientboundPlayerPositionPacket: ID, Position, Schwung, Drehung, Relative-Flags
    @Test
    public void stayPacketIsRelativeZero()
    {
        ByteBuf out = SeamlessState.writeStay( Unpooled.buffer(), 300 );
        assertEquals( 300, DefinedPacket.readVarInt( out ) );
        for ( int i = 0; i < 6; i++ )
        {
            assertEquals( 0.0, out.readDouble() );
        }
        assertEquals( 0.0F, out.readFloat() );
        assertEquals( 0.0F, out.readFloat() );
        int relatives = out.readInt();
        assertEquals( 0, out.readableBytes() );
        // X, Y, Z, Y_ROT, X_ROT, DELTA_X, DELTA_Y, DELTA_Z, aber nicht ROTATE_DELTA
        assertEquals( 0xFF, relatives );
        assertEquals( 0, relatives & 0x100 );
    }

    // Bewegungspakete liegen vor punch (26.3) und haben in allen Fassungen dieselbe Nummer
    @Test
    public void movePacketIdsStable()
    {
        int[] protocols =
        {
            ProtocolConstants.MINECRAFT_26_1, ProtocolConstants.MINECRAFT_26_2, ProtocolConstants.MINECRAFT_26_3, ProtocolConstants.MINECRAFT_26_4
        };
        for ( int protocol : protocols )
        {
            assertEquals( Ids.SB_MOVE_PLAYER_POS, Ids.serverboundBase( protocol, 30 ) );
            assertEquals( Ids.SB_MOVE_PLAYER_POS_ROT, Ids.serverboundBase( protocol, 31 ) );
            assertEquals( Ids.SB_MOVE_VEHICLE, Ids.serverboundBase( protocol, 34 ) );
            assertEquals( Ids.PLAYER_POSITION, Ids.clientboundBase( protocol, Ids.clientboundWire( protocol, Ids.PLAYER_POSITION ) ) );
        }
    }
}
