package tw.chatguard.mod;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraft.server.level.ServerPlayer;
import tw.chatguard.NativeGuard;

@Mod("chatguard")
public final class ForgeChatGuard {
    public ForgeChatGuard(){
        ServerStartedEvent.BUS.addListener(e->NativeGuard.start(e.getServer(),FMLPaths.CONFIGDIR.get().resolve("chatguard")));
        ServerStoppingEvent.BUS.addListener(e->NativeGuard.stop());
        RegisterCommandsEvent.BUS.addListener(e->NativeGuard.register(e.getDispatcher()));
        PlayerEvent.PlayerLoggedInEvent.BUS.addListener(e->{if(e.getEntity() instanceof ServerPlayer p)NativeGuard.joined(p);});
        PlayerEvent.PlayerLoggedOutEvent.BUS.addListener(e->{if(e.getEntity() instanceof ServerPlayer p)NativeGuard.left(p);});
        BlockEvent.BreakEvent.BUS.addListener(ForgeChatGuard::onBreak);
    }
    private static boolean onBreak(BlockEvent.BreakEvent e){return e.getPlayer() instanceof ServerPlayer p&&!NativeGuard.allowBreak(p,e.getLevel(),e.getPos());}
}
