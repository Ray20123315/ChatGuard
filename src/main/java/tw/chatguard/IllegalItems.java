package tw.chatguard;

import org.bukkit.*;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.*;
import java.time.Instant;
import java.util.*;
import net.kyori.adventure.text.Component;
import tw.chatguard.core.*;

/** Restricted-world item rules. Possession is never evidence of authorship. */
final class IllegalItems implements Listener {
    private final ChatGuard g;
    private final boolean enabled,autoBan;
    private final Set<String> worlds;
    private final IllegalItemPolicy policy;
    private final Set<UUID> pending=new HashSet<>();
    private final Map<UUID,Long> removedRecently=new HashMap<>();
    private final WindowLimiter<String> auditRate=new WindowLimiter<>(8192);
    private int cursor;
    IllegalItems(ChatGuard g){
        this.g=g;var c=g.getConfig();
        enabled=c.getBoolean("items.enabled",false);autoBan=c.getBoolean("items.auto-ban-creation",true);
        worlds=Set.copyOf(c.getStringList("items.worlds"));
        if(enabled&&worlds.isEmpty())throw new IllegalArgumentException("items.worlds must explicitly name survival worlds");
        policy=new IllegalItemPolicy(c.contains("items.forbidden-ids")?c.getStringList("items.forbidden-ids"):IllegalItemPolicy.DEFAULT_FORBIDDEN,
            c.getStringList("items.exempt-ids"),c.getBoolean("items.check-stack-size",true),c.getBoolean("items.check-enchantment-level",true));
        if(enabled)Bukkit.getScheduler().runTaskTimer(g,this::sweep,20L,5L);
    }
    private boolean applies(World w){return enabled&&w!=null&&worlds.contains(w.getName());}
    private String invalid(ItemStack s){
        if(s==null||s.getType().isAir())return null;
        List<IllegalItemPolicy.Enchant> list=new ArrayList<>();
        for(var e:s.getEnchantments().entrySet())list.add(enchant(e));
        if(s.getItemMeta() instanceof EnchantmentStorageMeta m)for(var e:m.getStoredEnchants().entrySet())list.add(enchant(e));
        return policy.violation(s.getType().getKey().toString(),s.getAmount(),s.getMaxStackSize(),list);
    }
    private static IllegalItemPolicy.Enchant enchant(Map.Entry<Enchantment,Integer> e){
        return new IllegalItemPolicy.Enchant(e.getKey().getKey().toString(),e.getValue(),e.getKey().getMaxLevel());
    }
    private void record(World w,Player holder,String detail){
        long now=System.currentTimeMillis();String who=holder==null?"":holder.getUniqueId().toString();
        if(auditRate.hit(w.getName()+":"+who+":"+detail,now,30000,1)!=WindowLimiter.Result.ALLOW)return;
        String evidence="Removed/blocked illegal stack; holder="+who+" (not creator attribution); "+detail;
        if(!g.work(()->g.store.incident("ILLEGAL_ITEM_REMOVED","",w.getName(),evidence,now)))g.getLogger().warning("Illegal item audit queue unavailable");
    }
    private void mark(Player p){removedRecently.put(p.getUniqueId(),System.currentTimeMillis()+5000);}
    private void clean(Inventory inv,World w,Player holder){
        for(int i=0;i<inv.getSize();i++){String why=invalid(inv.getItem(i));if(why==null)continue;
            inv.setItem(i,null);if(holder!=null)mark(holder);record(w,holder,why);}
    }
    private static boolean physical(Inventory inv){return inv instanceof PlayerInventory||inv.getType()==InventoryType.ENDER_CHEST||inv.getHolder() instanceof Container||inv.getHolder() instanceof DoubleChest;}
    private void scan(Player p){
        if(!applies(p.getWorld()))return;
        clean(p.getInventory(),p.getWorld(),p);clean(p.getEnderChest(),p.getWorld(),p);
        Inventory top=p.getOpenInventory().getTopInventory();
        if(physical(top)&&top!=p.getInventory()&&top!=p.getEnderChest())clean(top,p.getWorld(),p);
        if(physical(top)||p.getOpenInventory().getType()==InventoryType.CRAFTING||p.getOpenInventory().getType()==InventoryType.CREATIVE){
            String why=invalid(p.getItemOnCursor());if(why!=null){p.setItemOnCursor(new ItemStack(Material.AIR));mark(p);record(p.getWorld(),p,why);}
        }
    }
    private void sweep(){
        long now=System.currentTimeMillis();removedRecently.entrySet().removeIf(e->e.getValue()<=now);
        List<? extends Player> players=List.copyOf(Bukkit.getOnlinePlayers());
        if(players.isEmpty()){cursor=0;return;}
        for(int n=0;n<Math.min(8,players.size());n++)scan(players.get(Math.floorMod(cursor++,players.size())));
    }
    private boolean held(Player p,ItemStack s){
        for(ItemStack i:p.getInventory().getContents())if(i!=null&&i.isSimilar(s))return true;
        for(ItemStack i:p.getEnderChest().getContents())if(i!=null&&i.isSimilar(s))return true;
        ItemStack c=p.getItemOnCursor();return c!=null&&c.isSimilar(s);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void creative(InventoryCreativeEvent e){
        if(!(e.getWhoClicked() instanceof Player p)||!applies(p.getWorld()))return;
        ItemStack incoming=e.getCursor();String why=invalid(incoming);if(why==null)return;
        boolean old=held(p,incoming),recent=removedRecently.getOrDefault(p.getUniqueId(),0L)>System.currentTimeMillis();
        e.setCancelled(true);record(p.getWorld(),p,why);
        Bukkit.getScheduler().runTask(g,()->{if(p.isOnline())scan(p);});
        if(!IllegalItemPolicy.shouldSanction(true,autoBan,p.hasPermission("chatguard.items.exempt"),p.getGameMode()==GameMode.CREATIVE,old,recent))return;
        UUID id=p.getUniqueId();if(pending.size()>=1024||!pending.add(id))return;
        String world=p.getWorld().getName(),event=UUID.randomUUID().toString();
        String source=g.network==null?"paper-item":g.network.node();
        boolean queued=g.work(()->{
            Store.TimedBan result=null;
            try{result=g.store.verifiedTimedBan(id.toString(),source,event,SecurityViolation.ILLEGAL_ITEM_CREATION,world,"Novel illegal stack submitted by creative inventory action; "+why,System.currentTimeMillis());}
            finally{Store.TimedBan done=result;g.main(()->{
                pending.remove(id);Player live=Bukkit.getPlayer(id);
                if(done==null)g.getLogger().warning("Illegal item sanction persistence failed; no completed ban claimed");
                if(live!=null)live.kick(Component.text(done==null?"ChatGuard：非法物品提交已阻擋，安全紀錄暫時無法保存。":done.until()==Long.MAX_VALUE?"ChatGuard：安全封鎖中。":"ChatGuard：非法物品製造，封禁至 "+Instant.ofEpochMilli(done.until()).atZone(Policy.ZONE)));
            });}
        });
        if(!queued){pending.remove(id);Bukkit.getScheduler().runTask(g,()->{if(p.isOnline())p.kick(Component.text("ChatGuard：非法物品提交已阻擋，安全系統忙碌。"));});}
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void join(PlayerJoinEvent e){scan(e.getPlayer());}
    @EventHandler(priority=EventPriority.HIGHEST) public void world(PlayerChangedWorldEvent e){scan(e.getPlayer());}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void open(InventoryOpenEvent e){if(e.getPlayer() instanceof Player p&&applies(p.getWorld())&&physical(e.getInventory()))clean(e.getInventory(),p.getWorld(),p);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void click(InventoryClickEvent e){
        if(e instanceof InventoryCreativeEvent||!(e.getWhoClicked() instanceof Player p)||!applies(p.getWorld()))return;
        Inventory inv=e.getClickedInventory();
        if(inv==null||!physical(inv))return;
        if(invalid(e.getCurrentItem())!=null||invalid(e.getCursor())!=null){e.setCancelled(true);Bukkit.getScheduler().runTask(g,()->{if(p.isOnline())scan(p);});}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void spawn(ItemSpawnEvent e){World w=e.getLocation().getWorld();if(!applies(w))return;String why=invalid(e.getEntity().getItemStack());if(why!=null){e.setCancelled(true);record(w,null,why);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void pickup(EntityPickupItemEvent e){World w=e.getEntity().getWorld();if(!applies(w))return;String why=invalid(e.getItem().getItemStack());if(why!=null){e.setCancelled(true);e.getItem().remove();record(w,null,why);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void hopper(InventoryPickupItemEvent e){World w=e.getItem().getWorld();if(!applies(w))return;String why=invalid(e.getItem().getItemStack());if(why!=null){e.setCancelled(true);e.getItem().remove();record(w,null,why);}}
}
