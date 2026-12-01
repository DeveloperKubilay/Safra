package org.developerkubilay.safra.client.p2p;

import net.minecraft.event.ClickEvent;

public final class ShareCodeClickEvent extends ClickEvent {
    public ShareCodeClickEvent(String shareCode) {
        super(Action.SUGGEST_COMMAND, shareCode);
    }
}
