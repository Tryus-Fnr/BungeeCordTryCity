package net.md_5.bungee.seamless;

import static org.junit.jupiter.api.Assertions.*;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.md_5.bungee.protocol.DefinedPacket;
import net.md_5.bungee.protocol.ProtocolConstants;
import net.md_5.bungee.seamless.SeamlessSwitch.Ids;
import org.junit.jupiter.api.Test;

public class EntityIdRewriterTest
{

    private static final int CLIENT = 5;
    private static final int SERVER = 300000;
    private static final int P = ProtocolConstants.MINECRAFT_26_1;
    private static final int P26X2 = ProtocolConstants.MINECRAFT_26_2;
    private static final int P26X3 = ProtocolConstants.MINECRAFT_26_3;
    private static final int P26X4 = ProtocolConstants.MINECRAFT_26_4;

    private static ByteBuf packet(int id)
    {
        ByteBuf buf = Unpooled.buffer();
        DefinedPacket.writeVarInt( id, buf );
        return buf;
    }

    @Test
    public void entityDataChangesVarIntLength()
    {
        ByteBuf in = packet( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( SERVER, in );
        in.writeByte( 0xFF );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        assertNotNull( out );
        assertEquals( Ids.SET_ENTITY_DATA, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertEquals( 0xFF, out.readUnsignedByte() );
        assertFalse( out.isReadable() );
    }

    @Test
    public void otherEntitiesStayUntouched()
    {
        ByteBuf in = packet( Ids.SET_ENTITY_MOTION );
        DefinedPacket.writeVarInt( 1234, in );
        in.writeByte( 0 );
        assertNull( EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P ) );
    }

    @Test
    public void collisionIsSwapped()
    {
        // Ein Wesen auf dem neuen Server trägt zufällig die alte ID des Spielers
        ByteBuf in = packet( Ids.ROTATE_HEAD );
        DefinedPacket.writeVarInt( CLIENT, in );
        in.writeByte( 7 );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        DefinedPacket.readVarInt( out );
        assertEquals( SERVER, DefinedPacket.readVarInt( out ) );
        assertEquals( 7, out.readByte() );
    }

    @Test
    public void entityEventUsesFixedInt()
    {
        ByteBuf in = packet( Ids.ENTITY_EVENT );
        in.writeInt( SERVER );
        in.writeByte( 24 );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        DefinedPacket.readVarInt( out );
        assertEquals( CLIENT, out.readInt() );
        assertEquals( 24, out.readByte() );
    }

    @Test
    public void damageEventSourcesArePlusOne()
    {
        ByteBuf in = packet( Ids.DAMAGE_EVENT );
        DefinedPacket.writeVarInt( 42, in ); // getroffenes Wesen
        DefinedPacket.writeVarInt( 3, in ); // Schadensart
        DefinedPacket.writeVarInt( SERVER + 1, in ); // Verursacher = Spieler
        DefinedPacket.writeVarInt( 0, in ); // kein direkter Verursacher
        in.writeBoolean( false );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        DefinedPacket.readVarInt( out );
        assertEquals( 42, DefinedPacket.readVarInt( out ) );
        assertEquals( 3, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT + 1, DefinedPacket.readVarInt( out ) );
        assertEquals( 0, DefinedPacket.readVarInt( out ) );
        assertFalse( out.readBoolean() );
    }

    @Test
    public void projectileOwnerInAddEntity()
    {
        ByteBuf in = packet( Ids.ADD_ENTITY );
        DefinedPacket.writeVarInt( 777, in );
        DefinedPacket.writeUUID( UUID.randomUUID(), in );
        DefinedPacket.writeVarInt( 156, in ); // fishing_bobber
        in.writeDouble( 1 );
        in.writeDouble( 2 );
        in.writeDouble( 3 );
        in.writeByte( 0 ); // Bewegung = Nullvektor
        in.writeByte( 1 );
        in.writeByte( 2 );
        in.writeByte( 3 );
        DefinedPacket.writeVarInt( SERVER, in ); // Besitzer

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        assertNotNull( out );
        DefinedPacket.readVarInt( out );
        assertEquals( 777, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 16 );
        assertEquals( 156, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 24 + 1 + 3 );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertFalse( out.isReadable() );
    }

    private static ByteBuf addEntityWithOwner(int type, int owner)
    {
        ByteBuf in = packet( Ids.ADD_ENTITY );
        DefinedPacket.writeVarInt( 777, in );
        DefinedPacket.writeUUID( UUID.randomUUID(), in );
        DefinedPacket.writeVarInt( type, in );
        in.writeDouble( 1 );
        in.writeDouble( 2 );
        in.writeDouble( 3 );
        in.writeByte( 0 ); // Bewegung = Nullvektor
        in.writeByte( 1 );
        in.writeByte( 2 );
        in.writeByte( 3 );
        DefinedPacket.writeVarInt( owner, in );
        return in;
    }

    @Test
    public void entityTypesShiftIn26x2()
    {
        assertEquals( 53, Ids.entityType( 53, P26X2 ) ); // firework_rocket bleibt
        assertEquals( 129, Ids.entityType( 129, P26X2 ) ); // strider bleibt
        assertEquals( 131, Ids.entityType( 130, P26X2 ) ); // tadpole: sulfur_cube ist in 26.2 die 130
        assertEquals( 157, Ids.entityType( 156, P26X2 ) ); // fishing_bobber
        assertEquals( 156, Ids.entityType( 156, P ) );
    }

    @Test
    public void entityTypesShiftIn26x3()
    {
        assertEquals( 32, Ids.entityType( 32, P26X3 ) ); // creeper bleibt
        assertEquals( 34, Ids.entityType( 33, P26X3 ) ); // dark_oak_boat: cushion ist in 26.3 die 33
        assertEquals( 54, Ids.entityType( 53, P26X3 ) ); // firework_rocket
        assertEquals( 105, Ids.entityType( 104, P26X3 ) ); // polar_bear
        assertEquals( 108, Ids.entityType( 105, P26X3 ) ); // splash_potion: poplar_boat und poplar_chest_boat davor
        assertEquals( 132, Ids.entityType( 129, P26X3 ) ); // strider
        assertEquals( 134, Ids.entityType( 130, P26X3 ) ); // tadpole: sulfur_cube davor
        assertEquals( 160, Ids.entityType( 156, P26X3 ) ); // fishing_bobber
    }

    @Test
    public void packetIdsIn26x3()
    {
        // Stichproben aus GameProtocols/ConfigurationProtocols des 26.3-Clients
        assertEquals( 1, Ids.clientboundWire( P26X3, Ids.ADD_ENTITY ) );
        assertEquals( 38, Ids.clientboundWire( P26X3, Ids.FORGET_LEVEL_CHUNK ) );
        assertEquals( 84, Ids.clientboundWire( P26X3, Ids.RESPAWN ) );
        assertEquals( 101, Ids.clientboundWire( P26X3, Ids.SET_ENTITY_DATA ) );
        assertEquals( 120, Ids.clientboundWire( P26X3, Ids.START_CONFIGURATION ) );
        assertEquals( 142, Ids.clientboundWire( P26X3, Ids.CLEAR_DIALOG ) );
        assertEquals( 37, Ids.clientboundWire( P26X3, Ids.ADD_TRANSIENT_BLOCK ) );
        assertEquals( 83, Ids.clientboundWire( P26X3, Ids.POST_EFFECTS ) );
        assertEquals( 123, Ids.clientboundWire( P26X3, Ids.SWING_ANIMATION ) );
        assertEquals( 44, Ids.serverboundWire( P26X3, Ids.SB_PLAYER_LOADED ) );
        assertEquals( 50, Ids.serverboundWire( P26X3, Ids.SB_RESOURCE_PACK ) );
        assertEquals( 46, Ids.serverboundWire( P26X3, Ids.SB_PUNCH ) );
        assertEquals( -1, Ids.serverboundWire( P26X3, Ids.SB_SWING ) );
        assertEquals( 64, Ids.serverboundWire( P26X3, 64 ) ); // teleport_to_entity
        assertEquals( 7, Ids.configWire( P26X3, Ids.CFG_REGISTRY_DATA ) );
        assertEquals( 10, Ids.configWire( P26X3, Ids.CFG_POST_EFFECTS ) );
        assertEquals( 13, Ids.configWire( P26X3, Ids.CFG_UPDATE_ENABLED_FEATURES ) );
        assertEquals( 20, Ids.configWire( P26X3, Ids.CFG_CODE_OF_CONDUCT ) );
        // Hin und zurück für jede Nummer, ältere Fassungen unverändert
        for ( int wire = 0; wire < 144; wire++ )
        {
            assertEquals( wire, Ids.clientboundWire( P26X3, Ids.clientboundBase( P26X3, wire ) ) );
        }
        for ( int wire = 0; wire < 69; wire++ )
        {
            assertEquals( wire, Ids.serverboundWire( P26X3, Ids.serverboundBase( P26X3, wire ) ) );
        }
        assertEquals( -1, Ids.clientboundBase( P26X3, 144 ) );
        assertEquals( Ids.RESPAWN, Ids.clientboundWire( P26X2, Ids.RESPAWN ) );
        assertEquals( Ids.CFG_UPDATE_TAGS, Ids.configBase( P, Ids.CFG_UPDATE_TAGS ) );
    }

    @Test
    public void entityDataIn26x3()
    {
        ByteBuf in = packet( 101 ); // set_entity_data in 26.3
        DefinedPacket.writeVarInt( SERVER, in );
        in.writeByte( 0xFF );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P26X3 );
        assertNotNull( out );
        assertEquals( 101, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        // 99 ist in 26.3 set_default_spawn_position, keine Entity-ID
        ByteBuf other = packet( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( SERVER, other );
        assertNull( EntityIdRewriter.rewriteClientbound( other, SERVER, CLIENT, P26X3 ) );
    }

    @Test
    public void swingAnimationIn26x3()
    {
        ByteBuf in = packet( 123 );
        DefinedPacket.writeVarInt( SERVER, in );
        DefinedPacket.writeVarInt( 0, in ); // Hand
        DefinedPacket.writeVarInt( 2, in ); // Animation

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P26X3 );
        assertNotNull( out );
        assertEquals( 123, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertEquals( 0, DefinedPacket.readVarInt( out ) );
        assertEquals( 2, DefinedPacket.readVarInt( out ) );
    }

    @Test
    public void projectileOwnerIn26x3()
    {
        // fishing_bobber ist in 26.3 Typ 160, die Spieler-Figur 159
        ByteBuf in = addEntityWithOwner( 160, SERVER ); // add_entity ist auch in 26.3 die 1
        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P26X3 );
        assertNotNull( out );
        DefinedPacket.readVarInt( out );
        DefinedPacket.readVarInt( out );
        out.skipBytes( 16 );
        assertEquals( 160, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 24 + 1 + 3 );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertNull( EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 159, SERVER ), SERVER, CLIENT, P26X3 ) );
    }

    @Test
    public void serverboundIn26x3()
    {
        // player_command bleibt in 26.3 die 42
        ByteBuf in = packet( Ids.SB_PLAYER_COMMAND );
        DefinedPacket.writeVarInt( CLIENT, in );
        DefinedPacket.writeVarInt( 1, in );
        ByteBuf out = EntityIdRewriter.rewriteServerbound( in, CLIENT, SERVER, P26X3 );
        assertNotNull( out );
        DefinedPacket.readVarInt( out );
        assertEquals( SERVER, DefinedPacket.readVarInt( out ) );
    }

    @Test
    public void configPacketsBecomePlayPacketsIn26x3()
    {
        // clear_dialog: Konfig 18 -> Spiel 142 in 26.3
        ByteBuf raw = packet( 18 );
        ByteBuf play = SeamlessState.configToPlay( raw, P26X3 );
        assertNotNull( play );
        assertEquals( 142, DefinedPacket.readVarInt( play ) );
        assertFalse( play.isReadable() );
        // post_effects: Konfig 10 -> Spiel 83, Inhalt bleibt
        ByteBuf effects = packet( 10 );
        DefinedPacket.writeVarInt( 0, effects );
        play = SeamlessState.configToPlay( effects, P26X3 );
        assertEquals( 83, DefinedPacket.readVarInt( play ) );
        assertEquals( 0, DefinedPacket.readVarInt( play ) );
        // In 26.1 ist 10 store_cookie
        assertEquals( Ids.STORE_COOKIE, DefinedPacket.readVarInt( SeamlessState.configToPlay( packet( 10 ), P ) ) );
    }

    @Test
    public void projectileOwnerIn26x2()
    {
        // fishing_bobber ist in 26.2 Typ 157
        ByteBuf out = EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 157, SERVER ), SERVER, CLIENT, P26X2 );
        assertNotNull( out );
        DefinedPacket.readVarInt( out );
        assertEquals( 777, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 16 );
        assertEquals( 157, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 24 + 1 + 3 );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertFalse( out.isReadable() );
    }

    @Test
    public void playerTypeIsNoOwnerIn26x2()
    {
        // 156 ist in 26.2 der Spieler: dessen "data" ist keine Besitzer-ID
        assertNull( EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 156, SERVER ), SERVER, CLIENT, P26X2 ) );
    }

    @Test
    public void passengersList()
    {
        ByteBuf in = packet( Ids.SET_PASSENGERS );
        DefinedPacket.writeVarInt( 99, in );
        DefinedPacket.writeVarInt( 2, in );
        DefinedPacket.writeVarInt( SERVER, in );
        DefinedPacket.writeVarInt( 100, in );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        DefinedPacket.readVarInt( out );
        assertEquals( 99, DefinedPacket.readVarInt( out ) );
        assertEquals( 2, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertEquals( 100, DefinedPacket.readVarInt( out ) );
    }

    @Test
    public void serverboundPlayerCommand()
    {
        ByteBuf in = packet( Ids.SB_PLAYER_COMMAND );
        DefinedPacket.writeVarInt( CLIENT, in );
        DefinedPacket.writeVarInt( 1, in );
        DefinedPacket.writeVarInt( 0, in );

        ByteBuf out = EntityIdRewriter.rewriteServerbound( in, CLIENT, SERVER, P );
        DefinedPacket.readVarInt( out );
        assertEquals( SERVER, DefinedPacket.readVarInt( out ) );
        assertEquals( 1, DefinedPacket.readVarInt( out ) );
        assertEquals( 0, DefinedPacket.readVarInt( out ) );
    }

    @Test
    public void sameIdsDoNothing()
    {
        ByteBuf in = packet( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( CLIENT, in );
        assertNull( EntityIdRewriter.rewriteClientbound( in, CLIENT, CLIENT, P ) );
    }

    private static ByteBuf fireworkData(int attached, boolean withAngle)
    {
        ByteBuf in = packet( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( 4711, in ); // die Rakete selbst
        in.writeByte( 8 ); // Index 8: ItemStack, hier nur ein paar Bytes als Platzhalter
        DefinedPacket.writeVarInt( 7, in );
        in.writeBytes( new byte[]
        {
            1, 9, 19, 2, 3
        } );
        in.writeByte( Ids.FIREWORK_ATTACHED_INDEX );
        DefinedPacket.writeVarInt( Ids.SERIALIZER_OPTIONAL_UNSIGNED_INT, in );
        DefinedPacket.writeVarInt( attached + 1, in );
        if ( withAngle )
        {
            in.writeByte( 10 );
            DefinedPacket.writeVarInt( 8, in );
            in.writeBoolean( false );
        }
        in.writeByte( 0xFF );
        return in;
    }

    @Test
    public void fireworkTargetIsRewritten()
    {
        ByteBuf out = EntityIdRewriter.rewriteFireworkTarget( fireworkData( SERVER, true ), SERVER, CLIENT );
        assertNotNull( out );
        ByteBuf expected = fireworkData( CLIENT, true );
        assertEquals( expected, out );
    }

    @Test
    public void fireworkTargetAtEnd()
    {
        ByteBuf out = EntityIdRewriter.rewriteFireworkTarget( fireworkData( SERVER, false ), SERVER, CLIENT );
        assertEquals( fireworkData( CLIENT, false ), out );
    }

    @Test
    public void fireworkOfOtherPlayerStays()
    {
        assertNull( EntityIdRewriter.rewriteFireworkTarget( fireworkData( 1234, true ), SERVER, CLIENT ) );
    }

    @Test
    public void readerIndexIsLeftAlone()
    {
        ByteBuf in = packet( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( SERVER, in );
        int before = in.readerIndex();
        EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P );
        assertEquals( before, in.readerIndex() );
    }

    @Test
    public void entityTypesShiftIn26x4()
    {
        // Zahlen aus EntityTypes von 26.4-snapshot-10
        assertEquals( 32, Ids.entityType( 32, P26X4 ) ); // creeper bleibt
        assertEquals( 54, Ids.entityType( 53, P26X4 ) ); // firework_rocket wie in 26.3
        assertEquals( 56, Ids.entityType( 55, P26X4 ) ); // frog bleibt vor frostbite
        assertEquals( 58, Ids.entityType( 56, P26X4 ) ); // furnace_minecart: frostbite ist in 26.4 die 57
        assertEquals( 69, Ids.entityType( 67, P26X4 ) ); // husk
        assertEquals( 71, Ids.entityType( 68, P26X4 ) ); // illusioner: ice_ball ist in 26.4 die 70
        assertEquals( 110, Ids.entityType( 105, P26X4 ) ); // splash_potion
        assertEquals( 136, Ids.entityType( 130, P26X4 ) ); // tadpole
        assertEquals( 162, Ids.entityType( 156, P26X4 ) ); // fishing_bobber
        assertEquals( 70, Ids.entityType( Ids.ICE_BALL, P26X4 ) );
        assertEquals( -1, Ids.entityType( Ids.ICE_BALL, P26X3 ) );
        assertEquals( 57, Ids.entityType( 56, P26X3 ) ); // 26.3 unverändert
    }

    @Test
    public void packetIdsIn26x4()
    {
        // Stichproben aus GameProtocols/ConfigurationProtocols von 26.4-snapshot-10,
        // die BungeeCord-Pakete darunter decken sich mit Protocol (26.4)
        assertEquals( 1, Ids.clientboundWire( P26X4, Ids.ADD_ENTITY ) );
        assertEquals( 2, Ids.clientboundWire( P26X4, Ids.ADD_ENTITY_MOTION ) );
        assertEquals( 3, Ids.clientboundWire( P26X4, Ids.ANIMATE ) );
        assertEquals( 17, Ids.clientboundWire( P26X4, Ids.COMMANDS ) );
        assertEquals( 38, Ids.clientboundWire( P26X4, Ids.ADD_TRANSIENT_BLOCK ) );
        assertEquals( 39, Ids.clientboundWire( P26X4, Ids.FORGET_LEVEL_CHUNK ) );
        assertEquals( 84, Ids.clientboundWire( P26X4, Ids.POST_EFFECTS ) );
        assertEquals( 85, Ids.clientboundWire( P26X4, Ids.RESPAWN ) );
        assertEquals( 102, Ids.clientboundWire( P26X4, Ids.SET_ENTITY_DATA ) );
        assertEquals( 121, Ids.clientboundWire( P26X4, Ids.START_CONFIGURATION ) );
        assertEquals( 124, Ids.clientboundWire( P26X4, Ids.SWING_ANIMATION ) );
        assertEquals( 143, Ids.clientboundWire( P26X4, Ids.CLEAR_DIALOG ) );
        assertEquals( -1, Ids.clientboundWire( P26X3, Ids.ADD_ENTITY_MOTION ) );
        // Client -> Server wie in 26.3
        assertEquals( 42, Ids.serverboundWire( P26X4, Ids.SB_PLAYER_COMMAND ) );
        assertEquals( 44, Ids.serverboundWire( P26X4, Ids.SB_PLAYER_LOADED ) );
        assertEquals( 46, Ids.serverboundWire( P26X4, Ids.SB_PUNCH ) );
        assertEquals( 50, Ids.serverboundWire( P26X4, Ids.SB_RESOURCE_PACK ) );
        // Konfiguration: commands hinten dazu
        assertEquals( 7, Ids.configWire( P26X4, Ids.CFG_REGISTRY_DATA ) );
        assertEquals( 10, Ids.configWire( P26X4, Ids.CFG_POST_EFFECTS ) );
        assertEquals( 18, Ids.configWire( P26X4, Ids.CFG_CLEAR_DIALOG ) );
        assertEquals( 20, Ids.configWire( P26X4, Ids.CFG_CODE_OF_CONDUCT ) );
        assertEquals( 21, Ids.configWire( P26X4, Ids.CFG_COMMANDS ) );
        assertEquals( -1, Ids.configWire( P26X3, Ids.CFG_COMMANDS ) );
        assertEquals( -1, Ids.configBase( P26X3, 21 ) );
        for ( int wire = 0; wire < 145; wire++ )
        {
            assertEquals( wire, Ids.clientboundWire( P26X4, Ids.clientboundBase( P26X4, wire ) ) );
        }
        for ( int wire = 0; wire < 69; wire++ )
        {
            assertEquals( wire, Ids.serverboundWire( P26X4, Ids.serverboundBase( P26X4, wire ) ) );
        }
        for ( int wire = 0; wire < 22; wire++ )
        {
            assertEquals( wire, Ids.configWire( P26X4, Ids.configBase( P26X4, wire ) ) );
        }
        assertEquals( -1, Ids.clientboundBase( P26X4, 145 ) );
        assertTrue( SeamlessSwitch.supportsVersion( P26X4 ) );
    }

    @Test
    public void addEntityMotionIn26x4()
    {
        // add_entity_motion: Entity-ID, dann Vec3 (LpVec3, 0 = Nullvektor)
        ByteBuf in = packet( 2 );
        DefinedPacket.writeVarInt( SERVER, in );
        in.writeByte( 0 );

        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P26X4 );
        assertNotNull( out );
        assertEquals( 2, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertEquals( 0, out.readByte() );
        assertFalse( out.isReadable() );
    }

    @Test
    public void entityDataIn26x4()
    {
        ByteBuf in = packet( 102 ); // set_entity_data in 26.4
        DefinedPacket.writeVarInt( SERVER, in );
        in.writeByte( 0xFF );
        ByteBuf out = EntityIdRewriter.rewriteClientbound( in, SERVER, CLIENT, P26X4 );
        assertNotNull( out );
        assertEquals( 102, DefinedPacket.readVarInt( out ) );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        // 100 ist in 26.4 set_default_spawn_position, keine Entity-ID
        ByteBuf other = packet( 100 );
        DefinedPacket.writeVarInt( SERVER, other );
        assertNull( EntityIdRewriter.rewriteClientbound( other, SERVER, CLIENT, P26X4 ) );
    }

    @Test
    public void iceBallOwnerIn26x4()
    {
        // ice_ball (70) ist ein Wurfgeschoss: data = Werfer
        ByteBuf out = EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 70, SERVER ), SERVER, CLIENT, P26X4 );
        assertNotNull( out );
        DefinedPacket.readVarInt( out );
        DefinedPacket.readVarInt( out );
        out.skipBytes( 16 );
        assertEquals( 70, DefinedPacket.readVarInt( out ) );
        out.skipBytes( 24 + 1 + 3 );
        assertEquals( CLIENT, DefinedPacket.readVarInt( out ) );
        assertFalse( out.isReadable() );
        // fishing_bobber ist in 26.4 die 162, der Spieler 161
        assertNotNull( EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 162, SERVER ), SERVER, CLIENT, P26X4 ) );
        assertNull( EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 161, SERVER ), SERVER, CLIENT, P26X4 ) );
        // In 26.3 ist 70 interaction, kein Besitzer
        assertNull( EntityIdRewriter.rewriteClientbound( addEntityWithOwner( 70, SERVER ), SERVER, CLIENT, P26X3 ) );
    }

    @Test
    public void configPacketsBecomePlayPacketsIn26x4()
    {
        // commands: Konfig 21 -> Spiel 17, Inhalt bleibt
        ByteBuf commands = packet( 21 );
        commands.writeBytes( new byte[]
        {
            1, 0, 0, 0
        } );
        ByteBuf play = SeamlessState.configToPlay( commands, P26X4 );
        assertNotNull( play );
        assertEquals( 17, DefinedPacket.readVarInt( play ) );
        assertEquals( 4, play.readableBytes() );
        // clear_dialog: Konfig 18 -> Spiel 143
        assertEquals( 143, DefinedPacket.readVarInt( SeamlessState.configToPlay( packet( 18 ), P26X4 ) ) );
        // In 26.3 gibt es Konfig 21 nicht
        assertNull( SeamlessState.configToPlay( packet( 21 ), P26X3 ) );
    }
}
