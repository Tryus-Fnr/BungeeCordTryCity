package net.md_5.bungee.seamless;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.md_5.bungee.BungeeCord;
import net.md_5.bungee.BungeeServerInfo;
import net.md_5.bungee.ServerConnection;
import net.md_5.bungee.UserConnection;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.ServerConnectRequest;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.event.ServerConnectEvent;
import net.md_5.bungee.api.score.Objective;
import net.md_5.bungee.api.score.Score;
import net.md_5.bungee.api.score.Scoreboard;
import net.md_5.bungee.api.score.Team;
import net.md_5.bungee.connection.UpstreamBridge;
import net.md_5.bungee.protocol.DefinedPacket;
import net.md_5.bungee.protocol.PacketWrapper;
import net.md_5.bungee.protocol.Protocol;
import net.md_5.bungee.protocol.packet.BossBar;
import net.md_5.bungee.protocol.packet.BundleDelimiter;
import net.md_5.bungee.protocol.packet.EntityStatus;
import net.md_5.bungee.protocol.packet.FinishConfiguration;
import net.md_5.bungee.protocol.packet.GameState;
import net.md_5.bungee.protocol.packet.KnownPacks;
import net.md_5.bungee.protocol.packet.Login;
import net.md_5.bungee.protocol.packet.PluginMessage;
import net.md_5.bungee.protocol.packet.Respawn;
import net.md_5.bungee.protocol.packet.ScoreboardObjective;
import net.md_5.bungee.protocol.packet.ScoreboardScoreReset;
import net.md_5.bungee.protocol.packet.StartConfiguration;
import net.md_5.bungee.protocol.packet.ViewDistance;
import net.md_5.bungee.protocol.util.Either;
import net.md_5.bungee.seamless.SeamlessSwitch.Ids;

/**
 * Zustand eines Spielers für den Wechsel ohne Ladebildschirm.
 *
 * Ablauf eines Wechsels:
 * <ol>
 * <li>ABSORBING: Der neue Server konfiguriert, der Proxy antwortet an Stelle
 * des Clients. Alles wird zwischengespeichert.</li>
 * <li>Passt etwas nicht (andere Registries/Tags, neues Resourcepack, Cookie,
 * Transfer, Dialog), geht es mit FALLBACK normal weiter: StartConfiguration an
 * den Client und alles Gespeicherte hinterher.</li>
 * <li>Sonst AWAIT_LOGIN: FinishConfiguration geht an den Server, Login wird
 * abgefangen, Reste des alten Servers werden entfernt.</li>
 * <li>FROZEN: Der Spieler schwebt, bis der Chunk unter ihm da ist. Will der neue
 * Server ihn dicht neben der Stelle absetzen, an der der Client gerade steht
 * (Übertritt an einer Regionsgrenze), bleibt er stattdessen einfach stehen und
 * läuft ohne Halt weiter.</li>
 * </ol>
 *
 * Alle Aufrufe kommen aus derselben Netty-Schleife: BungeeCord legt die
 * Verbindung zum Backend auf die Ereignisschleife des Clients.
 */
public final class SeamlessState
{

    private enum Phase
    {

        IDLE, ABSORBING, FALLBACK, AWAIT_LOGIN, FROZEN;
    }
    //
    // Teleport-Flags Relative: X, Y, Z, Y_ROT, X_ROT, DELTA_X, DELTA_Y, DELTA_Z (Bit 0-7)
    static final int RELATIVE_ALL = 0xFF;
    // So viele Client-Positionen merkt sich der Weg (20 je Sekunde beim Laufen, im Stand seltener)
    static final int TRAIL = 64;
    // Eigene Flags, die der Client selbst steuert und die ein Wechsel nicht löschen darf: Schleichen, Sprinten, Schwimmen, Gleiten
    static final int CLIENT_FLAGS = 0x02 | 0x08 | 0x10 | 0x80;
    static final int FLAG_CROUCHING = 0x02;
    static final int FLAG_SPRINTING = 0x08;
    static final int FLAG_SWIMMING = 0x10;
    static final int FLAG_FALL_FLYING = 0x80;
    private static final String STUCK_MESSAGE = "§c§lVerbindung §8» §7Der Server antwortet gerade nicht, du kommst zurück in die Lobby.";
    private final UserConnection con;
    private boolean active;
    private Phase phase = Phase.IDLE;
    private ServerConnection target;
    private int generation;
    // Aus der letzten echten Konfiguration
    private byte[] clientKnownPacksReply;
    private byte[] clientChatSession;
    private ConfigFingerprint configDigest;
    private ConfigFingerprint realFingerprint;
    private final Set<String> loadedPacks = new HashSet<>();
    private final Map<UUID, String> pushedPacks = new HashMap<>();
    // Laufender Versuch
    private final List<Object> buffered = new ArrayList<>();
    private boolean answeredKnownPacks;
    private final Set<UUID> answeredPacks = new HashSet<>();
    private String fallbackReason;
    private boolean fallbackAckPending;
    // Für die Zeitgrenze: woher der Spieler kam und wie weit die Konfiguration des Zielservers kam
    private String origin;
    private int lastConfigPacket;
    private boolean knownPacksAsked;
    // Was der Client gerade sieht
    private final Set<Integer> entities = new HashSet<>();
    // Vom alten Server behaltene Marker (IDs ab CARRIED_ENTITY_ID_MIN), bis der neue sie ersetzt
    private final Set<Integer> carried = new HashSet<>();
    private final Set<Long> chunks = new HashSet<>();
    private final Set<Integer> ownEffects = new HashSet<>();
    private final Set<String> cooldowns = new HashSet<>();
    private final Map<String, byte[]> waypoints = new HashMap<>();
    private final Set<Integer> fireworks = new HashSet<>();
    private final Map<String, byte[]> replayMessages = new LinkedHashMap<>();
    private int openContainer = -1;
    private boolean signedChatSeen;
    private boolean dead;
    private boolean centerKnown;
    private int centerX;
    private int centerZ;
    private int viewDistance = 10;
    // Schweben nach dem Wechsel
    private byte[] heldAbilities;
    private byte[] heldGameMode;
    private boolean arrivalKnown;
    private long arrivalChunk;
    private Set<Long> ghostChunks;
    // Wo der Client gerade steht (aus seinen Bewegungspaketen) und der Seed-Hash der Welt aus dem letzten Login
    private boolean clientPosKnown;
    private double clientX;
    private double clientY;
    private double clientZ;
    private long worldSeed;
    private boolean clientOnGround;
    // Der Weg des Clients: seine letzten gemeldeten Positionen (Ring), daran erkennt man einen Grenzübertritt
    private final double[] trail = new double[ TRAIL * 3 ];
    private int trailCount;
    private int trailNext;
    // Flags des eigenen Spielers, wie der Server sie zuletzt geschickt hat (Sprinten, Gleiten ...), und die beim Wechsel behaltenen
    private int ownFlags;
    private int keptFlags;
    // Beim Wechsel in dieselbe Welt: erst beim Ankunfts-Teleport entscheiden, ob der Client einfach stehen bleibt
    private boolean keepCandidate;
    private String keepVeto;
    private boolean hovering;
    // Client bleibt stehen: auf diese Teleport-ID wartet der Server noch, und dorthin hat er den Spieler gesetzt
    private volatile int stayId = -1;
    private double stayX;
    private double stayY;
    private double stayZ;
    private long stayUntil;
    // Bis dahin jeden weiteren Teleport ins Log (Rückholer nach dem Wechsel finden)
    private long watchTeleportsUntil;
    // Zuletzt gesendete Tasten des Clients (Inhalt von player_input ohne Paketnummer)
    private volatile byte[] lastInput;
    // Server wird gerade Schritt für Schritt an die echte Position des Clients nachgeholt (nur im Client-Thread)
    private boolean catchingUp;
    private ServerConnection catchUpServer;
    private double catchUpX;
    private double catchUpY;
    private double catchUpZ;
    private int catchUpSteps;
    private double catchUpStart;
    // Gleiten halten (nur im Client-Thread; die Verbindung zum Server läuft im selben Event-Loop). Der neue Server kennt
    // die Elytra erst nach dem Laden der Spielerdaten; ein "Gleiten starten" davor (oder während er schon gleitet)
    // beantwortet er mit stopFallFlying, und das holt den Client aus der Luft. Bis er selbst gleitet, schickt der Proxy
    // dem Client dessen Flags deshalb mit Gleiten weiter und meldet es dem Server immer wieder.
    private boolean glideHold;
    private long glideHoldStart;
    private ServerConnection glideServer;
    private int serverFlags;
    private long serverGlidingSince;
    private long lastGlideTry;
    private int glideTries;

    public SeamlessState(UserConnection con)
    {
        this.con = con;
    }

    public void init()
    {
        active = SeamlessSwitch.ENABLED
                && SeamlessSwitch.supportsVersion( con.getPendingConnection().getVersion() )
                && !SeamlessSwitch.isBedrock( con.getUniqueId() );
    }

    public boolean isActive()
    {
        return active;
    }

    /*========================================================================*/
    // Beginn eines Wechsels (ServerConnector.cutThrough)

    // Wird bei jedem Wechsel aufgerufen; true = nahtlos versuchen, kein StartConfiguration senden
    public boolean tryBegin(BungeeServerInfo targetInfo)
    {
        configDigest = null;
        stayId = -1;
        catchingUp = false;
        if ( !active )
        {
            if ( SeamlessSwitch.ENABLED )
            {
                logNormalSwitch( targetInfo.getName(), "für diesen Client aus (Protokoll " + con.getPendingConnection().getVersion() + " oder Bedrock-UUID)" );
            }
            return false;
        }
        if ( phase == Phase.FROZEN )
        {
            release( false );
        } else if ( phase != Phase.IDLE )
        {
            reset( "neuer Wechsel" );
        }

        ServerConnection current = con.getServer();
        String reason = null;
        ConfigFingerprint known = clientKnownPacksReply == null ? null : SeamlessSwitch.knownFingerprint( targetInfo, protocol(), clientKnownPacksReply );
        if ( current == null )
        {
            reason = "kein bisheriger Server";
        } else if ( !SeamlessSwitch.serverAllowed( current.getInfo().getName() ) || !SeamlessSwitch.serverAllowed( targetInfo.getName() ) )
        {
            reason = "Server nicht freigegeben";
        } else if ( SeamlessSwitch.isFloodgatePlayer( con.getUniqueId() ) )
        {
            reason = "Bedrock-Spieler";
        } else if ( con.getForgeClientHandler().isForgeUser() )
        {
            reason = "Forge-Client";
        } else if ( clientKnownPacksReply == null || realFingerprint == null )
        {
            reason = "noch keine Vergleichsdaten";
        } else if ( known != null && !known.sameAs( realFingerprint ) )
        {
            // Schon bekannt, dass dort andere Registries laufen: gar nicht erst versuchen,
            // sonst kommt der Rückfall erst nach ServerSwitchEvent, während Plugins den Client im Spiel sehen
            reason = "Registries dort anders: " + known.describeDifference( realFingerprint );
        } else if ( signedChatSeen )
        {
            reason = "Client kennt signierte Chatnachrichten";
        } else if ( dead )
        {
            // Den Todesbildschirm schließt nur ein Respawn
            reason = "Spieler ist tot";
        } else if ( con.getDimension() == null )
        {
            reason = "keine Dimension bekannt";
        }
        if ( reason != null )
        {
            logNormalSwitch( targetInfo.getName(), reason );
            return false;
        }

        phase = Phase.ABSORBING;
        generation++;
        target = null;
        configDigest = new ConfigFingerprint();
        releaseBuffered();
        answeredKnownPacks = false;
        answeredPacks.clear();
        fallbackReason = null;
        fallbackAckPending = false;
        origin = current.getInfo().getName();
        lastConfigPacket = -1;
        knownPacksAsked = false;
        SeamlessSwitch.debug( con, "versuche nahtlosen Wechsel nach " + targetInfo.getName() );
        return true;
    }

    // Eine Zeile je Wechsel, der gar nicht erst nahtlos versucht wird; sonst sieht man im Log nicht, warum
    public void logNormalSwitch(String targetName, String reason)
    {
        SeamlessSwitch.info( con, "normaler Wechsel nach " + targetName + " (Protokoll " + protocol() + "): " + reason );
    }

    private int protocol()
    {
        return con.getPendingConnection().getVersion();
    }

    // Neues PLAY-Paket an den Client, Nummer passend zu seiner Fassung
    private ByteBuf toClient(int baseId)
    {
        return SeamlessSwitch.packet( Ids.clientboundWire( protocol(), baseId ) );
    }

    // Neues PLAY-Paket ans Backend (spricht über ViaVersion dieselbe Fassung wie der Client)
    private ByteBuf toServer(int baseId)
    {
        return SeamlessSwitch.packet( Ids.serverboundWire( protocol(), baseId ) );
    }

    // Nach dem Umhängen auf die DownstreamBridge: dem Backend wie der Client antworten
    public void startAbsorb(ServerConnection server)
    {
        target = server;
        UpstreamBridge.configureBackend( con );
        scheduleSwitchTimeout();
    }

    public boolean absorbing(ServerConnection server)
    {
        return phase == Phase.ABSORBING && target == server;
    }

    public boolean awaitingSeamlessLogin(ServerConnection server)
    {
        return phase == Phase.AWAIT_LOGIN && target == server;
    }

    /*========================================================================*/
    // Konfigurationsphase des neuen Servers abfangen

    // Rohes Konfig-Paket vom Backend während ABSORBING
    public void absorb(PacketWrapper packet)
    {
        ByteBuf buf = packet.buf.duplicate();
        int id = DefinedPacket.readVarInt( buf );
        if ( packet.protocol == Protocol.CONFIGURATION )
        {
            lastConfigPacket = id;
            // Antworten ans Backend: Konfig-Nummern Client -> Server sind in allen Fassungen gleich
            switch ( Ids.configBase( protocol(), id ) )
            {
                case Ids.CFG_PING:
                    ByteBuf pong = SeamlessSwitch.packet( Ids.CFG_SB_PONG );
                    pong.writeInt( buf.readInt() );
                    target.getCh().write( pong );
                    return;
                case Ids.CFG_REGISTRY_DATA:
                case Ids.CFG_UPDATE_TAGS:
                case Ids.CFG_UPDATE_ENABLED_FEATURES:
                    digest( packet.buf );
                    break;
                case Ids.CFG_RESOURCE_PACK_PUSH:
                    absorbResourcePack( buf );
                    break;
                case Ids.CFG_COOKIE_REQUEST:
                case Ids.CFG_TRANSFER:
                case Ids.CFG_SHOW_DIALOG:
                case Ids.CFG_CODE_OF_CONDUCT:
                    fallbackReason = "Konfig-Paket " + id + " braucht den Client";
                    break;
                default:
                    break;
            }
        }
        // Heap-Kopie: geht nichts verloren, wenn der Versuch ohne Aufräumen endet
        buffered.add( Unpooled.copiedBuffer( packet.buf ) );
        if ( fallbackReason != null )
        {
            startFallback();
        }
    }

    private void absorbResourcePack(ByteBuf buf)
    {
        UUID uuid = DefinedPacket.readUUID( buf );
        DefinedPacket.readString( buf );
        String hash = DefinedPacket.readString( buf );
        pushedPacks.put( uuid, hash );
        if ( !loadedPacks.contains( packKey( uuid, hash ) ) )
        {
            fallbackReason = "neues Resourcepack";
            return;
        }
        // Der Client hat genau dieses Pack schon geladen: wie der Client antworten
        sendPackStatus( uuid, 3 );
        sendPackStatus( uuid, 4 );
        sendPackStatus( uuid, 0 );
        answeredPacks.add( uuid );
    }

    private void sendPackStatus(UUID uuid, int action)
    {
        ByteBuf status = SeamlessSwitch.packet( Ids.CFG_SB_RESOURCE_PACK );
        DefinedPacket.writeUUID( uuid, status );
        DefinedPacket.writeVarInt( action, status );
        target.getCh().write( status );
    }

    // DownstreamBridge.handle(KnownPacks) während ABSORBING
    public void absorbKnownPacks(KnownPacks knownPacks)
    {
        knownPacksAsked = true;
        digestKnownPacks( knownPacks );
        buffered.add( knownPacks );
    }

    // Rückruf nach PlayerConfigurationEvent: die gespeicherte Antwort des Clients schicken
    public void answerKnownPacks(ServerConnection server)
    {
        if ( phase == Phase.ABSORBING && target == server )
        {
            server.getCh().write( Unpooled.wrappedBuffer( clientKnownPacksReply.clone() ) );
            answeredKnownPacks = true;
        }
    }

    // DownstreamBridge.handle(FinishConfiguration) während ABSORBING
    public void absorbFinish(FinishConfiguration finishConfiguration)
    {
        ConfigFingerprint fingerprint = configDigest;
        configDigest = null;
        SeamlessSwitch.rememberFingerprint( target.getInfo(), protocol(), clientKnownPacksReply, fingerprint );
        if ( !fingerprint.sameAs( realFingerprint ) )
        {
            fallbackReason = "Registries/Tags/Packs anders als beim letzten Server: " + fingerprint.describeDifference( realFingerprint );
            realFingerprint = fingerprint;
            buffered.add( finishConfiguration );
            startFallback();
            return;
        }

        target.getCh().write( new FinishConfiguration() );
        phase = Phase.AWAIT_LOGIN;
        for ( Object entry : buffered )
        {
            if ( entry instanceof ByteBuf )
            {
                ByteBuf raw = (ByteBuf) entry;
                if ( !isPopOfAnsweredPack( raw ) )
                {
                    ByteBuf play = configToPlay( raw, protocol() );
                    if ( play != null )
                    {
                        con.getCh().write( play );
                    }
                }
                raw.release();
            }
        }
        buffered.clear();
        con.sendQueuedPackets();
        SeamlessSwitch.debug( con, "Konfiguration übernommen, warte auf Login" );
    }

    /*
     * Paper schickt bei replace(true) vor dem Push ein Pop. Den Push hat der Proxy beantwortet,
     * weil der Client das Pack schon hat; das Pop darf dann nicht durch, sonst steht er ohne da.
     */
    private boolean isPopOfAnsweredPack(ByteBuf raw)
    {
        if ( answeredPacks.isEmpty() )
        {
            return false;
        }
        ByteBuf buf = raw.duplicate();
        if ( Ids.configBase( protocol(), DefinedPacket.readVarInt( buf ) ) != Ids.CFG_RESOURCE_PACK_POP )
        {
            return false;
        }
        return !buf.readBoolean() || answeredPacks.contains( DefinedPacket.readUUID( buf ) );
    }

    // Konfig-Pakete, die es auch im Spiel gibt, mit der PLAY-Nummer weiterreichen
    static ByteBuf configToPlay(ByteBuf raw, int protocol)
    {
        ByteBuf buf = raw.duplicate();
        int id = Ids.configBase( protocol, DefinedPacket.readVarInt( buf ) );
        int playId;
        switch ( id )
        {
            case Ids.CFG_POST_EFFECTS:
                playId = Ids.POST_EFFECTS;
                break;
            case Ids.CFG_CUSTOM_PAYLOAD:
                playId = Ids.CUSTOM_PAYLOAD;
                break;
            case Ids.CFG_SERVER_LINKS:
                playId = Ids.SERVER_LINKS;
                break;
            case Ids.CFG_CUSTOM_REPORT_DETAILS:
                playId = Ids.CUSTOM_REPORT_DETAILS;
                break;
            case Ids.CFG_STORE_COOKIE:
                playId = Ids.STORE_COOKIE;
                break;
            case Ids.CFG_RESOURCE_PACK_POP:
                playId = Ids.RESOURCE_PACK_POP;
                break;
            case Ids.CFG_CLEAR_DIALOG:
                playId = Ids.CLEAR_DIALOG;
                break;
            case Ids.CFG_COMMANDS:
                playId = Ids.COMMANDS;
                break;
            default:
                return null;
        }
        ByteBuf out = SeamlessSwitch.packet( Ids.clientboundWire( protocol, playId ) );
        out.writeBytes( buf );
        return out;
    }

    // Doch normal wechseln: Client in die Konfiguration schicken und alles nachreichen
    private void startFallback()
    {
        phase = Phase.FALLBACK;
        SeamlessSwitch.info( con, "normaler Wechsel (Protokoll " + protocol() + "): " + fallbackReason );
        if ( con.isBundling() )
        {
            con.toggleBundling();
            con.unsafe().sendPacket( new BundleDelimiter() );
        }
        con.unsafe().sendPacket( new StartConfiguration() );
        fallbackAckPending = true;
        boolean finished = false;
        for ( Object entry : buffered )
        {
            if ( entry instanceof ByteBuf )
            {
                con.getCh().write( entry );
            } else
            {
                con.unsafe().sendPacket( (DefinedPacket) entry );
                finished |= entry instanceof FinishConfiguration;
            }
        }
        buffered.clear();
        if ( finished )
        {
            con.sendQueuedPackets();
        }
    }

    // UpstreamBridge.handle(StartConfiguration): Bestätigung unseres Fallbacks schlucken
    public boolean consumeFallbackAck()
    {
        if ( fallbackAckPending )
        {
            fallbackAckPending = false;
            return true;
        }
        return false;
    }

    /*========================================================================*/
    // Login des neuen Servers

    // Echter Login (normaler Wechsel oder erster Join): Client baut alles neu auf
    public void onRealLogin(Login login)
    {
        if ( !active )
        {
            return;
        }
        if ( phase == Phase.FROZEN || phase == Phase.AWAIT_LOGIN )
        {
            phase = Phase.IDLE;
        }
        clearWorld();
        waypoints.clear();
        ghostChunks = null;
        signedChatSeen = false;
        dead = false;
        viewDistance = login.getViewDistance();
        worldSeed = login.getSeed();
        forgetClientPosition();
        ownFlags = 0;
        glideHold = false;
        stayId = -1;
    }

    private void forgetClientPosition()
    {
        clientPosKnown = false;
        trailCount = 0;
        trailNext = 0;
    }

    // Login beim nahtlosen Wechsel: nichts davon geht als Login an den Client
    public void onSeamlessLogin(Login login)
    {
        int clientId = con.getClientEntityId();
        con.setServerEntityId( login.getEntityId() );
        viewDistance = login.getViewDistance();

        con.getTabListHandler().onSeamlessServerChange( con.getRewriteId() );
        clearScoreboard();
        for ( UUID bossbar : con.getSentBossBars() )
        {
            con.unsafe().sendPacket( new BossBar( bossbar, 1 ) );
        }
        con.getSentBossBars().clear();

        con.unsafe().sendPacket( new EntityStatus( clientId, login.isReducedDebugInfo() ? EntityStatus.DEBUG_INFO_REDUCED : EntityStatus.DEBUG_INFO_NORMAL ) );
        con.unsafe().sendPacket( new GameState( GameState.IMMEDIATE_RESPAWN, login.isNormalRespawn() ? 0 : 1 ) );
        con.unsafe().sendPacket( new GameState( (short) 12, login.isLimitedCrafting() ? 1 : 0 ) );
        untrackWaypoints();
        // Ein offener Dialog des alten Servers hätte tote Knöpfe
        con.getCh().write( toClient( Ids.CLEAR_DIALOG ) );
        ByteBuf camera = toClient( Ids.SET_CAMERA );
        DefinedPacket.writeVarInt( clientId, camera );
        con.getCh().write( camera );

        boolean otherDimension = !Objects.equals( login.getDimension(), con.getDimension() );
        // Gleicher Seed-Hash: dieselbe Welt auf einem anderen Server (Regionen des SMP), die Chunks beim Client passen noch
        boolean sameWorld = !otherDimension && login.getSeed() == worldSeed;
        if ( SeamlessSwitch.KEEP_POSITION_BLOCKS <= 0 )
        {
            keepVeto = "Position behalten ist aus";
        } else if ( !sameWorld )
        {
            keepVeto = String.format( Locale.ROOT, "andere Welt (Seed-Hash %d, vorher %d)", login.getSeed(), worldSeed );
        } else if ( !clientPosKnown )
        {
            keepVeto = "Client-Position unbekannt";
        } else
        {
            keepVeto = null;
        }
        worldSeed = login.getSeed();
        // Was der Client selbst steuert (Sprinten, Gleiten ...), bleibt; der neue Server erfährt es nach der Ankunft
        keptFlags = ownFlags & CLIENT_FLAGS;
        glideHold = false;
        if ( otherDimension )
        {
            // Andere Dimensionsart: der Client muss die Welt neu bauen (kurzer Ladebildschirm)
            con.unsafe().sendPacket( new Respawn( login.getDimension(), login.getWorldName(), login.getSeed(), login.getDifficulty(), login.getGameMode(), login.getPreviousGameMode(), login.getLevelType(), login.isDebug(), login.isFlat(),
                    (byte) 0, login.getDeathLocation(), login.getPortalCooldown(), login.getSeaLevel() ) );
            clearWorld();
            ghostChunks = null;
            phase = Phase.IDLE;
            SeamlessSwitch.debug( con, "andere Dimension, Wechsel per Respawn" );
        } else
        {
            // Wand-Marker nur bei gleicher Welt und Aussicht aufs Stehenbleiben behalten: sonst zeigten sie
            // Grenzen am falschen Ort
            removeOldEntities( clientId, keepVeto == null );
            removeOwnEffects( clientId );
            resetCooldowns();
            resetOwnEntityData( clientId );
            startGlideHold();
            if ( openContainer >= 0 )
            {
                ByteBuf close = toClient( Ids.CONTAINER_CLOSE );
                DefinedPacket.writeVarInt( openContainer, close );
                con.getCh().write( close );
                openContainer = -1;
            }
            con.unsafe().sendPacket( new GameState( (short) 7, 0 ) );
            con.unsafe().sendPacket( new GameState( (short) 8, 0 ) );
            con.unsafe().sendPacket( new GameState( (short) 3, login.getGameMode() ) );

            Set<Long> ghosts = new HashSet<>( chunks );
            if ( ghostChunks != null )
            {
                ghosts.addAll( ghostChunks );
            }
            ghostChunks = ghosts;
            chunks.clear();
            freeze( keepVeto == null );
        }

        con.unsafe().sendPacket( new ViewDistance( login.getViewDistance() ) );
        ByteBuf simulation = toClient( Ids.SET_SIMULATION_DISTANCE );
        DefinedPacket.writeVarInt( login.getSimulationDistance(), simulation );
        con.getCh().write( simulation );
        con.setDimension( login.getDimension() );
        con.setGamemode( login.getGameMode() );

        // Der Client meldet seine Chat-Sitzung nur nach einem echten Login; für den neuen Server nachholen
        if ( clientChatSession != null )
        {
            target.getCh().write( Unpooled.wrappedBuffer( clientChatSession.clone() ) );
        }
        replayClientMessages();
        // Mit Respawn sieht der Spieler einen kurzen Ladebildschirm; im Log nicht als "nahtlos" zählen
        SeamlessSwitch.info( con, ( otherDimension ? "mit Respawn gewechselt (andere Dimension) nach " : "nahtlos gewechselt nach " ) + target.getInfo().getName() );
    }

    /*
     * Etwa voicechat:request_secret: Simple Voice Chat fragt sein Secret nur beim Welt-Join an.
     * Der Weg über PluginMessageEvent ist nötig, weil das Voice-Plugin auf dem Proxy die
     * Anfrage sehen muss, bevor es die Antwort des Backends durchlässt.
     */
    private void replayClientMessages()
    {
        // Kopie: der Client-Thread kann während des Nachreichens eine neue Nachricht merken
        List<Map.Entry<String, byte[]>> messages;
        synchronized ( replayMessages )
        {
            messages = new ArrayList<>( replayMessages.entrySet() );
        }
        for ( Map.Entry<String, byte[]> message : messages )
        {
            PluginMessageEvent event = new PluginMessageEvent( con, target, message.getKey(), message.getValue().clone() );
            SeamlessSwitch.REPLAYING.set( Boolean.TRUE );
            try
            {
                BungeeCord.getInstance().getPluginManager().callEvent( event );
            } finally
            {
                SeamlessSwitch.REPLAYING.remove();
            }
            if ( !event.isCancelled() )
            {
                target.unsafe().sendPacket( new PluginMessage( message.getKey(), message.getValue().clone(), false ) );
                SeamlessSwitch.debug( con, "nachgereicht: " + message.getKey() );
            }
        }
    }

    private void clearScoreboard()
    {
        Scoreboard serverScoreboard = con.getServerSentScoreboard();
        for ( Objective objective : serverScoreboard.getObjectives() )
        {
            con.unsafe().sendPacket( new ScoreboardObjective( objective.getName(), Either.right( con.getChatSerializer().deserialize( objective.getValue() ) ),
                    ScoreboardObjective.HealthDisplay.fromString( objective.getType() ), (byte) 1, null ) );
        }
        for ( Score score : serverScoreboard.getScores() )
        {
            con.unsafe().sendPacket( new ScoreboardScoreReset( score.getItemName(), null ) );
        }
        for ( Team team : serverScoreboard.getTeams() )
        {
            con.unsafe().sendPacket( new net.md_5.bungee.protocol.packet.Team( team.getName() ) );
        }
        serverScoreboard.clear();
    }

    private void removeOldEntities(int clientId, boolean carry)
    {
        entities.addAll( carried );
        carried.clear();
        entities.remove( clientId );
        if ( carry )
        {
            for ( Iterator<Integer> it = entities.iterator(); it.hasNext(); )
            {
                int id = it.next();
                if ( id >= SeamlessSwitch.CARRIED_ENTITY_ID_MIN )
                {
                    carried.add( id );
                    it.remove();
                }
            }
        }
        removeEntities( entities );
        entities.clear();
    }

    private void removeEntities(Set<Integer> ids)
    {
        if ( !ids.isEmpty() )
        {
            ByteBuf remove = toClient( Ids.REMOVE_ENTITIES );
            DefinedPacket.writeVarInt( ids.size(), remove );
            for ( int id : ids )
            {
                DefinedPacket.writeVarInt( id, remove );
            }
            con.getCh().write( remove );
        }
    }

    // Behaltene Marker, die der neue Server nicht ersetzt hat, beim Client wegnehmen
    private void dropCarried()
    {
        if ( !carried.isEmpty() )
        {
            removeEntities( carried );
            SeamlessSwitch.debug( con, carried.size() + " behaltene Marker entfernt" );
            carried.clear();
        }
    }

    // Eigene Metadaten auf Standard: der neue Server schickt nur Werte, die davon abweichen.
    // Belegung 26.1.2: Entity 0-7, LivingEntity 8-14, Avatar 15-16, Player 17-20.
    // Leben (9), Haupthand (15) und Skin-Teile (16) bleiben, die kommen ohnehin neu.
    private void resetOwnEntityData(int clientId)
    {
        ByteBuf data = toClient( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( clientId, data );
        // Flags: Feuer, Unsichtbar, Leuchten ... weg; Sprinten und Gleiten bleiben, sonst fällt man beim Übertritt aus dem Flug
        metaByte( data, 0, keptFlags );
        ownFlags = keptFlags;
        metaVarInt( data, 1, 1, 300 ); // Luft
        meta( data, 2, 6 ).writeBoolean( false ); // eigener Name
        meta( data, 3, 8 ).writeBoolean( false );
        meta( data, 4, 8 ).writeBoolean( false ); // lautlos
        meta( data, 5, 8 ).writeBoolean( false ); // keine Schwerkraft
        metaVarInt( data, 6, 20, keptPose() ); // Pose passend zu den behaltenen Flags, sonst steht man kurz auf
        metaVarInt( data, 7, 1, 0 ); // Vereisung
        metaByte( data, 8, 0 ); // Hand benutzen, Riptide
        metaVarInt( data, 10, 17, 0 ); // Effekt-Partikel: leere Liste
        meta( data, 11, 8 ).writeBoolean( false );
        metaVarInt( data, 12, 1, 0 ); // Pfeile im Körper
        metaVarInt( data, 13, 1, 0 ); // Bienenstacheln
        meta( data, 14, 11 ).writeBoolean( false ); // Schlafplatz
        meta( data, 17, 3 ).writeFloat( 0 ); // Absorption
        metaVarInt( data, 18, 1, 0 ); // Punkte
        metaVarInt( data, 19, 19, 0 ); // Papagei links
        metaVarInt( data, 20, 19, 0 ); // Papagei rechts
        data.writeByte( 0xFF );
        con.getCh().write( data );
    }

    // Pose-Nummern 26.1: STANDING 0, FALL_FLYING 1, SWIMMING 3, CROUCHING 5
    private int keptPose()
    {
        if ( ( keptFlags & FLAG_FALL_FLYING ) != 0 )
        {
            return 1;
        }
        if ( ( keptFlags & FLAG_SWIMMING ) != 0 )
        {
            return 3;
        }
        if ( ( keptFlags & FLAG_CROUCHING ) != 0 )
        {
            return 5;
        }
        return 0;
    }

    private static ByteBuf meta(ByteBuf data, int index, int serializer)
    {
        data.writeByte( index );
        DefinedPacket.writeVarInt( serializer, data );
        return data;
    }

    private static void metaByte(ByteBuf data, int index, int value)
    {
        meta( data, index, 0 ).writeByte( value );
    }

    private static void metaVarInt(ByteBuf data, int index, int serializer, int value)
    {
        DefinedPacket.writeVarInt( value, meta( data, index, serializer ) );
    }

    private void removeOwnEffects(int clientId)
    {
        for ( int effect : ownEffects )
        {
            ByteBuf remove = toClient( Ids.REMOVE_MOB_EFFECT );
            DefinedPacket.writeVarInt( clientId, remove );
            DefinedPacket.writeVarInt( effect, remove );
            con.getCh().write( remove );
        }
        ownEffects.clear();
    }

    /*========================================================================*/
    // Schweben, bis der Ankunfts-Chunk da ist

    // mayKeep = der Client darf vielleicht stehen bleiben: dann erst beim Ankunfts-Teleport schweben, falls nicht
    private void freeze(boolean mayKeep)
    {
        phase = Phase.FROZEN;
        arrivalKnown = false;
        heldAbilities = null;
        heldGameMode = null;
        keepCandidate = mayKeep;
        hovering = false;
        if ( !mayKeep )
        {
            hover();
        }

        final int frozenGeneration = generation;
        con.getCh().getHandle().eventLoop().schedule( () ->
        {
            if ( phase == Phase.FROZEN && generation == frozenGeneration )
            {
                SeamlessSwitch.info( con, "Ankunfts-Chunk kam nicht rechtzeitig, gebe frei" );
                release( true );
            }
        }, SeamlessSwitch.FREEZE_TIMEOUT_MS, TimeUnit.MILLISECONDS );
    }

    // Fliegen ohne Tempo: der Spieler bleibt in der Luft stehen, bis der Chunk am Ziel da ist
    private void hover()
    {
        hovering = true;
        ByteBuf abilities = toClient( Ids.PLAYER_ABILITIES );
        abilities.writeByte( 0x02 | 0x04 );
        abilities.writeFloat( 0.0F );
        abilities.writeFloat( 0.1F );
        con.getCh().write( abilities );
    }

    // announceLoaded = dem Server melden, dass der Client die Welt hat (nicht nach einem Respawn, das meldet der Client selbst)
    private void release(boolean announceLoaded)
    {
        if ( phase != Phase.FROZEN )
        {
            return;
        }
        phase = Phase.IDLE;
        keepCandidate = false;
        boolean wasHovering = hovering;
        hovering = false;
        // Zuerst der Spielmodus: der setzt beim Client die Fähigkeiten, die echten kommen danach
        if ( heldGameMode != null )
        {
            con.getCh().write( Unpooled.wrappedBuffer( heldGameMode ) );
            heldGameMode = null;
        }
        ByteBuf abilities = null;
        if ( heldAbilities != null )
        {
            abilities = Unpooled.wrappedBuffer( heldAbilities );
        } else if ( wasHovering )
        {
            // Das Schweben muss weg, auch wenn der Server keine Fähigkeiten geschickt hat
            abilities = toClient( Ids.PLAYER_ABILITIES );
            abilities.writeByte( 0 );
            abilities.writeFloat( 0.05F );
            abilities.writeFloat( 0.1F );
        }
        heldAbilities = null;
        if ( abilities != null )
        {
            con.getCh().write( abilities );
        }

        // Sonst wartet der Server 60 Ticks, bevor er Bewegungen annimmt
        if ( announceLoaded && target != null && !target.isObsolete() )
        {
            target.getCh().write( toServer( Ids.SB_PLAYER_LOADED ) );
            if ( lastInput != null )
            {
                // Gehaltene Tasten (Schleichen!) kennt der neue Server sonst erst beim nächsten Loslassen; Leaf nimmt
                // Schleichen erst nach player_loaded an
                ByteBuf input = toServer( Ids.SB_PLAYER_INPUT );
                input.writeBytes( lastInput );
                target.getCh().write( input );
            }
            if ( wasHovering )
            {
                // Steht der Client, macht das announceMovementState nach dem Nachholen der Position
                announceMovementState( target );
            }
            // Ab jetzt nimmt der Server Befehle an: Gleiten melden, bis er es übernimmt
            glideServer = target;
        }
        watchTeleportsUntil = System.currentTimeMillis() + 3000;

        final int releasedGeneration = generation;
        con.getCh().getHandle().eventLoop().schedule( () ->
        {
            cleanupGhosts( releasedGeneration );
        }, SeamlessSwitch.GHOST_CLEANUP_DELAY_MS, TimeUnit.MILLISECONDS );
        if ( !carried.isEmpty() )
        {
            con.getCh().getHandle().eventLoop().schedule( () ->
            {
                if ( generation == releasedGeneration && !con.getCh().isClosed() )
                {
                    dropCarried();
                }
            }, SeamlessSwitch.CARRIED_ENTITY_GRACE_MS, TimeUnit.MILLISECONDS );
        }
        SeamlessSwitch.debug( con, "freigegeben" );
    }

    // Chunks des alten Servers, die der neue nicht ersetzt hat, beim Client entfernen
    private void cleanupGhosts(int releasedGeneration)
    {
        if ( generation != releasedGeneration || ghostChunks == null || con.getCh().isClosed() )
        {
            return;
        }
        int range = viewDistance + 3;
        int sent = 0;
        for ( long key : ghostChunks )
        {
            if ( !centerKnown || ( Math.abs( SeamlessSwitch.chunkX( key ) - centerX ) <= range && Math.abs( SeamlessSwitch.chunkZ( key ) - centerZ ) <= range ) )
            {
                ByteBuf forget = toClient( Ids.FORGET_LEVEL_CHUNK );
                forget.writeLong( key );
                con.getCh().write( forget );
                sent++;
            }
        }
        ghostChunks = null;
        SeamlessSwitch.debug( con, sent + " alte Chunks entfernt" );
    }

    /*========================================================================*/
    // Laufende Pakete Server -> Client

    // Für Pakete in der Konfigurationsphase eines echten Wechsels
    public void observeConfig(PacketWrapper packet)
    {
        ByteBuf buf = packet.buf.duplicate();
        int id = Ids.configBase( protocol(), DefinedPacket.readVarInt( buf ) );
        switch ( id )
        {
            case Ids.CFG_REGISTRY_DATA:
            case Ids.CFG_UPDATE_TAGS:
            case Ids.CFG_UPDATE_ENABLED_FEATURES:
                digest( packet.buf );
                break;
            case Ids.CFG_RESOURCE_PACK_PUSH:
                UUID uuid = DefinedPacket.readUUID( buf );
                DefinedPacket.readString( buf );
                pushedPacks.put( uuid, DefinedPacket.readString( buf ) );
                break;
            default:
                break;
        }
    }

    public void observeKnownPacks(KnownPacks knownPacks)
    {
        if ( active )
        {
            digestKnownPacks( knownPacks );
        }
    }

    public void onRealFinishConfiguration(ServerConnection server)
    {
        if ( active && configDigest != null )
        {
            realFingerprint = configDigest;
            configDigest = null;
            SeamlessSwitch.rememberFingerprint( server.getInfo(), protocol(), clientKnownPacksReply, realFingerprint );
        }
    }

    // UpstreamBridge.handle(PluginMessage): Nachrichten merken, die der Client nur beim Welt-Join schickt
    public void onClientPluginMessage(String tag, byte[] data)
    {
        if ( active && SeamlessSwitch.isReplayChannel( tag ) )
        {
            // Je Kanal nur die letzte Nachricht: nichts staut sich, nachgereicht wird der aktuelle Stand
            synchronized ( replayMessages )
            {
                replayMessages.put( tag, data.clone() );
            }
        }
    }

    // PLAY-Pakete Server -> Client; null = nicht (mehr) weiterleiten
    public PacketWrapper onClientbound(PacketWrapper packet)
    {
        if ( packet.protocol == Protocol.CONFIGURATION )
        {
            observeConfig( packet );
            return packet;
        }
        if ( packet.protocol != Protocol.GAME )
        {
            return packet;
        }

        PacketWrapper wrapper = packet;
        ByteBuf rewritten = EntityIdRewriter.rewriteClientbound( packet.buf, con.getServerEntityId(), con.getClientEntityId(), con.getPendingConnection().getVersion() );
        if ( rewritten != null )
        {
            wrapper = new PacketWrapper( packet.packet, rewritten, packet.protocol );
        }
        // Raketen-Boost: die Rakete merkt sich in ihren Metadaten den Spieler, an dem sie hängt
        if ( !fireworks.isEmpty() && con.getServerEntityId() != con.getClientEntityId() && isFireworkData( wrapper.buf ) )
        {
            ByteBuf retargeted = EntityIdRewriter.rewriteFireworkTarget( wrapper.buf, con.getServerEntityId(), con.getClientEntityId() );
            if ( retargeted != null )
            {
                if ( wrapper != packet )
                {
                    wrapper.trySingleRelease();
                }
                wrapper = new PacketWrapper( packet.packet, retargeted, packet.protocol );
            }
        }

        try
        {
            if ( track( wrapper ) )
            {
                return wrapper;
            }
        } catch ( RuntimeException ex )
        {
            SeamlessSwitch.debug( con, "Paket nicht lesbar: " + ex );
            return wrapper;
        }
        if ( wrapper != packet )
        {
            wrapper.trySingleRelease();
        }
        return null;
    }

    private boolean isFireworkData(ByteBuf packet)
    {
        if ( Ids.clientboundBase( protocol(), SeamlessSwitch.peekPacketId( packet ) ) != Ids.SET_ENTITY_DATA )
        {
            return false;
        }
        ByteBuf buf = packet.duplicate();
        DefinedPacket.readVarInt( buf );
        return fireworks.contains( DefinedPacket.readVarInt( buf ) );
    }

    // Nur diese PLAY-Pakete werden mitgelesen, der Rest geht ohne Umweg durch
    private static final boolean[] TRACKED = new boolean[ 256 ];

    static
    {
        int[] ids =
        {
            Ids.ADD_ENTITY, Ids.REMOVE_ENTITIES, Ids.LEVEL_CHUNK_WITH_LIGHT, Ids.FORGET_LEVEL_CHUNK, Ids.SET_CHUNK_CACHE_CENTER,
            Ids.UPDATE_MOB_EFFECT, Ids.REMOVE_MOB_EFFECT, Ids.OPEN_SCREEN, Ids.CONTAINER_CLOSE, Ids.PLAYER_CHAT,
            Ids.RESOURCE_PACK_PUSH, Ids.RESOURCE_PACK_POP, Ids.RESPAWN, Ids.START_CONFIGURATION, Ids.PLAYER_ABILITIES,
            Ids.PLAYER_POSITION, Ids.COOLDOWN, Ids.WAYPOINT, Ids.SET_HEALTH, Ids.PLAYER_COMBAT_KILL, Ids.GAME_EVENT,
            Ids.SET_ENTITY_DATA
        };
        for ( int id : ids )
        {
            TRACKED[id] = true;
        }
    }

    // false = Paket nicht weiterleiten (wurde gehalten oder schon geschickt)
    private boolean track(PacketWrapper packet)
    {
        int id = Ids.clientboundBase( protocol(), SeamlessSwitch.peekPacketId( packet.buf ) );
        if ( id < 0 || id >= TRACKED.length || !TRACKED[id] )
        {
            return true;
        }
        ByteBuf buf = packet.buf.duplicate();
        DefinedPacket.readVarInt( buf );
        switch ( id )
        {
            case Ids.ADD_ENTITY:
                int added = DefinedPacket.readVarInt( buf );
                entities.add( added );
                carried.remove( added );
                buf.skipBytes( 16 );
                if ( DefinedPacket.readVarInt( buf ) == Ids.entityType( Ids.FIREWORK_ROCKET_TYPE, con.getPendingConnection().getVersion() ) )
                {
                    fireworks.add( added );
                }
                return true;
            case Ids.REMOVE_ENTITIES:
                int count = DefinedPacket.readVarInt( buf );
                for ( int i = 0; i < count; i++ )
                {
                    int removed = DefinedPacket.readVarInt( buf );
                    entities.remove( removed );
                    carried.remove( removed );
                    fireworks.remove( removed );
                }
                return true;
            case Ids.GAME_EVENT:
                // Spielmodus im Schweben setzt beim Client flying=false: bis zur Freigabe halten
                if ( phase == Phase.FROZEN && buf.readUnsignedByte() == 3 )
                {
                    heldGameMode = copy( packet.buf );
                    return false;
                }
                return true;
            case Ids.LEVEL_CHUNK_WITH_LIGHT:
                return onChunk( packet, SeamlessSwitch.chunkKey( buf.readInt(), buf.readInt() ) );
            case Ids.FORGET_LEVEL_CHUNK:
                long forgotten = buf.readLong();
                chunks.remove( forgotten );
                if ( ghostChunks != null )
                {
                    ghostChunks.remove( forgotten );
                }
                return true;
            case Ids.SET_CHUNK_CACHE_CENTER:
                centerX = DefinedPacket.readVarInt( buf );
                centerZ = DefinedPacket.readVarInt( buf );
                centerKnown = true;
                return true;
            case Ids.UPDATE_MOB_EFFECT:
                if ( DefinedPacket.readVarInt( buf ) == con.getClientEntityId() )
                {
                    ownEffects.add( DefinedPacket.readVarInt( buf ) );
                }
                return true;
            case Ids.REMOVE_MOB_EFFECT:
                if ( DefinedPacket.readVarInt( buf ) == con.getClientEntityId() )
                {
                    ownEffects.remove( DefinedPacket.readVarInt( buf ) );
                }
                return true;
            case Ids.OPEN_SCREEN:
                openContainer = DefinedPacket.readVarInt( buf );
                return true;
            case Ids.CONTAINER_CLOSE:
                openContainer = -1;
                return true;
            case Ids.PLAYER_CHAT:
                DefinedPacket.readVarInt( buf );
                buf.skipBytes( 16 );
                DefinedPacket.readVarInt( buf );
                if ( buf.readBoolean() )
                {
                    signedChatSeen = true;
                }
                return true;
            case Ids.RESOURCE_PACK_PUSH:
                UUID pushed = DefinedPacket.readUUID( buf );
                DefinedPacket.readString( buf );
                pushedPacks.put( pushed, DefinedPacket.readString( buf ) );
                return true;
            case Ids.RESOURCE_PACK_POP:
                if ( buf.readBoolean() )
                {
                    forgetPack( DefinedPacket.readUUID( buf ) );
                } else
                {
                    loadedPacks.clear();
                }
                return true;
            case Ids.RESPAWN:
            case Ids.START_CONFIGURATION:
                // Der Client baut seine Welt neu auf
                clearWorld();
                dead = false;
                forgetClientPosition();
                stayId = -1;
                if ( phase == Phase.FROZEN )
                {
                    // Nach einem Respawn meldet der Client das Laden selbst
                    ghostChunks = null;
                    release( false );
                }
                return true;
            case Ids.PLAYER_ABILITIES:
                if ( phase == Phase.FROZEN )
                {
                    heldAbilities = copy( packet.buf );
                    return false;
                }
                return true;
            case Ids.PLAYER_POSITION:
                return onPlayerPosition( packet, buf );
            case Ids.SET_ENTITY_DATA:
                // Nur die Flags des eigenen Spielers (Index 0 steht vorn): ob er sprintet oder gleitet
                if ( DefinedPacket.readVarInt( buf ) == con.getClientEntityId() && buf.readUnsignedByte() == 0 && DefinedPacket.readVarInt( buf ) == 0 )
                {
                    int at = buf.readerIndex();
                    int flags = buf.readUnsignedByte();
                    if ( glideHold )
                    {
                        serverFlags = flags;
                        if ( ( flags & FLAG_FALL_FLYING ) != 0 )
                        {
                            if ( serverGlidingSince == 0 )
                            {
                                serverGlidingSince = System.currentTimeMillis();
                            }
                        } else
                        {
                            // Server gleitet (noch) nicht: der Client soll trotzdem weiter gleiten (buf teilt den Inhalt)
                            serverGlidingSince = 0;
                            if ( !clientOnGround )
                            {
                                flags |= FLAG_FALL_FLYING;
                                packet.buf.setByte( at, flags );
                            }
                        }
                    }
                    ownFlags = flags;
                }
                return true;
            case Ids.SET_HEALTH:
                dead = buf.readFloat() <= 0;
                return true;
            case Ids.PLAYER_COMBAT_KILL:
                if ( DefinedPacket.readVarInt( buf ) == con.getClientEntityId() )
                {
                    dead = true;
                }
                return true;
            case Ids.COOLDOWN:
                String group = DefinedPacket.readString( buf );
                if ( DefinedPacket.readVarInt( buf ) > 0 )
                {
                    cooldowns.add( group );
                } else
                {
                    cooldowns.remove( group );
                }
                return true;
            case Ids.WAYPOINT:
                int operation = DefinedPacket.readVarInt( buf );
                String waypoint = buf.readBoolean() ? DefinedPacket.readUUID( buf ).toString() : "s:" + DefinedPacket.readString( buf );
                if ( operation == 1 )
                {
                    waypoints.remove( waypoint );
                } else
                {
                    waypoints.put( waypoint, copy( packet.buf ) );
                }
                return true;
            default:
                return true;
        }
    }

    // Wegpunkte der Ortungsleiste gehören zur Verbindung, nicht zur Welt: einzeln abmelden
    private void untrackWaypoints()
    {
        for ( byte[] raw : waypoints.values() )
        {
            ByteBuf old = Unpooled.wrappedBuffer( raw );
            DefinedPacket.readVarInt( old );
            DefinedPacket.readVarInt( old );
            ByteBuf untrack = toClient( Ids.WAYPOINT );
            DefinedPacket.writeVarInt( 1, untrack );
            untrack.writeBytes( old );
            con.getCh().write( untrack );
        }
        waypoints.clear();
    }

    private void resetCooldowns()
    {
        for ( String group : cooldowns )
        {
            ByteBuf reset = toClient( Ids.COOLDOWN );
            DefinedPacket.writeString( group, reset );
            DefinedPacket.writeVarInt( 0, reset );
            con.getCh().write( reset );
        }
        cooldowns.clear();
    }

    private boolean onChunk(PacketWrapper packet, long key)
    {
        chunks.add( key );
        if ( ghostChunks != null )
        {
            ghostChunks.remove( key );
        }
        if ( phase == Phase.FROZEN && arrivalKnown && key == arrivalChunk )
        {
            con.sendPacket( packet );
            release( true );
            return false;
        }
        return true;
    }

    private boolean onPlayerPosition(PacketWrapper packet, ByteBuf buf)
    {
        // Jeder absolute Teleport im Schweben ersetzt das Ziel: Plugins teleportieren beim Join oft
        // ein zweites Mal (Spawn), freigegeben wird erst, wenn der Chunk am letzten Ziel da ist
        if ( phase != Phase.FROZEN )
        {
            return afterArrival( buf );
        }
        int teleportId = DefinedPacket.readVarInt( buf );
        double x = buf.readDouble();
        double y = buf.readDouble();
        double z = buf.readDouble();
        buf.skipBytes( 24 + 8 );
        int relatives = buf.readInt();
        // Nur der erste Teleport nach dem Login entscheidet, ob der Client stehen bleibt
        boolean mayKeep = keepCandidate;
        keepCandidate = false;
        String veto = mayKeep ? keepRejection( x, y, z, relatives ) : keepVeto;
        if ( veto == null )
        {
            // Grenzübertritt: der Server setzt ihn auf eine Stelle seines Weges. Stehen lassen, samt Blick und Schwung;
            // nach der Bestätigung holt onServerbound den Server Schritt für Schritt an die echte Position nach.
            // Ohne das liefe er die Strecke seit dem Wechsel zurück.
            stayX = x;
            stayY = y;
            stayZ = z;
            stayUntil = System.currentTimeMillis() + 2000;
            stayId = teleportId;
            con.getCh().write( stayPacket( teleportId ) );
            SeamlessSwitch.info( con, String.format( Locale.ROOT, "Position behalten: Ziel %.2f %.2f %.2f, Client %.2f %.2f %.2f (%.1f Blöcke)",
                    x, y, z, clientX, clientY, clientZ, distanceToClient( x, y, z ) ) );
            release( true );
            return false;
        }
        SeamlessSwitch.info( con, String.format( Locale.ROOT, "Position zurückgesetzt auf %.2f %.2f %.2f: %s", x, y, z, veto ) );
        // Woanders hin: die Marker des alten Servers beschreiben Grenzen, die hier nicht gelten
        dropCarried();
        if ( !hovering )
        {
            hover();
        }
        if ( ( relatives & 0b101 ) != 0 )
        {
            // Relative Teleports kennen wir nicht genau: Freigabe per Zeitlimit
            return true;
        }
        arrivalKnown = true;
        arrivalChunk = SeamlessSwitch.chunkKey( (int) Math.floor( x ) >> 4, (int) Math.floor( z ) >> 4 );
        if ( chunks.contains( arrivalChunk ) )
        {
            con.sendPacket( packet );
            release( true );
            return false;
        }
        return true;
    }

    // null = Client darf stehen bleiben, sonst der Grund dagegen (fürs Log)
    private String keepRejection(double x, double y, double z, int relatives)
    {
        if ( ( relatives & 0b111 ) != 0 )
        {
            return "relativer Teleport (" + relatives + ")";
        }
        if ( !clientPosKnown )
        {
            return "Client-Position unbekannt";
        }
        double distance = distanceToClient( x, y, z );
        if ( distance > SeamlessSwitch.KEEP_POSITION_BLOCKS )
        {
            return String.format( Locale.ROOT, "Client %.1f Blöcke entfernt (bei %.2f %.2f %.2f)", distance, clientX, clientY, clientZ );
        }
        double offPath = distanceToTrail( x, y, z );
        if ( offPath > SeamlessSwitch.KEEP_PATH_BLOCKS )
        {
            // Ein echter Teleport (Enderperle, /tpa ...), der zufällig in der Nähe landet
            return String.format( Locale.ROOT, "Ziel liegt nicht auf dem Weg des Clients (%.1f Blöcke daneben)", offPath );
        }
        return null;
    }

    private double distanceToClient(double x, double y, double z)
    {
        double dx = x - clientX;
        double dy = y - clientY;
        double dz = z - clientZ;
        return Math.sqrt( dx * dx + dy * dy + dz * dz );
    }

    // Abstand zur nächsten Stelle, die der Client zuletzt gemeldet hat
    private double distanceToTrail(double x, double y, double z)
    {
        double best = Double.MAX_VALUE;
        for ( int i = 0; i < trailCount; i++ )
        {
            double dx = x - trail[i * 3];
            double dy = y - trail[i * 3 + 1];
            double dz = z - trail[i * 3 + 2];
            best = Math.min( best, dx * dx + dy * dy + dz * dz );
        }
        return Math.sqrt( best );
    }

    // Teleport nach der Freigabe; false = nicht an den Client
    private boolean afterArrival(ByteBuf buf)
    {
        long now = System.currentTimeMillis();
        boolean pending = stayId >= 0 && now < stayUntil;
        if ( !pending && now >= watchTeleportsUntil )
        {
            return true;
        }
        int teleportId = DefinedPacket.readVarInt( buf );
        double x = buf.readDouble();
        double y = buf.readDouble();
        double z = buf.readDouble();
        buf.skipBytes( 24 + 8 );
        int relatives = buf.readInt();
        if ( pending && ( relatives & 0b111 ) == 0 && Math.abs( x - stayX ) <= 0.5 && Math.abs( y - stayY ) <= 0.5 && Math.abs( z - stayZ ) <= 0.5 )
        {
            // Noch einmal dasselbe Ziel, bevor der Client bestätigt hat (Plugin teleportiert beim Join erneut, oder der
            // Server wiederholt seinen Teleport): wieder stehen lassen, sonst ginge es doch zurück
            stayId = teleportId;
            con.getCh().write( stayPacket( teleportId ) );
            SeamlessSwitch.info( con, String.format( Locale.ROOT, "zweiter Teleport aufs Ankunftsziel (ID %d) abgefangen", teleportId ) );
            return false;
        }
        SeamlessSwitch.info( con, String.format( Locale.ROOT, "Teleport kurz nach dem Wechsel: ID %d nach %.2f %.2f %.2f (relativ %d), Client bei %.2f %.2f %.2f",
                teleportId, x, y, z, relatives, clientX, clientY, clientZ ) );
        stayId = -1;
        return true;
    }

    // Der Client hat das Stehenbleiben bestätigt: der Server steht jetzt am Ankunftsziel, der Client woanders.
    // Den Server mit eigenen Schritten nachholen, je Tick einer (der Server prüft ab Tickbeginn: im i-ten Paket
    // höchstens 10 * Wurzel(i) Blöcke). Solange hält onServerbound die Bewegungen des Clients zurück.
    private void catchUp(ServerConnection server)
    {
        catchUpServer = server;
        catchUpX = stayX;
        catchUpY = stayY;
        catchUpZ = stayZ;
        catchUpSteps = 0;
        catchUpStart = distanceToClient( stayX, stayY, stayZ );
        catchingUp = true;
        catchUpStep();
    }

    private void catchUpStep()
    {
        ServerConnection server = catchUpServer;
        if ( !catchingUp || server == null || server.isObsolete() || server != con.getServer() || con.getCh().isClosed() )
        {
            catchingUp = false;
            return;
        }
        double dx = clientX - catchUpX;
        double dy = clientY - catchUpY;
        double dz = clientZ - catchUpZ;
        double distance = Math.sqrt( dx * dx + dy * dy + dz * dz );
        boolean last = distance <= SeamlessSwitch.CATCH_UP_STEP || catchUpSteps >= 8;
        if ( last )
        {
            catchUpX = clientX;
            catchUpY = clientY;
            catchUpZ = clientZ;
        } else
        {
            double f = SeamlessSwitch.CATCH_UP_STEP / distance;
            catchUpX += dx * f;
            catchUpY += dy * f;
            catchUpZ += dz * f;
        }
        ByteBuf move = toServer( Ids.SB_MOVE_PLAYER_POS );
        move.writeDouble( catchUpX );
        move.writeDouble( catchUpY );
        move.writeDouble( catchUpZ );
        move.writeByte( clientOnGround ? 1 : 0 );
        server.getCh().write( move );
        catchUpSteps++;
        if ( catchUpSteps == 1 && glideHold )
        {
            // Erst nach diesem Schritt ist der Spieler für den Server in der Luft: gleich versuchen, falls die Elytra
            // schon da ist
            glideServer = server;
            tryGlide();
        }
        if ( !last )
        {
            con.getCh().getHandle().eventLoop().schedule( this::catchUpStep, 60, TimeUnit.MILLISECONDS );
            return;
        }
        catchingUp = false;
        if ( ( keptFlags & FLAG_SPRINTING ) != 0 )
        {
            server.getCh().write( playerCommand( Ids.COMMAND_START_SPRINTING ) );
        }
        if ( catchUpSteps > 1 )
        {
            SeamlessSwitch.info( con, String.format( Locale.ROOT, "Server nachgeholt: %.1f Blöcke in %d Schritten", catchUpStart, catchUpSteps ) );
        }
    }

    // Was der Client beim Wechsel tat und der neue Server nicht weiß: sprinten (Gleiten: startGlideHold)
    private void announceMovementState(ServerConnection server)
    {
        if ( ( keptFlags & FLAG_SPRINTING ) != 0 )
        {
            server.getCh().write( playerCommand( Ids.COMMAND_START_SPRINTING ) );
        }
    }

    /*========================================================================*/
    // Gleiten über den Wechsel halten

    // Wechsel mit behaltener Position: gleitet der Client, bleibt er dabei, bis der neue Server mitgleitet
    private void startGlideHold()
    {
        glideServer = null;
        serverFlags = 0;
        serverGlidingSince = 0;
        lastGlideTry = 0;
        glideTries = 0;
        glideHold = ( keptFlags & FLAG_FALL_FLYING ) != 0 && !clientOnGround;
        if ( glideHold )
        {
            glideHoldStart = System.currentTimeMillis();
            scheduleGlideStep( generation );
        }
    }

    private void scheduleGlideStep(int holdGeneration)
    {
        con.getCh().getHandle().eventLoop().schedule( () -> glideStep( holdGeneration ), 50, TimeUnit.MILLISECONDS );
    }

    private void glideStep(int holdGeneration)
    {
        if ( !glideHold )
        {
            return;
        }
        if ( generation != holdGeneration || con.getCh().isClosed() || dead )
        {
            glideHold = false;
            return;
        }
        long now = System.currentTimeMillis();
        long held = now - glideHoldStart;
        if ( serverGlidingSince != 0 && now - serverGlidingSince >= SeamlessSwitch.GLIDE_STABLE_MS )
        {
            glideHold = false;
            SeamlessSwitch.info( con, String.format( Locale.ROOT, "Gleiten übernommen: Server gleitet nach %d ms (%d Versuche)",
                    serverGlidingSince - glideHoldStart, glideTries ) );
            return;
        }
        if ( clientOnGround )
        {
            endGlideHold( "Client gelandet", held );
            return;
        }
        if ( held >= SeamlessSwitch.GLIDE_HOLD_MS )
        {
            endGlideHold( "Server lässt nicht gleiten", held );
            return;
        }
        if ( now - lastGlideTry >= SeamlessSwitch.GLIDE_RETRY_MS )
        {
            tryGlide();
        }
        scheduleGlideStep( holdGeneration );
    }

    // Dem Server das Gleiten melden, solange er nicht gleitet. Geht es noch nicht (Elytra nicht geladen, für ihn am
    // Boden), schickt er "Gleiten aus" zurück; das schluckt track(), solange gehalten wird
    private void tryGlide()
    {
        ServerConnection server = glideServer;
        if ( !glideHold || serverGlidingSince != 0 || server == null || server.isObsolete() || server != con.getServer() || phase != Phase.IDLE )
        {
            return;
        }
        server.getCh().write( playerCommand( Ids.COMMAND_START_FALL_FLYING ) );
        lastGlideTry = System.currentTimeMillis();
        glideTries++;
    }

    // Ohne Übernahme zu Ende: dem Client die echten Flags des Servers, sonst glitte er am Boden weiter
    private void endGlideHold(String reason, long held)
    {
        glideHold = false;
        int flags = serverFlags & ~FLAG_FALL_FLYING;
        ByteBuf data = toClient( Ids.SET_ENTITY_DATA );
        DefinedPacket.writeVarInt( con.getClientEntityId(), data );
        metaByte( data, 0, flags );
        data.writeByte( 0xFF );
        con.getCh().write( data );
        ownFlags = flags;
        SeamlessSwitch.info( con, String.format( Locale.ROOT, "Gleiten nicht übernommen (%s) nach %d ms, %d Versuche", reason, held, glideTries ) );
    }

    private ByteBuf playerCommand(int action)
    {
        ByteBuf command = toServer( Ids.SB_PLAYER_COMMAND );
        DefinedPacket.writeVarInt( con.getServerEntityId(), command );
        DefinedPacket.writeVarInt( action, command );
        DefinedPacket.writeVarInt( 0, command );
        return command;
    }

    // Teleport, der nichts ändert: Position, Drehung und Schwung relativ, alles 0
    private ByteBuf stayPacket(int teleportId)
    {
        return writeStay( toClient( Ids.PLAYER_POSITION ), teleportId );
    }

    static ByteBuf writeStay(ByteBuf out, int teleportId)
    {
        DefinedPacket.writeVarInt( teleportId, out );
        out.writeZero( 6 * 8 + 2 * 4 );
        out.writeInt( RELATIVE_ALL );
        return out;
    }

    // Bewegungen des Clients mitlesen (UpstreamBridge.shouldHandle, also auch verworfene)
    public void watchClient(PacketWrapper packet)
    {
        if ( packet.protocol != Protocol.GAME )
        {
            return;
        }
        ByteBuf buf = packet.buf.duplicate();
        try
        {
            int id = Ids.serverboundBase( protocol(), DefinedPacket.readVarInt( buf ) );
            if ( id == Ids.SB_MOVE_PLAYER_POS || id == Ids.SB_MOVE_PLAYER_POS_ROT || id == Ids.SB_MOVE_VEHICLE )
            {
                double x = buf.readDouble();
                double y = buf.readDouble();
                double z = buf.readDouble();
                if ( Double.isFinite( x ) && Double.isFinite( y ) && Double.isFinite( z ) )
                {
                    clientX = x;
                    clientY = y;
                    clientZ = z;
                    clientPosKnown = true;
                    trail[trailNext * 3] = x;
                    trail[trailNext * 3 + 1] = y;
                    trail[trailNext * 3 + 2] = z;
                    trailNext = ( trailNext + 1 ) % TRAIL;
                    trailCount = Math.min( trailCount + 1, TRAIL );
                }
                if ( id == Ids.SB_MOVE_PLAYER_POS )
                {
                    clientOnGround = ( buf.readUnsignedByte() & 1 ) != 0;
                } else if ( id == Ids.SB_MOVE_PLAYER_POS_ROT )
                {
                    buf.skipBytes( 8 );
                    clientOnGround = ( buf.readUnsignedByte() & 1 ) != 0;
                }
            } else if ( id == Ids.SB_PLAYER_INPUT )
            {
                byte[] input = new byte[ buf.readableBytes() ];
                buf.readBytes( input );
                lastInput = input;
            } else if ( id == Ids.SB_MOVE_PLAYER_ROT )
            {
                buf.skipBytes( 8 );
                clientOnGround = ( buf.readUnsignedByte() & 1 ) != 0;
            } else if ( id == Ids.SB_MOVE_PLAYER_STATUS_ONLY )
            {
                clientOnGround = ( buf.readUnsignedByte() & 1 ) != 0;
            }
        } catch ( RuntimeException ex )
        {
            // Unlesbar: Position bleibt, wie sie war
        }
    }

    private void clearWorld()
    {
        entities.clear();
        carried.clear();
        chunks.clear();
        ownEffects.clear();
        cooldowns.clear();
        fireworks.clear();
        openContainer = -1;
    }

    /*========================================================================*/
    // Pakete Client -> Server

    // null = nicht weiterleiten
    public PacketWrapper onServerbound(PacketWrapper packet)
    {
        ByteBuf buf = packet.buf.duplicate();
        try
        {
            int id = DefinedPacket.readVarInt( buf );
            if ( packet.protocol == Protocol.CONFIGURATION )
            {
                // Konfig-Nummern Client -> Server sind in allen Fassungen gleich
                return onServerboundConfig( packet, buf, id );
            }
            if ( packet.protocol != Protocol.GAME )
            {
                return packet;
            }
            id = Ids.serverboundBase( protocol(), id );
            if ( id == Ids.SB_ACCEPT_TELEPORTATION && stayId >= 0 && DefinedPacket.readVarInt( buf ) == stayId )
            {
                // Bestätigung fürs Stehenbleiben: erst sie, dann holt der Proxy den Server zur echten Position nach
                int accepted = stayId;
                stayId = -1;
                ServerConnection server = con.getServer();
                if ( server != null && !server.isObsolete() )
                {
                    if ( buf.readableBytes() >= 3 * 8 + 2 * 4 )
                    {
                        // Ab 26.3 steht die Position des Clients in der Bestätigung, und ViaVersion macht daraus für ältere
                        // Server einen Schritt dorthin: zu weit. Hier die Stelle, an die der Server ihn gesetzt hat.
                        buf.skipBytes( 3 * 8 );
                        ByteBuf rewritten = toServer( Ids.SB_ACCEPT_TELEPORTATION );
                        DefinedPacket.writeVarInt( accepted, rewritten );
                        rewritten.writeDouble( stayX );
                        rewritten.writeDouble( stayY );
                        rewritten.writeDouble( stayZ );
                        rewritten.writeBytes( buf );
                        server.getCh().write( rewritten );
                    } else
                    {
                        server.getCh().write( packet );
                    }
                    catchUp( server );
                    return null;
                }
                return packet;
            }
            if ( catchingUp && ( id == Ids.SB_MOVE_PLAYER_POS || id == Ids.SB_MOVE_PLAYER_POS_ROT ) )
            {
                // Der Server wird noch nachgeholt: dieser Schritt käme ihm zu weit vor (die Position kennt watchClient schon)
                return null;
            }
            if ( phase == Phase.FROZEN && hovering && id == Ids.SB_PLAYER_ABILITIES )
            {
                // Der Schwebe-Flug ist nur geliehen; ein "ich fliege" vom Client wäre für das Anticheat ein Flug-Hack
                return null;
            }
            if ( id == Ids.SB_CHAT_SESSION_UPDATE )
            {
                clientChatSession = copy( packet.buf );
            } else if ( id == Ids.SB_RESOURCE_PACK )
            {
                packStatus( DefinedPacket.readUUID( buf ), DefinedPacket.readVarInt( buf ) );
            }
        } catch ( RuntimeException ex )
        {
            return packet;
        }

        ByteBuf rewritten = EntityIdRewriter.rewriteServerbound( packet.buf, con.getClientEntityId(), con.getServerEntityId(), protocol() );
        if ( rewritten != null )
        {
            return new PacketWrapper( packet.packet, rewritten, packet.protocol );
        }
        return packet;
    }

    private PacketWrapper onServerboundConfig(PacketWrapper packet, ByteBuf buf, int id)
    {
        switch ( id )
        {
            case Ids.CFG_SB_SELECT_KNOWN_PACKS:
                if ( phase == Phase.FALLBACK && answeredKnownPacks )
                {
                    // Hat das Backend schon von uns bekommen
                    answeredKnownPacks = false;
                    return null;
                }
                clientKnownPacksReply = copy( packet.buf );
                return packet;
            case Ids.CFG_SB_RESOURCE_PACK:
                UUID uuid = DefinedPacket.readUUID( buf );
                int action = DefinedPacket.readVarInt( buf );
                if ( phase == Phase.FALLBACK && answeredPacks.contains( uuid ) )
                {
                    if ( isTerminalPackAction( action ) )
                    {
                        answeredPacks.remove( uuid );
                    }
                    return null;
                }
                packStatus( uuid, action );
                return packet;
            case Ids.CFG_SB_FINISH:
                if ( phase == Phase.FALLBACK )
                {
                    phase = Phase.IDLE;
                }
                return packet;
            default:
                return packet;
        }
    }

    /*========================================================================*/
    // Abbruch

    // Backend weg oder gekickt: laufenden Versuch verwerfen
    public void reset(String why)
    {
        if ( !active )
        {
            return;
        }
        if ( phase != Phase.IDLE )
        {
            SeamlessSwitch.debug( con, "Versuch abgebrochen: " + why );
        }
        if ( phase == Phase.FROZEN )
        {
            release( false );
        }
        phase = Phase.IDLE;
        target = null;
        fallbackAckPending = false;
        configDigest = null;
        releaseBuffered();
    }

    public void onServerGone(ServerConnection server)
    {
        if ( target == server && phase != Phase.IDLE )
        {
            reset( "Server getrennt" );
        }
    }

    /*
     * Solange der Proxy die Konfiguration abfängt oder auf den Login wartet, ist der alte Server
     * schon getrennt und der Client steht in einer eingefrorenen Kopie der alten Welt: seine
     * Eingaben verwirft der Proxy, auch Befehle wie /lobby. Hängt der Zielserver dabei, käme der
     * Spieler sonst erst durch den Timeout des Clients frei (Live-Log 02.11.2026, zweimal Duels-1).
     */
    private void scheduleSwitchTimeout()
    {
        if ( SeamlessSwitch.SWITCH_TIMEOUT_MS <= 0 )
        {
            return;
        }
        final int attempt = generation;
        con.getCh().getHandle().eventLoop().schedule( () ->
        {
            if ( generation == attempt && ( phase == Phase.ABSORBING || phase == Phase.AWAIT_LOGIN ) )
            {
                abortStuckSwitch();
            }
        }, SeamlessSwitch.SWITCH_TIMEOUT_MS, TimeUnit.MILLISECONDS );
    }

    private void abortStuckSwitch()
    {
        ServerConnection stuck = target;
        // Vor dem Zurücksetzen festhalten, danach sind Puffer und Phase weg
        String where = phase == Phase.AWAIT_LOGIN ? "vor dem Login" : "in der Konfiguration (" + buffered.size() + " Pakete, zuletzt Nr. " + lastConfigPacket
                + ", KnownPacks " + ( !knownPacksAsked ? "nicht angefragt" : answeredKnownPacks ? "beantwortet" : "unbeantwortet" ) + ")";
        reset( "Zielserver hängt" );
        if ( stuck == null || con.getCh().isClosed() )
        {
            return;
        }
        SeamlessSwitch.info( con, stuck.getInfo().getName() + " hängt " + where + " seit " + SeamlessSwitch.SWITCH_TIMEOUT_MS + " ms, zurück in eine Lobby" );
        // Pakete des hängenden Servers ab jetzt verwerfen. Getrennt wird er erst im cutThrough zur Lobby:
        // Schlösse der Kanal, solange er noch con.getServer() ist, hielte der HoldGuard des Proxy-Plugins
        // den Spieler bei SMP- und Lobby-Zielen fest, statt ihn gehen zu lassen.
        stuck.setObsolete( true );

        ServerInfo back = ( origin == null ) ? null : ProxyServer.getInstance().getServerInfo( origin );
        if ( back == null )
        {
            back = con.updateAndGetNextServer( stuck.getInfo() );
        }
        if ( back == null )
        {
            con.disconnect( BungeeCord.getInstance().getTranslation( "lost_connection" ) );
            return;
        }
        con.sendMessage( TextComponent.fromLegacy( STUCK_MESSAGE ) );
        // Wie bei einem abgestürzten Server: CloudNet tauscht das Ziel gegen eine freie Lobby.
        // dimensionChange: scheitert die Verbindung, trennt BungeeCord den Spieler, statt nur zu schreiben
        con.setDimensionChange( true );
        con.connect( ServerConnectRequest.builder().target( back ).reason( ServerConnectEvent.Reason.SERVER_DOWN_REDIRECT ).callback( (result, error) ->
        {
            // Abgelehnt, etwa vom RestartConnectGuard ohne freie Lobby: lieber trennen als eingefroren stehen lassen
            if ( result == ServerConnectRequest.Result.EVENT_CANCEL && con.getServer() == stuck && !con.getCh().isClosing() )
            {
                con.disconnect( BungeeCord.getInstance().getTranslation( "lost_connection" ) );
            }
        } ).build() );
    }

    /*========================================================================*/
    // Hilfen

    private static boolean isTerminalPackAction(int action)
    {
        return action != 3 && action != 4;
    }

    private void packStatus(UUID uuid, int action)
    {
        if ( action == 0 )
        {
            String hash = pushedPacks.get( uuid );
            if ( hash != null )
            {
                loadedPacks.add( packKey( uuid, hash ) );
            }
        } else if ( isTerminalPackAction( action ) )
        {
            forgetPack( uuid );
        }
    }

    private void forgetPack(UUID uuid)
    {
        String prefix = uuid + "|";
        loadedPacks.removeIf( key -> key.startsWith( prefix ) );
    }

    private static String packKey(UUID uuid, String hash)
    {
        return uuid + "|" + hash;
    }

    private void releaseBuffered()
    {
        for ( Object entry : buffered )
        {
            if ( entry instanceof ByteBuf )
            {
                ( (ByteBuf) entry ).release();
            }
        }
        buffered.clear();
    }

    private void digest(ByteBuf buf)
    {
        if ( configDigest == null )
        {
            configDigest = new ConfigFingerprint();
        }
        configDigest.addPacket( buf, protocol() );
    }

    private void digestKnownPacks(KnownPacks knownPacks)
    {
        if ( configDigest == null )
        {
            configDigest = new ConfigFingerprint();
        }
        StringBuilder text = new StringBuilder( "packs:" );
        for ( KnownPacks.KnownPack pack : knownPacks.getKnownPacks() )
        {
            text.append( pack.getNamespace() ).append( ':' ).append( pack.getId() ).append( ':' ).append( pack.getVersion() ).append( ';' );
        }
        configDigest.addKnownPacks( text.toString() );
    }

    private static byte[] copy(ByteBuf buf)
    {
        byte[] bytes = new byte[ buf.readableBytes() ];
        buf.getBytes( buf.readerIndex(), bytes );
        return bytes;
    }
}
