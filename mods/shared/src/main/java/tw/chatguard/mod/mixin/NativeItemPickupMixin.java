package tw.chatguard.mod.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tw.chatguard.NativeGuard;

@Mixin(ItemEntity.class)
abstract class NativeItemPickupMixin {
    @Inject(method="playerTouch",at=@At("HEAD"),cancellable=true)
    private void chatguard$pickup(Player player,CallbackInfo ci){
        if(player instanceof ServerPlayer&&!NativeGuard.allowItemEntity((ItemEntity)(Object)this)){ci.cancel();((ItemEntity)(Object)this).discard();}
    }
}
