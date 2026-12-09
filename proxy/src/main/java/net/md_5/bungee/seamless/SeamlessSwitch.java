package net.md_5.bungee.seamless;

import com.google.common.collect.MapMaker;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.regex.Pattern;
import net.md_5.bungee.BungeeCord;
import net.md_5.bungee.UserConnection;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.protocol.DefinedPacket;
import net.md_5.bungee.protocol.ProtocolConstants;

/**
 * TryCity: Serverwechsel ohne Ladebildschirm.
 *
 * Der Client bleibt beim Wechsel im PLAY-Zustand. Die Konfigurationsphase des
 * neuen Servers beantwortet der Proxy selbst, Login und Respawn gehen nicht an
 * den Client. Danach räumt der Proxy die Reste des alten Servers weg und
 * schreibt die eigene Entity-ID des Spielers um, weil der Client seine alte ID
 * behält.
 *
 * Abgeschaltet, solange nicht {@code -Dtrycity.seamless=true} gesetzt ist. Ohne
 * Schalter verhält sich der Proxy genau wie normales BungeeCord.
 */
public final class SeamlessSwitch
{

    public static final boolean ENABLED = Boolean.getBoolean( "trycity.seamless" );
    public static final boolean DEBUG = Boolean.getBoolean( "trycity.seamless.debug" );
    public static final long FREEZE_TIMEOUT_MS = Long.getLong( "trycity.seamless.freezeTimeoutMs", 3000L );
    public static final long GHOST_CLEANUP_DELAY_MS = Long.getLong( "trycity.seamless.ghostDelayMs", 5000L );
    // Entity-IDs ab hier (die obersten 16) bleiben beim Client über einen Wechsel mit behaltener Position stehen: Marker,
    // die der neue Server mit derselben ID gleich neu schickt (SMPGlobal: Grenzwand-Shader). Er ersetzt sie in einem
    // Bündel, so ist nie ein Bild ohne sie. Was er nicht neu schickt, nimmt der Proxy kurz nach der Freigabe weg.
    public static final int CARRIED_ENTITY_ID_MIN = 0x7FFFFFF0;
    public static final long CARRIED_ENTITY_GRACE_MS = 1000L;
    // Übertritt an einer Regionsgrenze: setzt der neue Server den Spieler auf eine Stelle seines eigenen Weges und ist der
    // Client höchstens so weit (Blöcke) davon weg, bleibt der Client stehen und läuft ohne Halt weiter (0 = aus).
    // Den Server holt der Proxy danach Schritt für Schritt nach (je Tick einer).
    public static final double KEEP_POSITION_BLOCKS = Double.parseDouble( System.getProperty( "trycity.seamless.keepPositionBlocks", "24" ) );
    // So nah muss das Ankunftsziel an einer Stelle liegen, die der Client zuletzt gemeldet hat (sonst: Teleport, kein Übertritt)
    public static final double KEEP_PATH_BLOCKS = 2.0;
    // Schrittweite beim Nachholen: der Server nimmt im i-ten Bewegungspaket eines Ticks höchstens 10 * Wurzel(i) Blöcke
    // ab Tickbeginn an (Leaf 26.1.2 gemessen: 16 Blöcke in 2 Paketen = "moved too quickly"). 7 hält auch, wenn zwei
    // Schritte in denselben Tick fallen (14 < 14,1).
    public static final double CATCH_UP_STEP = 7.0;
    // Gleiten über den Wechsel: so lange hält der Proxy das Gleiten beim Client, bis der neue Server es übernimmt. Der
    // kann erst, wenn die Elytra aus den Spielerdaten da ist (SMPGlobal lädt sie nach dem Join, meist 0,5 bis 1,5 s).
    // Unter 4 s bleiben: so lange lässt Vanilla einen Nicht-Gleitenden ohne allow-flight schweben (80 Ticks).
    public static final long GLIDE_HOLD_MS = Long.getLong( "trycity.seamless.glideHoldMs", 3000L );
    // Abstand der Versuche, dem Server das Gleiten zu melden, und wie lange er danach ohne Rückzieher gleiten muss
    public static final long GLIDE_RETRY_MS = 250L;
    public static final long GLIDE_STABLE_MS = 300L;
    // Hängt der Zielserver so lange in der abgefangenen Konfiguration oder vor dem Login, geht es zurück in eine Lobby (0 = aus)
    public static final long SWITCH_TIMEOUT_MS = Long.getLong( "trycity.seamless.switchTimeoutMs", 10000L );
    // Nur Wechsel zwischen Servern, deren Name hierauf passt (beide Seiten)
    private static final Pattern SERVERS = Pattern.compile( System.getProperty( "trycity.seamless.servers", ".*" ) );
    // Floodgate vergibt Bedrock-Spielern UUIDs mit diesem Anfang
    private static final String FLOODGATE_PREFIX = "00000000-0000-0000-0009";
    // Nachrichten, die der Client nur beim Welt-Join schickt; nach einem nahtlosen Wechsel reicht der Proxy sie nach
    // update_state trägt "Sprachchat aus"; ohne ihn hielte der neue Server einen abgeschalteten Spieler für eingeschaltet
    private static final Set<String> REPLAY_CHANNELS = new HashSet<>( Arrays.asList( System.getProperty( "trycity.seamless.replayChannels", "voicechat:request_secret,voicechat:update_state" ).split( "," ) ) );
    // Gesetzt, solange der Proxy Client-Nachrichten nachreicht. Die Voice-Brücke im Proxy-Plugin fragt das per
    // Reflection ab: ein nachgereichtes request_secret heißt, der Client ist noch mit dem Sprachchat verbunden.
    static final ThreadLocal<Boolean> REPLAYING = new ThreadLocal<>();
    // Fingerabdruck der Registries je Zielserver (und Pack-Antwort des Clients) aus der letzten Konfiguration dort.
    // Schlüssel ist das ServerInfo-Objekt selbst (Identität, schwach gehalten), nicht der Name: CloudNet legt beim
    // Start eines Dienstes ein neues an. Ein Stand von vor dem Neustart (z. B. vor einem neuen Datapack) verfällt
    // damit von allein, statt bis zum nächsten normalen Wechsel jeden Versuch zu verhindern.
    // Innerer Schlüssel: Protokoll des Clients + Pack-Antwort. ViaVersion auf dem Backend übersetzt die Registries je
    // Client-Fassung; ohne Protokoll teilten sich Clients mit gleicher Pack-Antwort einen Stand, und wer die andere
    // Fassung hatte, bekam bei jedem Wechsel "Registries dort anders" (Live-Log 28.10.2026).
    private static final ConcurrentMap<ServerInfo, Map<String, ConfigFingerprint>> SERVER_FINGERPRINTS = new MapMaker().weakKeys().makeMap();
    //
    private static volatile boolean floodgateLooked;
    private static volatile Object floodgateApi;
    private static volatile Method floodgateCheck;

    private SeamlessSwitch()
    {
    }

    public static boolean isReplayChannel(String tag)
    {
        return REPLAY_CHANNELS.contains( tag );
    }

    // true nur im PluginMessageEvent einer nachgereichten Client-Nachricht (gleicher Thread)
    public static boolean isReplaying()
    {
        return REPLAYING.get() != null;
    }

    static void rememberFingerprint(ServerInfo server, int protocolVersion, byte[] knownPacksReply, ConfigFingerprint fingerprint)
    {
        if ( server != null && knownPacksReply != null && fingerprint != null )
        {
            SERVER_FINGERPRINTS.computeIfAbsent( server, key -> new ConcurrentHashMap<>() ).put( fingerprintKey( protocolVersion, knownPacksReply ), fingerprint );
        }
    }

    // null = seit dem letzten Start dieses Servers noch nie mit dieser Client-Fassung dort konfiguriert
    static ConfigFingerprint knownFingerprint(ServerInfo server, int protocolVersion, byte[] knownPacksReply)
    {
        Map<String, ConfigFingerprint> known = server == null ? null : SERVER_FINGERPRINTS.get( server );
        return known == null ? null : known.get( fingerprintKey( protocolVersion, knownPacksReply ) );
    }

    static String fingerprintKey(int protocolVersion, byte[] knownPacksReply)
    {
        return protocolVersion + ":" + Arrays.hashCode( knownPacksReply );
    }

    // Nur für diese Protokollfassungen sind die Paketnummern unten geprüft (26.1.x, 26.2, 26.3, 26.4)
    public static boolean supportsVersion(int protocolVersion)
    {
        return protocolVersion == ProtocolConstants.MINECRAFT_26_1 || protocolVersion == ProtocolConstants.MINECRAFT_26_2
                || protocolVersion == ProtocolConstants.MINECRAFT_26_3 || protocolVersion == ProtocolConstants.MINECRAFT_26_4;
    }

    public static boolean serverAllowed(String name)
    {
        return name != null && SERVERS.matcher( name ).matches();
    }

    public static boolean isBedrock(UUID uuid)
    {
        return uuid != null && uuid.toString().startsWith( FLOODGATE_PREFIX );
    }

    // Auch Bedrock-Spieler mit verknüpftem Java-Konto (Java-UUID): bei Floodgate selbst nachfragen
    public static boolean isFloodgatePlayer(UUID uuid)
    {
        if ( isBedrock( uuid ) )
        {
            return true;
        }
        if ( !floodgateLooked )
        {
            lookUpFloodgate();
        }
        if ( floodgateCheck == null || uuid == null )
        {
            return false;
        }
        try
        {
            return Boolean.TRUE.equals( floodgateCheck.invoke( floodgateApi, uuid ) );
        } catch ( ReflectiveOperationException | RuntimeException ex )
        {
            return false;
        }
    }

    private static synchronized void lookUpFloodgate()
    {
        if ( floodgateLooked )
        {
            return;
        }
        floodgateLooked = true;
        Plugin plugin = ProxyServer.getInstance().getPluginManager().getPlugin( "floodgate" );
        if ( plugin == null )
        {
            return;
        }
        try
        {
            Class<?> api = Class.forName( "org.geysermc.floodgate.api.FloodgateApi", true, plugin.getClass().getClassLoader() );
            floodgateApi = api.getMethod( "getInstance" ).invoke( null );
            floodgateCheck = api.getMethod( "isFloodgatePlayer", UUID.class );
        } catch ( ReflectiveOperationException | RuntimeException | LinkageError ex )
        {
            BungeeCord.getInstance().getLogger().log( Level.WARNING, "[seamless] Floodgate-API nicht nutzbar, erkenne Bedrock nur an der UUID", ex );
        }
    }

    public static void debug(UserConnection con, String message)
    {
        if ( DEBUG )
        {
            BungeeCord.getInstance().getLogger().log( Level.INFO, "[seamless] {0}: {1}", new Object[]
            {
                con.getName(), message
            } );
        }
    }

    public static void info(UserConnection con, String message)
    {
        BungeeCord.getInstance().getLogger().log( Level.INFO, "[seamless] {0}: {1}", new Object[]
        {
            con.getName(), message
        } );
    }

    /*========================================================================*/
    // Hilfen für rohe Pakete (Paket-Nummer + Nutzlast, ohne Längenpräfix)

    public static ByteBuf packet(int packetId)
    {
        ByteBuf buf = Unpooled.buffer();
        DefinedPacket.writeVarInt( packetId, buf );
        return buf;
    }

    public static int peekPacketId(ByteBuf buf)
    {
        int index = buf.readerIndex();
        try
        {
            return DefinedPacket.readVarInt( buf );
        } finally
        {
            buf.readerIndex( index );
        }
    }

    public static long chunkKey(int x, int z)
    {
        return ( x & 0xFFFFFFFFL ) | ( ( z & 0xFFFFFFFFL ) << 32 );
    }

    public static int chunkX(long key)
    {
        return (int) key;
    }

    public static int chunkZ(long key)
    {
        return (int) ( key >>> 32 );
    }

    public static int varIntSize(int value)
    {
        int size = 1;
        while ( ( value & ~0x7F ) != 0 )
        {
            size++;
            value >>>= 7;
        }
        return size;
    }

    /*========================================================================*/

    /**
     * Paketnummern für Protokoll 775 (Minecraft 26.1.x), aus dem Datengenerator
     * von 26.1.2 und gegen den Client-Code geprüft. Für 776 (26.2) gleich: Paket-
     * Reihenfolge in GameProtocols/ConfigurationProtocols, Metadaten-Serializer und
     * -Indizes stimmen in beiden Client-Jars überein. Nur die Entity-Typen verschieben
     * sich, siehe {@link #entityType}.
     *
     * Ab 777 (26.3) verschieben sich auch die Paketnummern. Die Konstanten hier bleiben
     * die von 26.1/26.2 ("Grundnummer"): gelesene Nummern laufen durch die *Base-Methoden,
     * geschriebene durch die *Wire-Methoden. Pakete, die es erst ab 26.3 gibt, haben
     * Grundnummern ab 200. Paketformate, Metadaten-Serializer und -Indizes sind in
     * 26.3 gleich geblieben (Client-Jars 26.2/26.3 verglichen); DYE_COLOR kam hinten dazu.
     *
     * 778 (26.4) gegen 26.3, aus GameProtocols/ConfigurationProtocols/EntityTypes von
     * 26.4-snapshot-10 (Paketnummern gegen die 26.4-Nummern in BungeeCords Protocol
     * gegengeprüft): Server -> Client neu add_entity_motion (Entity-ID vorn) an Stelle 2,
     * in der Konfiguration commands hinten dazu. Client -> Server unverändert. Neue
     * Entity-Typen frostbite und ice_ball (Wurfgeschoss, add_entity-"data" = Werfer).
     * Formate der hier gelesenen Pakete, Metadaten-Serializer und -Indizes sind gleich;
     * entity_position_sync hat hinten yHeadRot dazubekommen, die ID steht weiter vorn.
     */
    public static final class Ids
    {

        private Ids()
        {
        }

        // Neue Entity-Typen, ab denen alle späteren weiterrücken (Nummern in 26.1-Zählung = erster verschobener Typ)
        // 26.2: sulfur_cube vor tadpole
        private static final int TADPOLE_26_1 = 130;
        // 26.3: cushion vor dark_oak_boat, poplar_boat und poplar_chest_boat vor splash_potion
        private static final int DARK_OAK_BOAT_26_1 = 33;
        private static final int SPLASH_POTION_26_1 = 105;
        // 26.4: frostbite vor furnace_minecart, ice_ball vor illusioner
        private static final int FURNACE_MINECART_26_1 = 56;
        private static final int ILLUSIONER_26_1 = 68;

        // Entity-Typen, die es in 26.1 nicht gibt: eigene Grundnummern ab 1000
        public static final int ICE_BALL = 1000;
        private static final int ICE_BALL_26_4 = 70;

        // Entity-Typ-ID aus 26.1 (Konstanten unten) in die des Client-Protokolls umrechnen; -1 = gibt es dort nicht
        public static int entityType(int type26x1, int protocol)
        {
            if ( type26x1 >= 1000 )
            {
                return type26x1 == ICE_BALL && protocol >= ProtocolConstants.MINECRAFT_26_4 ? ICE_BALL_26_4 : -1;
            }
            int type = type26x1;
            if ( protocol >= ProtocolConstants.MINECRAFT_26_3 )
            {
                if ( type26x1 >= DARK_OAK_BOAT_26_1 )
                {
                    type++;
                }
                if ( type26x1 >= SPLASH_POTION_26_1 )
                {
                    type += 2;
                }
            }
            if ( protocol >= ProtocolConstants.MINECRAFT_26_2 && type26x1 >= TADPOLE_26_1 )
            {
                type++;
            }
            if ( protocol >= ProtocolConstants.MINECRAFT_26_4 )
            {
                if ( type26x1 >= FURNACE_MINECART_26_1 )
                {
                    type++;
                }
                if ( type26x1 >= ILLUSIONER_26_1 )
                {
                    type++;
                }
            }
            return type;
        }

        /*====================================================================*/
        // Paketnummern je Client-Fassung

        private static final class Table
        {

            // Index = Nummer auf der Leitung -> Grundnummer (-1 = unbekannt)
            private final int[] toBase;
            // Index = Grundnummer -> Nummer auf der Leitung (-1 = gibt es in dieser Fassung nicht)
            private final int[] toWire;

            private Table(int[] toBase, int[] toWire)
            {
                this.toBase = toBase;
                this.toWire = toWire;
            }

            private int base(int wireId)
            {
                return wireId >= 0 && wireId < toBase.length ? toBase[wireId] : -1;
            }

            private int wire(int baseId)
            {
                return baseId >= 0 && baseId < toWire.length ? toWire[baseId] : -1;
            }
        }

        /*
         * baseCount = Anzahl Pakete in 26.1/26.2; added = {Nummer in der neuen Fassung, Grundnummer},
         * nach Nummer sortiert; removed = Grundnummern, die es nicht mehr gibt. Alle anderen Pakete
         * behalten ihre Reihenfolge und rücken entsprechend nach.
         */
        private static Table table(int baseCount, int[][] added, int... removed)
        {
            int wireCount = baseCount - removed.length + added.length;
            int[] toBase = new int[ wireCount ];
            int[] toWire = new int[ 256 ];
            Arrays.fill( toWire, -1 );
            int base = 0;
            int next = 0;
            for ( int wire = 0; wire < wireCount; wire++ )
            {
                if ( next < added.length && added[next][0] == wire )
                {
                    toBase[wire] = added[next][1];
                    toWire[added[next][1]] = wire;
                    next++;
                    continue;
                }
                while ( contains( removed, base ) )
                {
                    base++;
                }
                toBase[wire] = base;
                toWire[base] = wire;
                base++;
            }
            return new Table( toBase, toWire );
        }

        private static boolean contains(int[] values, int value)
        {
            for ( int v : values )
            {
                if ( v == value )
                {
                    return true;
                }
            }
            return false;
        }

        // Erst ab 26.3: PLAY, Server -> Client
        public static final int ADD_TRANSIENT_BLOCK = 200;
        public static final int POST_EFFECTS = 201;
        public static final int SWING_ANIMATION = 202;
        // Erst ab 26.4: PLAY, Server -> Client (Entity-ID vorn)
        public static final int ADD_ENTITY_MOTION = 203;
        // Erst ab 26.3: PLAY, Client -> Server (ersetzt SB_SWING)
        public static final int SB_PUNCH = 200;
        // Erst ab 26.3: CONFIGURATION, Server -> Client
        public static final int CFG_POST_EFFECTS = 200;
        // Erst ab 26.4: CONFIGURATION, Server -> Client (gleiches Format wie COMMANDS im Spiel)
        public static final int CFG_COMMANDS = 201;
        // Bis 26.2: PLAY, Client -> Server
        public static final int SB_SWING = 63;

        // 26.3 gegen 26.2, aus GameProtocols/ConfigurationProtocols beider Client-Jars.
        // Konfiguration Client -> Server ist unverändert.
        private static final Table PLAY_CLIENTBOUND_26_3 = table( 141, new int[][]
        {
            {
                37, ADD_TRANSIENT_BLOCK
            },
            {
                83, POST_EFFECTS
            },
            {
                123, SWING_ANIMATION
            }
        } );
        private static final Table PLAY_SERVERBOUND_26_3 = table( 69, new int[][]
        {
            {
                46, SB_PUNCH
            }
        }, SB_SWING );
        private static final Table CONFIG_CLIENTBOUND_26_3 = table( 20, new int[][]
        {
            {
                10, CFG_POST_EFFECTS
            }
        } );
        // 26.4 gegen 26.3: add_entity_motion an Stelle 2, alles dahinter rückt eins weiter.
        // Client -> Server wie 26.3; in der Konfiguration kommt commands hinten dazu.
        private static final Table PLAY_CLIENTBOUND_26_4 = table( 141, new int[][]
        {
            {
                2, ADD_ENTITY_MOTION
            },
            {
                38, ADD_TRANSIENT_BLOCK
            },
            {
                84, POST_EFFECTS
            },
            {
                124, SWING_ANIMATION
            }
        } );
        private static final Table CONFIG_CLIENTBOUND_26_4 = table( 20, new int[][]
        {
            {
                10, CFG_POST_EFFECTS
            },
            {
                21, CFG_COMMANDS
            }
        } );

        // null = Nummern wie in 26.1/26.2
        private static Table playClientbound(int protocol)
        {
            if ( protocol >= ProtocolConstants.MINECRAFT_26_4 )
            {
                return PLAY_CLIENTBOUND_26_4;
            }
            return protocol >= ProtocolConstants.MINECRAFT_26_3 ? PLAY_CLIENTBOUND_26_3 : null;
        }

        private static Table playServerbound(int protocol)
        {
            return protocol >= ProtocolConstants.MINECRAFT_26_3 ? PLAY_SERVERBOUND_26_3 : null;
        }

        private static Table configClientbound(int protocol)
        {
            if ( protocol >= ProtocolConstants.MINECRAFT_26_4 )
            {
                return CONFIG_CLIENTBOUND_26_4;
            }
            return protocol >= ProtocolConstants.MINECRAFT_26_3 ? CONFIG_CLIENTBOUND_26_3 : null;
        }

        private static int base(Table table, int wireId)
        {
            return table == null ? wireId : table.base( wireId );
        }

        private static int wire(Table table, int baseId)
        {
            return table == null ? baseId : table.wire( baseId );
        }

        // PLAY, Server -> Client
        public static int clientboundBase(int protocol, int wireId)
        {
            return base( playClientbound( protocol ), wireId );
        }

        public static int clientboundWire(int protocol, int baseId)
        {
            return wire( playClientbound( protocol ), baseId );
        }

        // PLAY, Client -> Server
        public static int serverboundBase(int protocol, int wireId)
        {
            return base( playServerbound( protocol ), wireId );
        }

        public static int serverboundWire(int protocol, int baseId)
        {
            return wire( playServerbound( protocol ), baseId );
        }

        // CONFIGURATION, Server -> Client
        public static int configBase(int protocol, int wireId)
        {
            return base( configClientbound( protocol ), wireId );
        }

        public static int configWire(int protocol, int baseId)
        {
            return wire( configClientbound( protocol ), baseId );
        }

        // PLAY, Server -> Client
        public static final int ADD_ENTITY = 1;
        public static final int ANIMATE = 2;
        public static final int BLOCK_DESTRUCTION = 5;
        public static final int COMMANDS = 16;
        public static final int CONTAINER_CLOSE = 17;
        public static final int COOLDOWN = 22;
        public static final int CUSTOM_PAYLOAD = 24;
        public static final int DAMAGE_EVENT = 25;
        public static final int ENTITY_EVENT = 34;
        public static final int ENTITY_POSITION_SYNC = 35;
        public static final int FORGET_LEVEL_CHUNK = 37;
        public static final int GAME_EVENT = 38;
        public static final int HURT_ANIMATION = 42;
        public static final int LEVEL_CHUNK_WITH_LIGHT = 45;
        public static final int MOVE_ENTITY_POS = 53;
        public static final int MOVE_ENTITY_POS_ROT = 54;
        public static final int MOVE_MINECART = 55;
        public static final int MOVE_ENTITY_ROT = 56;
        public static final int OPEN_SCREEN = 59;
        public static final int PLAYER_ABILITIES = 64;
        public static final int PLAYER_CHAT = 65;
        public static final int PLAYER_COMBAT_KILL = 68;
        public static final int PLAYER_LOOK_AT = 71;
        public static final int PLAYER_POSITION = 72;
        public static final int REMOVE_ENTITIES = 77;
        public static final int REMOVE_MOB_EFFECT = 78;
        public static final int RESOURCE_PACK_POP = 80;
        public static final int RESOURCE_PACK_PUSH = 81;
        public static final int RESPAWN = 82;
        public static final int ROTATE_HEAD = 83;
        public static final int SET_CAMERA = 93;
        public static final int SET_CHUNK_CACHE_CENTER = 94;
        public static final int SET_ENTITY_DATA = 99;
        public static final int SET_ENTITY_LINK = 100;
        public static final int SET_ENTITY_MOTION = 101;
        public static final int SET_EQUIPMENT = 102;
        public static final int SET_HEALTH = 104;
        public static final int SET_PASSENGERS = 107;
        public static final int SET_SIMULATION_DISTANCE = 111;
        public static final int SOUND_ENTITY = 116;
        public static final int START_CONFIGURATION = 118;
        public static final int STORE_COOKIE = 120;
        public static final int TAKE_ITEM_ENTITY = 124;
        public static final int TELEPORT_ENTITY = 125;
        public static final int UPDATE_ATTRIBUTES = 131;
        public static final int UPDATE_MOB_EFFECT = 132;
        public static final int PROJECTILE_POWER = 135;
        public static final int CUSTOM_REPORT_DETAILS = 136;
        public static final int SERVER_LINKS = 137;
        public static final int WAYPOINT = 138;
        public static final int CLEAR_DIALOG = 139;
        // PLAY, Client -> Server
        public static final int SB_ACCEPT_TELEPORTATION = 0;
        public static final int SB_ATTACK = 1;
        public static final int SB_CHAT_SESSION_UPDATE = 10;
        public static final int SB_ENTITY_TAG_QUERY = 25;
        public static final int SB_INTERACT = 26;
        public static final int SB_MOVE_PLAYER_POS = 30;
        public static final int SB_MOVE_PLAYER_POS_ROT = 31;
        public static final int SB_MOVE_PLAYER_ROT = 32;
        public static final int SB_MOVE_PLAYER_STATUS_ONLY = 33;
        public static final int SB_MOVE_VEHICLE = 34;
        public static final int SB_PICK_ITEM_FROM_ENTITY = 37;
        public static final int SB_PLAYER_ABILITIES = 40;
        public static final int SB_PLAYER_COMMAND = 42;
        // Aktionen von SB_PLAYER_COMMAND (26.1 bis 26.3 gleich)
        public static final int COMMAND_START_SPRINTING = 1;
        public static final int COMMAND_START_FALL_FLYING = 6;
        // Gedrückte Tasten (vorwärts ... springen, schleichen, sprinten); der Client schickt es nur bei Änderung
        public static final int SB_PLAYER_INPUT = 43;
        public static final int SB_PLAYER_LOADED = 44;
        public static final int SB_RESOURCE_PACK = 49;
        // CONFIGURATION, Server -> Client
        public static final int CFG_COOKIE_REQUEST = 0;
        public static final int CFG_CUSTOM_PAYLOAD = 1;
        public static final int CFG_PING = 5;
        public static final int CFG_RESET_CHAT = 6;
        public static final int CFG_REGISTRY_DATA = 7;
        public static final int CFG_RESOURCE_PACK_POP = 8;
        public static final int CFG_RESOURCE_PACK_PUSH = 9;
        public static final int CFG_STORE_COOKIE = 10;
        public static final int CFG_TRANSFER = 11;
        public static final int CFG_UPDATE_ENABLED_FEATURES = 12;
        public static final int CFG_UPDATE_TAGS = 13;
        public static final int CFG_CUSTOM_REPORT_DETAILS = 15;
        public static final int CFG_SERVER_LINKS = 16;
        public static final int CFG_CLEAR_DIALOG = 17;
        public static final int CFG_SHOW_DIALOG = 18;
        public static final int CFG_CODE_OF_CONDUCT = 19;
        // CONFIGURATION, Client -> Server
        public static final int CFG_SB_PONG = 5;
        public static final int CFG_SB_RESOURCE_PACK = 6;
        public static final int CFG_SB_SELECT_KNOWN_PACKS = 7;
        public static final int CFG_SB_FINISH = 3;
        // Entity-Typ firework_rocket; Metadaten-Index 9 (OPTIONAL_UNSIGNED_INT = 19) = Spieler, an dem sie hängt
        public static final int FIREWORK_ROCKET_TYPE = 53;
        public static final int FIREWORK_ATTACHED_INDEX = 9;
        public static final int SERIALIZER_OPTIONAL_UNSIGNED_INT = 19;
        // Entity-Typen (Nummern aus 26.1, neue ab 1000), deren add_entity-"data" die ID des Besitzers trägt:
        // alle Unterklassen von Projectile (in 26.4 gegen die Klassen im Client-Jar geprüft)
        public static final int[] OWNER_DATA_TYPES =
        {
            6, 123, 135, 39, 120, 44, 48, 105, 106, 52, 118, 37, 147, 143, 18, 79, 113, 53, 156, ICE_BALL
        };
    }
}
