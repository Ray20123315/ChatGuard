package tw.chatguard.mod;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;
import tw.chatguard.NativeGuard;

public final class FabricChatGuard implements DedicatedServerModInitializer {
    @Override public void onInitializeServer(){
        ServerLifecycleEvents.SERVER_STARTED.register(server->NativeGuard.start(server,FabricLoader.getInstance().getConfigDir().resolve("chatguard")));
        ServerLifecycleEvents.SERVER_STOPPING.register(server->NativeGuard.stop());
        ServerPlayConnectionEvents.JOIN.register((handler,sender,server)->NativeGuard.joined(handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register((handler,server)->NativeGuard.left(handler.player));
        CommandRegistrationCallback.EVENT.register((dispatcher,registry,environment)->NativeGuard.register(dispatcher));
        PlayerBlockBreakEvents.BEFORE.register((world,player,pos,state,entity)->!(player instanceof ServerPlayer sp)||NativeGuard.allowBreak(sp,pos.toString()));
    }
}
