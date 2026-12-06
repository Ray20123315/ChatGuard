package tw.chatguard.mod;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ClickEvent;
public final class ClickText {
    private ClickText(){}
    public static Component run(String text,String cmd){return Component.literal(text).withStyle(s->s.withColor(0x67e8f9).withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,cmd)));}
    public static Component suggest(String text,String cmd){return Component.literal(text).withStyle(s->s.withColor(0x67e8f9).withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND,cmd)));}
}
