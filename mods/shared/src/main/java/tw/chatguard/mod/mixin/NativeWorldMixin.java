package tw.chatguard.mod.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import tw.chatguard.NativeGuard;

@Mixin(ServerLevel.class)
abstract class NativeWorldMixin {
    @Inject(method="addFreshEntity",at=@At("HEAD"),cancellable=true)
    private void chatguard$spawn(Entity entity,CallbackInfoReturnable<Boolean> ci){
        if(entity instanceof ItemEntity item&&!NativeGuard.allowItemEntity(item)){ci.setReturnValue(false);return;}
        if(!(entity instanceof ServerPlayer)&&!NativeGuard.allowSpawn((ServerLevel)(Object)this,entity.blockPosition()))ci.setReturnValue(false);
    }
    // Optional because neighbor-update overloads differ across Minecraft generations.
    @Inject(method="updateNeighborsAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;)V",at=@At("HEAD"),cancellable=true,require=0)
    private void chatguard$neighbor(BlockPos pos,Block block,CallbackInfo ci){
        if(!NativeGuard.allowNeighbor((ServerLevel)(Object)this,pos))ci.cancel();
    }
}
