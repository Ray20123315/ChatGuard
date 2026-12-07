package tw.chatguard.mod.mixin;

import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tw.chatguard.NativeGuard;
import tw.chatguard.mod.NativeChatHook;

/** Retains the original signed/filtered message and invokes its original continuation once. */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class NativeChatMixin implements NativeChatHook {
    @Shadow public ServerPlayer player;
    @Shadow private void broadcastChatMessage(PlayerChatMessage message){throw new AssertionError();}
    @Unique private PlayerChatMessage chatguard$approved;
    @Inject(method="broadcastChatMessage",at=@At("HEAD"),cancellable=true)
    private void chatguard$gate(PlayerChatMessage message,CallbackInfo ci){
        if(chatguard$approved==message){chatguard$approved=null;return;}
        ci.cancel();
        NativeGuard.intercept(player,message,()->{
            chatguard$approved=message;
            try{broadcastChatMessage(message);}
            finally{chatguard$approved=null;}
        });
    }
    @Inject(method="performUnsignedChatCommand",at=@At("HEAD"),cancellable=true,require=0)
    private void chatguard$command(String command,CallbackInfo ci){
        if(!NativeGuard.allowCommand(player,command))ci.cancel();
    }
    @Inject(method="handleSetCreativeModeSlot",at=@At("HEAD"),cancellable=true)
    private void chatguard$creativeItem(ServerboundSetCreativeModeSlotPacket packet,CallbackInfo ci){
        if(!NativeGuard.allowCreativeItem(player,packet.itemStack(),packet.slotNum()))ci.cancel();
    }
    @Inject(method="sendPlayerChatMessage",at=@At("TAIL"))
    private void chatguard$delivery(PlayerChatMessage message,ChatType.Bound type,CallbackInfo ci){
        NativeGuard.delivered(player,message);
    }
}
