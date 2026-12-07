package tw.chatguard;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import java.util.*;
import tw.chatguard.core.*;

/** Native server-side scan and packet attribution. No client mod required. */
final class NativeIllegalItems {
    private final NativeGuard g;
    private final MinecraftServer server;
    private final NativeSettings cfg;
    private final Set<UUID> pending=new HashSet<>();
    private final Map<UUID,Long> removedRecently=new HashMap<>();
    private final WindowLimiter<String> audit=new WindowLimiter<>(8192);
    private int cursor;
    NativeIllegalItems(NativeGuard g,MinecraftServer server,NativeSettings cfg){this.g=g;this.server=server;this.cfg=cfg;}
    private String invalid(ItemStack s){
        if(s.isEmpty())return null;
        List<IllegalItemPolicy.Enchant> list=new ArrayList<>();
        for(var type:List.of(DataComponents.ENCHANTMENTS,DataComponents.STORED_ENCHANTMENTS)){
            ItemEnchantments e=s.getOrDefault(type,ItemEnchantments.EMPTY);
            for(var h:e.keySet())list.add(new IllegalItemPolicy.Enchant(h.unwrapKey().map(Object::toString).orElse("enchantment"),e.getLevel(h),h.value().getMaxLevel()));
        }
        return cfg.itemPolicy.violation(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(),s.getCount(),s.getMaxStackSize(),list);
    }
    private void record(ServerPlayer holder,String detail){
        String who=holder==null?"":holder.getUUID().toString();long now=System.currentTimeMillis();
        if(audit.hit(who+":"+detail,now,30000,1)==WindowLimiter.Result.ALLOW)
            g.incident("ILLEGAL_ITEM_REMOVED","","","Removed/blocked illegal stack; holder="+who+" (not creator attribution); "+detail);
    }
    private void mark(ServerPlayer p){removedRecently.put(p.getUUID(),System.currentTimeMillis()+5000);}
    private void clean(Container inv,ServerPlayer p){
        for(int i=0;i<inv.getContainerSize();i++){String why=invalid(inv.getItem(i));if(why==null)continue;inv.setItem(i,ItemStack.EMPTY);inv.setChanged();mark(p);record(p,why);}
    }
    void scan(ServerPlayer p){
        if(!cfg.itemsEnabled||!server.isSameThread())return;
        clean(p.getInventory(),p);clean(p.getEnderChestInventory(),p);
        if(p.containerMenu==p.inventoryMenu){String why=invalid(p.containerMenu.getCarried());if(why!=null){p.containerMenu.setCarried(ItemStack.EMPTY);mark(p);record(p,why);}}
    }
    void sweep(){
        if(!cfg.itemsEnabled)return;
        long now=System.currentTimeMillis();removedRecently.entrySet().removeIf(e->e.getValue()<=now);
        var players=List.copyOf(server.getPlayerList().getPlayers());if(players.isEmpty()){cursor=0;return;}
        for(int i=0;i<Math.min(32,players.size());i++)scan(players.get(Math.floorMod(cursor++,players.size())));
    }
    private static boolean heldIn(Container inv,ItemStack s){for(int i=0;i<inv.getContainerSize();i++)if(ItemStack.isSameItemSameComponents(inv.getItem(i),s))return true;return false;}
    boolean creative(ServerPlayer p,ItemStack stack,int slot){
        if(!cfg.itemsEnabled||!server.isSameThread())return true;
        String why=invalid(stack);if(why==null)return true;
        record(p,why);
        boolean held=heldIn(p.getInventory(),stack)||heldIn(p.getEnderChestInventory(),stack)||ItemStack.isSameItemSameComponents(p.containerMenu.getCarried(),stack);
        boolean recent=removedRecently.getOrDefault(p.getUUID(),0L)>System.currentTimeMillis();
        boolean validSlot=slot<0||(slot>=1&&slot<=45);
        if(IllegalItemPolicy.shouldSanction(true,cfg.itemsAutoBan,cfg.admins.contains(p.getUUID()),validSlot&&p.isCreative(),held,recent)){
            UUID id=p.getUUID();
            if(pending.size()<1024&&pending.add(id)){
                if(!g.persistItemBan(id,why,()->pending.remove(id))){pending.remove(id);p.connection.disconnect(net.minecraft.network.chat.Component.literal("ChatGuard：非法物品提交已阻擋，安全系統忙碌。"));}
            }
        }
        scan(p);p.containerMenu.broadcastFullState();
        return false;
    }
    boolean allowEntity(ItemEntity e){
        if(!cfg.itemsEnabled||!server.isSameThread())return true;
        String why=invalid(e.getItem());if(why==null)return true;record(null,why);return false;
    }
}
