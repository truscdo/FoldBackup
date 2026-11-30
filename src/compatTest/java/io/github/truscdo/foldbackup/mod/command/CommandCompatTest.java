package io.github.truscdo.foldbackup.mod.command;

import net.minecraft.SharedConstants;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class CommandCompatTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void runCommandClickRoundTripsThroughRunCommandValue() {
        ClickEvent event = CommandCompat.runCommandClick("/foldbackup list 2");
        assertNotNull(event);
        assertEquals("/foldbackup list 2", CommandCompat.runCommandValue(event));
    }

    @Test
    void runCommandValueReturnsNullForNullEvent() {
        assertNull(CommandCompat.runCommandValue(null));
    }

    @Test
    void runCommandValueReturnsNullForNonRunCommandClick() throws Exception {
        ClickEvent event = copyToClipboardClick("hello");
        assertNotNull(event);
        assertNull(CommandCompat.runCommandValue(event));
    }

    private static ClickEvent copyToClipboardClick(String value) throws Exception {
        try {
            Class<?> copyClass = Class.forName("net.minecraft.network.chat.ClickEvent$CopyToClipboard");
            return (ClickEvent) copyClass.getConstructor(String.class).newInstance(value);
        } catch (ClassNotFoundException ignored) {
            return ClickEvent.class
                    .getConstructor(ClickEvent.Action.class, String.class)
                    .newInstance(ClickEvent.Action.COPY_TO_CLIPBOARD, value);
        }
    }

    @Test
    void chatEventsAttachToComponentStyleAcrossVersions() {
        HoverEvent hover = CommandCompat.showTextHover(Component.literal("tip"));
        assertNotNull(hover);

        Component component = Component.literal("x").withStyle(s -> s
                .withClickEvent(CommandCompat.runCommandClick("/foldbackup info S-1"))
                .withHoverEvent(hover));

        Style style = component.getStyle();
        assertEquals("/foldbackup info S-1", CommandCompat.runCommandValue(style.getClickEvent()));
        assertNotNull(style.getHoverEvent());
        assertEquals(hover, style.getHoverEvent());
    }
}
