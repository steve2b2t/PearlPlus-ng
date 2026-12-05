package dev.zenith.pearlplus.module;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.zenith.Proxy;
import com.zenith.cache.data.chunk.BlockStatePredictionHandler;
import com.zenith.cache.data.chunk.Chunk;
import com.zenith.cache.data.entity.EntityStandard;
import com.zenith.command.api.CommandContext;
import com.zenith.command.brigadier.MessageArgument;
import com.zenith.discord.Embed;
import com.zenith.event.chat.WhisperChatEvent;
import com.zenith.feature.player.Bot;
import com.zenith.feature.player.RotationHelper;
import com.zenith.feature.player.World;
import com.zenith.mc.block.BlockPos;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.module.api.Module;
import com.zenith.network.client.ClientSession;
import com.zenith.network.client.handler.outgoing.OutgoingChatHandler;
import dev.zenith.pearlplus.PearlPlusConfig;
import dev.zenith.pearlplus.PearlPlusPlugin;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntry;
import org.geysermc.mcprotocollib.protocol.data.game.chunk.ChunkSection;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPunchPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CONFIG;
import static org.junit.jupiter.api.Assertions.*;

class ZenithCompatibilityTest {
    private static final BlockPos TARGET = new BlockPos(2, 64, 4);
    private static final UUID OWNER = UUID.randomUUID();
    private final List<Embed> notifications = new ArrayList<>();
    private final Module notifier = new Module() {
        @Override public boolean enabledSetting() { return true; }
        @Override public void discordAndIngameNotification(Embed embed) { notifications.add(embed); }
    };
    private RecordingClient client;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        PearlPlusPlugin.PLUGIN_CONFIG = new PearlPlusConfig();
        PearlPlusPlugin.PLUGIN_CONFIG.autoLoad.returnToStartPos = false;
        PearlPlusPlugin.PLUGIN_CONFIG.autoLoad.dropPearlAfterLoad = false;
        PearlPlusPlugin.PLUGIN_CONFIG.restock.enabled = false;
        PearlPlusPlugin.LOG = ComponentLogger.logger("PearlPlusTest");
        CACHE.getPlayerCache().getThePlayer().setX(0).setY(0).setZ(0);
        client = new RecordingClient();
        setField(Proxy.class, Proxy.getInstance(), "client", client);
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        PearlManager.cancelPendingLookClick();
        PearlManager.cancelPendingClaimReleases();
        CACHE.getChunkCache().getCache().clear();
        CACHE.getEntityCache().getEntities().clear();
        CACHE.getProfileCache().setProfile(null);
        CACHE.getChatCache().setCommandDispatcher(new CommandDispatcher<>()).setCommandTreeParsed(false);
        CONFIG.client.extra.whisperCommand = "msg";
        CONFIG.client.chatSigning.signCommands = true;
        setField(Proxy.class, Proxy.getInstance(), "client", null);
        client.transport.finishAndReleaseAll();
    }

    @Test
    void rayLockedClickSendsOnlyUseItemOnAndPunchOnce() throws ReflectiveOperationException {
        prepareTrapdoor();
        startPendingClick();
        tick(GrimInteract.LOOK_TICKS);
        assertTrue(client.packets.isEmpty());

        tick(GrimInteract.LOOK_LOCK_TIMEOUT_TICKS + 2);
        assertEquals(2, client.packets.size());
        var use = assertInstanceOf(ServerboundUseItemOnPacket.class, client.packets.getFirst());
        assertEquals(TARGET.x(), use.getX());
        assertEquals(TARGET.y(), use.getY());
        assertEquals(TARGET.z(), use.getZ());
        assertEquals(Hand.MAIN_HAND, use.getHand());
        assertEquals(1, use.getSequence());
        assertSame(ServerboundPunchPacket.INSTANCE, client.packets.getLast());
        var codec = MinecraftCodec.CODEC.getCodec(ProtocolState.GAME);
        for (var packet : client.packets) {
            assertEquals(packet.getClass(), codec.getServerboundClass(codec.getServerboundId(packet)));
        }
        assertFalse(CACHE.getChunkCache().getBlockStatePredictionHandler().isPredicting());
        assertEquals(List.of("Pearl Loaded!"), notifications.stream().map(Embed::title).toList());
    }

    @Test
    void rayMissStillTimesOutWithoutSendingPackets() throws ReflectiveOperationException {
        prepareTrapdoor();
        setField(Bot.class, BOT, "yaw", BOT.getYaw() + 180f);
        startPendingClick();

        tick(GrimInteract.LOOK_TICKS + GrimInteract.LOOK_LOCK_TIMEOUT_TICKS);
        assertTrue(notifications.isEmpty());
        tick(2);
        assertTrue(client.packets.isEmpty());
        assertEquals("Not looking at the trapdoor, click aborted", notifications.getFirst().description());
        assertEquals(1, notifications.size());
    }

    @Test
    void failureAfterUseItemOnClearsPendingClickBeforeNextTick() throws ReflectiveOperationException {
        prepareTrapdoor();
        client.failPunch = true;
        startPendingClick();

        tick(GrimInteract.LOOK_TICKS + 1);
        client.failPunch = false;
        tick(GrimInteract.LOOK_LOCK_TIMEOUT_TICKS + 2);

        assertEquals(1, client.packets.size());
        assertInstanceOf(ServerboundUseItemOnPacket.class, client.packets.getFirst());
        assertEquals(1, notifications.size());
        assertEquals("Pearl Load Failed", notifications.getFirst().title());
        assertEquals("Trapdoor interaction failed; the click will not be retried", notifications.getFirst().description());
        assertFalse(CACHE.getChunkCache().getBlockStatePredictionHandler().isPredicting());
    }

    @Test
    void registrationReplyKeepsConfiguredAliasAndUsesZenithSignedDispatch() throws ReflectiveOperationException {
        CONFIG.client.extra.whisperCommand = "/minecraft:msg";
        CONFIG.client.chatSigning.signCommands = true;
        installWhisperCommand("minecraft:msg");
        CACHE.getProfileCache().setProfile(new GameProfile(UUID.randomUUID(), "PearlBot"));
        var module = new AutoDetectModule() {
            @Override public void sendClientPacketAsync(Packet packet) { client.sendAsync(packet); }
        };

        var reply = AutoDetectModule.class.getDeclaredMethod("sendRegistrationWhisper", String.class, String.class);
        reply.setAccessible(true);
        assertEquals(true, reply.invoke(module, "PearlOwner", "Base"));

        var command = assertInstanceOf(ServerboundChatCommandSignedPacket.class, client.packets.getFirst());
        assertEquals("minecraft:msg PearlOwner Pearl Registered. Load me with /w PearlBot load Base", command.getCommand());
        assertEquals(1, client.packets.size());
    }

    @Test
    void loadReplyUsesDefaultMsgAndRespectsUnsignedDispatch() throws ReflectiveOperationException {
        CONFIG.client.extra.whisperCommand = "msg";
        CONFIG.client.chatSigning.signCommands = false;
        installWhisperCommand("msg");
        var module = new AutoLoadModule() {
            @Override public void sendClientPacketAsync(Packet packet) { client.sendAsync(packet); }
            @Override public void discordAndIngameNotification(Embed embed) { }
        };
        var pearl = new PearlManager(module).recordPearl(OWNER, "PearlOwner", "Base", 0, 0, 0);
        CACHE.getEntityCache().getEntities().put(1, new EntityStandard().setEntityType(EntityType.ENDER_PEARL));
        // Exercise the reply branch without entering pathfinding.
        client.connected = false;
        PearlPlusPlugin.PLUGIN_CONFIG.autoLoad.enabled = true;
        PearlPlusPlugin.PLUGIN_CONFIG.autoLoad.whitelistEnabled = false;
        var event = new WhisperChatEvent(false, new PlayerListEntry("PearlOwner", OWNER), null,
                Component.text("load base"), "load base");
        var handler = AutoLoadModule.class.getDeclaredMethod("onWhisper", WhisperChatEvent.class);
        handler.setAccessible(true);
        handler.invoke(module, event);

        var command = assertInstanceOf(ServerboundChatCommandPacket.class, client.packets.getFirst());
        assertEquals("msg PearlOwner Loading pearl " + pearl.pearlId + "... You have 0 pearls left.", command.getCommand());
        assertEquals(1, client.packets.size());
    }

    private void prepareTrapdoor() throws ReflectiveOperationException {
        var section = new ChunkSection(client.getPalettedWorldState());
        section.setBlock(TARGET.x(), TARGET.y() & 15, TARGET.z(), BlockRegistry.OAK_TRAPDOOR.minStateId());
        var chunk = new Chunk(0, 0, new ChunkSection[] {section}, 5, 4, List.of(), null);
        CACHE.getChunkCache().getCache().put(chunk.getChunkPos(), chunk);
        CACHE.getChunkCache().setBlockStatePredictionHandler(new BlockStatePredictionHandler());
        CACHE.getPlayerCache().getThePlayer().setX(2.5).setY(63).setZ(2.5);
        BOT.absMoveTo(2.5, 63, 2.5);
        var center = World.blockInteractionCenter(TARGET.x(), TARGET.y(), TARGET.z());
        var rotation = RotationHelper.rotationTo(center.x(), center.y(), center.z());
        setField(Bot.class, BOT, "yaw", rotation.getX());
        setField(Bot.class, BOT, "pitch", rotation.getY());
    }

    private void startPendingClick() throws ReflectiveOperationException {
        var pearl = new PearlManager(notifier).recordPearl(OWNER, "PearlOwner", "Base", TARGET.x(), TARGET.y(), TARGET.z());
        var start = PearlManager.class.getDeclaredMethod("startLookThenClick", int.class, int.class, int.class,
                PearlPlusConfig.StoredPearl.class, String.class, UUID.class, BlockPos.class, Module.class);
        start.setAccessible(true);
        start.invoke(null, TARGET.x(), TARGET.y(), TARGET.z(), pearl, null, OWNER, TARGET, notifier);
    }

    private static void tick(int count) {
        for (int i = 0; i < count; i++) {
            PearlManager.tickPendingLookClick();
        }
    }

    private static void installWhisperCommand(String alias) {
        var dispatcher = new CommandDispatcher<CommandContext>();
        dispatcher.register(LiteralArgumentBuilder.<CommandContext>literal(alias)
                .then(RequiredArgumentBuilder.<CommandContext, String>argument("target", StringArgumentType.word())
                        .then(RequiredArgumentBuilder.<CommandContext, String>argument("message", MessageArgument.message())
                                .executes(context -> 1))));
        CACHE.getChatCache().setCommandDispatcher(dispatcher).setCommandTreeParsed(true);
    }

    private static void setField(Class<?> type, Object instance, String name, Object value) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static final class RecordingClient extends ClientSession {
        private final List<Packet> packets = new ArrayList<>();
        private final EmbeddedChannel transport = new EmbeddedChannel();
        private final OutgoingChatHandler chatHandler = new OutgoingChatHandler();
        private boolean failPunch;
        private boolean connected = true;

        private RecordingClient() {
            super("localhost", 25565, "127.0.0.1", new MinecraftProtocol("PearlBot"), null);
        }

        @Override public boolean isConnected() { return connected; }

        @Override
        public ChannelFuture send(Packet packet) {
            if (packet instanceof ServerboundChatPacket chat) {
                assertNull(chatHandler.apply(chat, this));
            } else {
                packets.add(packet);
            }
            return transport.newSucceededFuture();
        }

        @Override
        public void sendAsync(Packet packet) {
            if (failPunch && packet instanceof ServerboundPunchPacket) {
                throw new NoClassDefFoundError("simulated swing linkage failure");
            }
            send(packet);
        }
    }
}
