package tw.chatguard.mod;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import java.util.*;
import tw.chatguard.NativeGuard;

/** Vanilla chest protocol, no client-side mod or custom item registration. */
public final class NativeMenu {
    private record Entry(Item item,String name,String action,List<String> lore){}
    private static Entry e(Item i,String n,String a){return new Entry(i,n,a,List.of());}
    private NativeMenu(){}
    public static void home(ServerPlayer p){
        Map<Integer,Entry> m=new LinkedHashMap<>();
        m.put(10,e(Items.BOOK,"伺服器條款","terms"));m.put(11,e(Items.SHIELD,"聊天狀態","status"));
        m.put(12,e(Items.PAPER,"我的案件／申訴","cases"));m.put(14,e(Items.REDSTONE,"檢舉玩家","report"));
        if(NativeGuard.isAdmin(p))m.put(16,e(Items.COMPASS,"管理中心","admin"));
        open(p,"ChatGuard｜玩家中心",m);
    }
    public static void terms(ServerPlayer p){
        Map<Integer,Entry> m=new LinkedHashMap<>();
        m.put(11,new Entry(Items.WRITTEN_BOOK,"閱讀完整條款 v"+NativeGuard.termsVersion(),"rules",NativeGuard.termsLines()));
        m.put(13,new Entry(Items.LIME_DYE,"我已閱讀並同意","accept "+NativeGuard.termsVersion(),NativeGuard.termsLines()));
        m.put(15,e(Items.RED_DYE,"不同意（關閉）","close"));
        open(p,"ChatGuard｜使用條款",m);
    }
    public static void admin(ServerPlayer p){
        if(!NativeGuard.isAdmin(p))return;
        Map<Integer,Entry> m=new LinkedHashMap<>();
        m.put(10,e(Items.PAPER,"待複核案件","queue"));m.put(11,e(Items.BOOK,"歷史案件","history"));
        m.put(13,e(Items.REDSTONE,"安全事件","incidents"));m.put(15,e(Items.CLOCK,"審查統計","stats"));m.put(16,e(Items.COMPASS,"返回玩家中心","home"));
        open(p,"ChatGuard｜管理中心",m);
    }
    private static void open(ServerPlayer p,String title,Map<Integer,Entry> entries){
        SimpleContainer inv=new SimpleContainer(27);
        for(var x:entries.entrySet()){
            Entry entry=x.getValue();ItemStack stack=new ItemStack(entry.item());
            stack.set(DataComponents.CUSTOM_NAME,Component.literal(entry.name()));
            if(!entry.lore().isEmpty())stack.set(DataComponents.LORE,new ItemLore(entry.lore().stream().map(Component::literal).map(c->(Component)c).toList()));
            inv.setItem(x.getKey(),stack);
        }
        p.openMenu(new SimpleMenuProvider((id,playerInv,owner)->new ChestMenu(MenuType.GENERIC_9x3,id,playerInv,inv,3){
            @Override public void clicked(int slot,int button,ContainerInput type,Player who){
                // Ignore all drag, hotbar, throw, creative-clone, shift and ordinary inventory moves.
                if(who!=p||!p.getUUID().equals(who.getUUID()))return;
                Entry entry=entries.get(slot);broadcastFullState();
                if(entry==null||type!=ContainerInput.PICKUP||button!=0)return;
                p.closeContainer();
                if(entry.action().equals("home"))home(p);
                else if(!entry.action().equals("close"))NativeGuard.command(p,entry.action());
            }
            @Override public ItemStack quickMoveStack(Player player,int index){return ItemStack.EMPTY;}
        },Component.literal(title)));
    }
}
