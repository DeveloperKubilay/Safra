package org.developerkubilay.safra.client.p2p;

import net.minecraft.event.ClickEvent;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import org.developerkubilay.safra.client.config.RemoteRendezvousConfigUpdater;
import org.developerkubilay.safra.p2p.P2pErrorKind;

public final class P2pErrorComponents {
    private P2pErrorComponents() {
    }

    public static void warmUp() {
        P2pErrorKind.values();
    }

    public static IChatComponent preparationFailure(Throwable throwable) {
        P2pErrorKind kind = P2pErrorKind.classify(throwable);
        if (kind != P2pErrorKind.OTHER) {
            return safraError(new ChatComponentTranslation(kind.translationKey()));
        }
        String message = throwable.getMessage() == null ? throwable.toString() : throwable.getMessage();
        return new ChatComponentTranslation("safra.p2p.prepare_failed", message);
    }

    public static IChatComponent disconnectFailure(IChatComponent details) {
        if (details != null && details.getUnformattedText().startsWith("Safra Error:")) {
            return details;
        }
        P2pManager.ClientFailureContext context = P2pManager.getInstance().consumeClientFailureContext();
        if (!context.p2p()) {
            return details;
        }
        if (context.kind() != P2pErrorKind.OTHER) {
            return safraError(new ChatComponentTranslation(context.kind().translationKey()));
        }
        P2pErrorKind kind = details == null ? P2pErrorKind.OTHER : P2pErrorKind.classify(details.getUnformattedText());
        if (kind != P2pErrorKind.OTHER) {
            return safraError(new ChatComponentTranslation(kind.translationKey()));
        }
        return context.directShareAddress()
            ? safraErrorWithDiscord(new ChatComponentTranslation("safra.p2p.error.direct_fallback"))
            : details;
    }

    private static IChatComponent safraError(IChatComponent details) {
        return new ChatComponentText("Safra Error: " + details.getUnformattedText());
    }

    private static IChatComponent safraErrorWithDiscord(IChatComponent details) {
        String discordUrl = RemoteRendezvousConfigUpdater.discordUrl();
        IChatComponent link = new ChatComponentText(discordUrl).setChatStyle(new ChatStyle()
            .setColor(EnumChatFormatting.BLUE)
            .setUnderlined(Boolean.TRUE)
            .setChatClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, discordUrl)));
        return new ChatComponentText("Safra Error: " + details.getUnformattedText() + "\n").appendSibling(link);
    }
}
