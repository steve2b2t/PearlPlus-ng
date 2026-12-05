package dev.zenith.pearlplus.module;

import com.zenith.util.ChatUtil;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;

import static com.zenith.Globals.CONFIG;

final class PearlWhispers {
    private PearlWhispers() {}

    static ServerboundChatPacket packet(String recipient, String message) {
        String command = CONFIG.client.extra.whisperCommand.strip();
        if (!command.startsWith("/")) {
            command = "/" + command;
        }
        // Zenith strips the leading slash and selects/signs the command from the server's command tree.
        return new ServerboundChatPacket(ChatUtil.sanitizeChatMessage(command + " " + recipient + " " + message));
    }
}
