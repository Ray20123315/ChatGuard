package tw.chatguard;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.configuration.file.FileConfiguration;
import java.util.*;
import tw.chatguard.core.WindowLimiter;

/** Conservative local guards. No lag measurement alone is sufficient for an automatic ban. */
final class SecurityGuard implements Listener {
    private record Key(UUID world,int x,int z) {String label(){return world+":"+x+","+z;}}
    private final ChatGuard g;private final boolean enforce;private final int commands,blocks,redstone,spawns,explosions,quarantineSeconds,capacity,spawnRadius;
    private final WindowLimiter<UUID> commandRate=new WindowLimiter<>(10000),guardCommandRate=new WindowLimiter<>(10000),blockRate=new WindowLimiter<>(10000);
    private final WindowLimiter<Key> redstoneRate,spawnRate;
    private final WindowLimiter<String> incidentRate=new WindowLimiter<>(8192);
    private final Map<Key,Long> quarantine=new HashMap<>();
    SecurityGuard(ChatGuard g){this.g=g;FileConfiguration c=g.getConfig();enforce=c.getBoolean("security.enforce",false);commands=Settings.range(c,"security.command-per-10s",30,5,1000);blocks=Settings.range(c,"security.block-actions-per-10s",120,20,2000);redstone=Settings.range(c,"security.redstone-per-chunk-per-second",600,100,100000);spawns=Settings.range(c,"security.spawn-per-chunk-per-second",100,10,10000);explosions=Settings.range(c,"security.explosion-block-limit",300,20,100000);quarantineSeconds=Settings.range(c,"security.quarantine-seconds",120,10,600);capacity=Settings.range(c,"security.max-tracked-chunks",4096,128,32768);spawnRadius=Settings.range(c,"security.spawn-radius-chunks",4,0,32);redstoneRate=new WindowLimiter<>(capacity);spawnRate=new WindowLimiter<>(capacity);g.getServer().getScheduler().runTaskTimer(g,()->quarantine.entrySet().removeIf(e->e.getValue()<=System.currentTimeMillis()),20,20);}
    private Key key(Location l){return new Key(l.getWorld().getUID(),l.getBlockX()>>4,l.getBlockZ()>>4);}
    private Key key(Block b){return new Key(b.getWorld().getUID(),b.getX()>>4,b.getZ()>>4);}
    private boolean protectedChunk(Key k){World w=Bukkit.getWorld(k.world);if(w==null)return true;Location spawn=w.getSpawnLocation();return Math.abs((spawn.getBlockX()>>4)-k.x)<=spawnRadius&&Math.abs((spawn.getBlockZ()>>4)-k.z)<=spawnRadius;}
    private boolean quarantined(Key k){return enforce&&quarantine.getOrDefault(k,0L)>System.currentTimeMillis();}
    private boolean isolated(Location l){return l!=null&&l.getWorld()!=null&&quarantined(key(l));}
    private void event(String type,String subject,Key k,String detail){String loc=k==null?"":k.label();long now=System.currentTimeMillis();if(incidentRate.hit(type+":"+subject+":"+loc,now,30000,1)!=WindowLimiter.Result.ALLOW)return;String action=enforce?"ENFORCE":"OBSERVE";g.work(()->g.store.incident(type,subject,loc,action+" | "+detail,now));g.notifyAdmins("安全事件："+type+" "+loc+"（非惡意認定）");}
    private void isolate(Key k,String type,String detail){if(enforce&&!protectedChunk(k)&&quarantine.size()<capacity)quarantine.put(k,System.currentTimeMillis()+quarantineSeconds*1000L);event(type,"",k,detail+(quarantined(k)?"；暫時隔離事件":"；未隔離"));}
    @EventHandler(priority=EventPriority.HIGHEST) public void preLogin(AsyncPlayerPreLoginEvent e){try{if(g.store.banned(e.getUniqueId().toString()))e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED,"ChatGuard：因確認的伺服器安全事件而封鎖，請向管理員申訴。");}catch(Exception ex){e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,"ChatGuard：無法驗證登入安全狀態，請稍後再試。");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void command(PlayerCommandPreprocessEvent e){Player p=e.getPlayer();String root=e.getMessage().split(" ",2)[0].toLowerCase(Locale.ROOT);if(root.equals("/cg")||root.equals("/chatguard")||root.equals("/aichatguard:chatguard")||root.equals("/aichatguard:cg")){if(guardCommandRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,12)!=WindowLimiter.Result.ALLOW)e.setCancelled(true);return;}WindowLimiter.Result r=commandRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,commands);if(r!=WindowLimiter.Result.ALLOW){if(enforce)e.setCancelled(true);event("COMMAND_RATE",r==WindowLimiter.Result.LIMIT?p.getUniqueId().toString():"",key(p.getLocation()),r.name()+"；未保存指令內容");}}
    private boolean block(Player p,Block b){Key k=key(b);if(quarantined(k))return true;WindowLimiter.Result r=blockRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,blocks);if(r!=WindowLimiter.Result.ALLOW){event("BLOCK_ACTION_RATE",r==WindowLimiter.Result.LIMIT?p.getUniqueId().toString():"",k,r.name()+"；非惡意證明");return enforce;}return false;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void place(BlockPlaceEvent e){if(block(e.getPlayer(),e.getBlockPlaced()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breakBlock(BlockBreakEvent e){if(block(e.getPlayer(),e.getBlock()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST) public void redstone(BlockRedstoneEvent e){Key k=key(e.getBlock());if(quarantined(k)){e.setNewCurrent(e.getOldCurrent());return;}WindowLimiter.Result r=redstoneRate.hit(k,System.currentTimeMillis(),1000,redstone);if(r!=WindowLimiter.Result.ALLOW){if(enforce)e.setNewCurrent(e.getOldCurrent());if(r==WindowLimiter.Result.LIMIT)isolate(k,"REDSTONE_RATE","紅石事件超過閾值");else event("SECURITY_CAPACITY","",null,"紅石追蹤容量已滿");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void spawn(EntitySpawnEvent e){Key k=key(e.getLocation());if(quarantined(k)){e.setCancelled(true);return;}WindowLimiter.Result r=spawnRate.hit(k,System.currentTimeMillis(),1000,spawns);if(r!=WindowLimiter.Result.ALLOW){if(enforce)e.setCancelled(true);if(r==WindowLimiter.Result.LIMIT)isolate(k,"ENTITY_SPAWN_RATE","實體生成事件超過閾值");else event("SECURITY_CAPACITY","",null,"實體追蹤容量已滿");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explode(EntityExplodeEvent e){Key k=key(e.getLocation());if(quarantined(k)||e.blockList().size()>explosions){if(enforce)e.setCancelled(true);event("EXPLOSION","",k,"受影響方塊數："+e.blockList().size());}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explodeBlock(BlockExplodeEvent e){Key k=key(e.getBlock());if(quarantined(k)||e.blockList().size()>explosions){if(enforce)e.setCancelled(true);event("EXPLOSION","",k,"受影響方塊數："+e.blockList().size());}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){if(quarantined(key(e.getBlock()))||e.getBlocks().stream().anyMatch(b->quarantined(key(b))||quarantined(key(b.getRelative(e.getDirection())))))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void pistonBack(BlockPistonRetractEvent e){if(quarantined(key(e.getBlock()))||e.getBlocks().stream().anyMatch(b->quarantined(key(b))||quarantined(key(b.getRelative(e.getDirection().getOppositeFace())))))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void transfer(InventoryMoveItemEvent e){if(isolated(e.getSource().getLocation())||isolated(e.getDestination().getLocation()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void interact(PlayerInteractEvent e){if(e.getClickedBlock()!=null&&quarantined(key(e.getClickedBlock())))e.setCancelled(true);}
    private void move(PlayerMoveEvent e){if(e.getTo()==null)return;Key from=key(e.getFrom()),to=key(e.getTo());if(!from.equals(to)&&quarantined(to))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void moveEvent(PlayerMoveEvent e){move(e);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e){move(e);}
}
