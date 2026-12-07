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
import tw.chatguard.core.SafetyEvidence;
import tw.chatguard.core.RecoveryQueue;
import tw.chatguard.core.RecoveryScope;
import tw.chatguard.core.SecurityViolation;
import tw.chatguard.core.Policy;
import org.bukkit.command.CommandSender;
import net.kyori.adventure.text.Component;

/** Conservative local guards. No lag measurement alone is sufficient for an automatic ban. */
final class SecurityGuard implements Listener {
    private record Key(UUID world,int x,int z) {String label(){return world+":"+x+","+z;}}
    private final ChatGuard g;private final boolean enforce;private final int commands,blocks,redstone,spawns,explosions,quarantineSeconds,capacity,spawnRadius;
    private final WindowLimiter<UUID> commandRate=new WindowLimiter<>(10000),guardCommandRate=new WindowLimiter<>(10000),blockRate=new WindowLimiter<>(10000);
    private final WindowLimiter<Key> redstoneRate,spawnRate;
    private final WindowLimiter<String> incidentRate=new WindowLimiter<>(8192);
    private final Map<Key,Long> quarantine=new HashMap<>();
    private final Set<Key> persistent=new HashSet<>(),queued=new HashSet<>();
    private final Set<UUID> banPending=new HashSet<>();
    private final SafetyEvidence<UUID> abuse=new SafetyEvidence<>(10000,30000,5000,3,20);
    private final SafetyEvidence<Key> chunkEvidence=new SafetyEvidence<>(4096,15000,0,3,3);
    private final boolean autoBan,autoChunk;
    private final int minMspt;
    private final Set<String> repairWorlds,protectedKeys;
    private final RecoveryQueue recovery;
    private final RecoveryScope scope;
    SecurityGuard(ChatGuard g)throws Exception{this.g=g;FileConfiguration c=g.getConfig();enforce=c.getBoolean("security.enforce",false);commands=Settings.range(c,"security.command-per-10s",30,5,1000);blocks=Settings.range(c,"security.block-actions-per-10s",120,20,2000);redstone=Settings.range(c,"security.redstone-per-chunk-per-second",600,100,100000);spawns=Settings.range(c,"security.spawn-per-chunk-per-second",100,10,10000);explosions=Settings.range(c,"security.explosion-block-limit",300,20,100000);quarantineSeconds=Settings.range(c,"security.quarantine-seconds",120,10,600);capacity=Settings.range(c,"security.max-tracked-chunks",4096,128,32768);spawnRadius=Settings.range(c,"security.spawn-radius-chunks",4,0,32);redstoneRate=new WindowLimiter<>(capacity);spawnRate=new WindowLimiter<>(capacity);
        autoBan=c.getBoolean("security.auto-ban-confirmed-abuse",false);
        autoChunk=c.getBoolean("security.recovery.auto-queue-corroborated",false);
        minMspt=Settings.range(c,"security.recovery.min-mspt",75,55,10000);
        repairWorlds=Set.copyOf(c.getStringList("security.recovery.worlds"));
        protectedKeys=Set.copyOf(c.getStringList("security.recovery.protected-chunks"));
        scope=new RecoveryScope(c.getStringList("security.recovery.allow-rectangles"),c.getStringList("security.recovery.protect-rectangles"));
        String queue=c.getString("security.recovery.queue","");
        recovery=queue.isBlank()?null:new RecoveryQueue(queue);
        if(recovery!=null)for(var p:recovery.pending())persistent.add(new Key(p.identity(),p.x(),p.z()));
        g.getServer().getScheduler().runTaskTimer(g,()->quarantine.entrySet().removeIf(e->e.getValue()<=System.currentTimeMillis()),20,20);}
    private Key key(Location l){return new Key(l.getWorld().getUID(),l.getBlockX()>>4,l.getBlockZ()>>4);}
    private Key key(Block b){return new Key(b.getWorld().getUID(),b.getX()>>4,b.getZ()>>4);}
    private boolean protectedChunk(Key k){World w=Bukkit.getWorld(k.world);if(w==null||protectedKeys.contains(k.label()))return true;Location spawn=w.getSpawnLocation();return Math.abs((spawn.getBlockX()>>4)-k.x)<=spawnRadius&&Math.abs((spawn.getBlockZ()>>4)-k.z)<=spawnRadius;}
    private boolean quarantined(Key k){return persistent.contains(k)||(enforce&&quarantine.getOrDefault(k,0L)>System.currentTimeMillis());}
    private boolean isolated(Location l){return l!=null&&l.getWorld()!=null&&quarantined(key(l));}
    private void event(String type,String subject,Key k,String detail){String loc=k==null?"":k.label();long now=System.currentTimeMillis();if(incidentRate.hit(type+":"+subject+":"+loc,now,30000,1)!=WindowLimiter.Result.ALLOW)return;String action=enforce?"ENFORCE":"OBSERVE";g.work(()->g.store.incident(type,subject,loc,action+" | "+detail,now));g.notifyAdmins("安全事件："+type+" "+loc+"（非惡意認定）");}
    private void isolate(Key k,String type,String detail){if(enforce&&!protectedChunk(k)&&quarantine.size()<capacity)quarantine.put(k,System.currentTimeMillis()+quarantineSeconds*1000L);event(type,"",k,detail+(quarantined(k)?"；暫時隔離事件":"；未隔離"));}
    void pulse()throws Exception{if(recovery!=null)recovery.heartbeat();}
    private void directAbuse(Player p,String type){
        if(!enforce||p.hasPermission("chatguard.security.exempt"))return;
        UUID id=p.getUniqueId();
        var result=abuse.hit(id,type,System.currentTimeMillis(),autoBan);
        if(result==SafetyEvidence.Result.FIRST)p.sendMessage(Component.text("[ChatGuard] 伺服器安全限流已啟動；持續跨類別濫用可能造成封鎖。"));
        if(result==SafetyEvidence.Result.READY&&banPending.size()<1024&&banPending.add(id)){
            String location=key(p.getLocation()).label();
            if(!g.work(()->{try{
                if(g.store.verifiedBan(id.toString(),"paper-local-policy",UUID.randomUUID().toString(),location,"Repeated directly denied command and block actions after warning; automated abuse rule, not inferred malicious intent",System.currentTimeMillis()))
                    g.main(()->{Player live=Bukkit.getPlayer(id);if(live!=null)live.kick(Component.text("ChatGuard：持續濫用安全限制，已封鎖。"));});
            }finally{g.main(()->banPending.remove(id));}})){banPending.remove(id);abuse.clear(id);}
        }
    }
    private void chunkSignal(Key k,String type,String detail){
        if(enforce&&!protectedChunk(k)){
            if(quarantine.size()<capacity||quarantine.containsKey(k))quarantine.put(k,System.currentTimeMillis()+quarantineSeconds*1000L);
            var result=chunkEvidence.hit(k,type,System.currentTimeMillis(),autoChunk&&Bukkit.getAverageTickTime()>=minMspt);
            if(result==SafetyEvidence.Result.READY)queue(k,"CORROBORATED","Repeated independent chunk rate limits with elevated server tick time; "+detail);
        }
        event(type,"",k,detail+(quarantined(k)?"；已隔離":"；未隔離"));
    }
    private void queue(Key k,String kind,String detail){
        World w=Bukkit.getWorld(k.world);
        if(!enforce||recovery==null||w==null||protectedChunk(k)||!repairWorlds.contains(w.getName())||!scope.allows(w.getName(),k.x,k.z)||queued.size()>=128||persistent.contains(k)||!queued.add(k))return;
        String name=w.getName();
        if(quarantine.size()<capacity||quarantine.containsKey(k))quarantine.put(k,System.currentTimeMillis()+quarantineSeconds*1000L);
        // Evacuate existing players without deleting or forcibly unloading their data.
        for(Player p:w.getPlayers())if(key(p.getLocation()).equals(k))p.kick(Component.text("ChatGuard：區塊安全隔離，請稍後再登入。"));
        if(!g.work(()->{try{
            long incident=g.store.incident("CHUNK_REPAIR_REQUEST","",k.label(),kind+" | "+detail,System.currentTimeMillis());
            var job=recovery.enqueue(name,k.world,k.x,k.z,kind,"incident="+incident+" "+detail);
            g.main(()->{persistent.add(k);g.notifyAdmins("離線區塊修復已排入："+job.id());});
        }finally{g.main(()->queued.remove(k));}})){queued.remove(k);chunkEvidence.clear(k);}
    }
    boolean trustedCommand(CommandSender sender,String[] args){
        if(sender!=Bukkit.getConsoleSender()){sender.sendMessage("Local console only.");return true;}
        try{
            if(args.length>=5&&(args[0].equals("confirm-item")||args[0].equals("confirm-lag-machine"))){
                SecurityViolation type=args[0].equals("confirm-item")?SecurityViolation.ILLEGAL_ITEM_CREATION:SecurityViolation.LAG_MACHINE_CREATION;
                String player=UUID.fromString(args[1]).toString(),source=args[2],eventId=UUID.fromString(args[3]).toString();
                String detail=String.join(" ",Arrays.copyOfRange(args,4,args.length));
                if(!g.work(()->{var result=g.store.verifiedTimedBan(player,source,eventId,type,"",detail,System.currentTimeMillis());
                    g.main(()->{sender.sendMessage(result.fresh()?"Confirmed timed security event; active expiry="+result.until():"Duplicate security event ignored.");
                        Player p=Bukkit.getPlayer(UUID.fromString(player));if(result.fresh()&&p!=null)p.kick(Component.text("ChatGuard：確認安全違規，已累加封禁。"));});}))sender.sendMessage("Security queue busy; no confirmed ban.");
                return true;
            }
            if(args.length>=5&&args[0].equals("confirm")){
                if(!enforce)throw new IllegalStateException("security.enforce must be true");
                String player=UUID.fromString(args[1]).toString(),source=args[2],eventId=UUID.fromString(args[3]).toString();
                String detail=String.join(" ",Arrays.copyOfRange(args,4,args.length));
                g.work(()->{boolean fresh=g.store.verifiedBan(player,source,eventId,"",detail,System.currentTimeMillis());
                    g.main(()->{sender.sendMessage(fresh?"Confirmed security event persisted.":"Duplicate security event ignored.");Player p=Bukkit.getPlayer(UUID.fromString(player));if(fresh&&p!=null)p.kick(Component.text("ChatGuard：確認安全事件，已封鎖。"));});});
                return true;
            }
            if(args.length>=5&&args[0].equals("chunk")){
                World w=Bukkit.getWorld(args[1]);if(w==null)throw new IllegalArgumentException("unknown world");
                Key k=new Key(w.getUID(),Integer.parseInt(args[2]),Integer.parseInt(args[3]));
                if(!enforce||recovery==null||protectedChunk(k)||!repairWorlds.contains(w.getName())||!scope.allows(w.getName(),k.x,k.z))throw new IllegalStateException("recovery is disabled or target is protected");
                queue(k,"CONFIRMED",String.join(" ",Arrays.copyOfRange(args,4,args.length)));return true;
            }
        }catch(RuntimeException ex){sender.sendMessage("ChatGuard: "+ex.getMessage());return true;}
        sender.sendMessage("cgsecurity confirm|confirm-item|confirm-lag-machine UUID SOURCE EVENT_UUID EVIDENCE | cgsecurity chunk WORLD X Z EVIDENCE");
        return true;
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void preLogin(AsyncPlayerPreLoginEvent e){try{long until=g.store.banUntil(e.getUniqueId().toString(),System.currentTimeMillis());if(until>0)e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED,until==Long.MAX_VALUE?"ChatGuard：安全封鎖中，請向管理員申訴。":"ChatGuard：安全封禁至 "+java.time.Instant.ofEpochMilli(until).atZone(Policy.ZONE));}catch(Exception ex){e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,"ChatGuard：無法驗證登入安全狀態，請稍後再試。");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void command(PlayerCommandPreprocessEvent e){Player p=e.getPlayer();String root=e.getMessage().split(" ",2)[0].toLowerCase(Locale.ROOT);if(root.equals("/cg")||root.equals("/chatguard")||root.equals("/aichatguard:chatguard")||root.equals("/aichatguard:cg")){if(guardCommandRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,12)!=WindowLimiter.Result.ALLOW)e.setCancelled(true);return;}WindowLimiter.Result r=commandRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,commands);if(r!=WindowLimiter.Result.ALLOW){if(enforce){e.setCancelled(true);if(r==WindowLimiter.Result.LIMIT)directAbuse(p,"COMMAND_RATE");}event("COMMAND_RATE",r==WindowLimiter.Result.LIMIT?p.getUniqueId().toString():"",key(p.getLocation()),r.name()+"；未保存指令內容");}}
    private boolean block(Player p,Block b){Key k=key(b);if(quarantined(k))return true;WindowLimiter.Result r=blockRate.hit(p.getUniqueId(),System.currentTimeMillis(),10000,blocks);if(r!=WindowLimiter.Result.ALLOW){if(r==WindowLimiter.Result.LIMIT)directAbuse(p,"BLOCK_ACTION_RATE");event("BLOCK_ACTION_RATE",r==WindowLimiter.Result.LIMIT?p.getUniqueId().toString():"",k,r.name()+"；非惡意證明");return enforce;}return false;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void place(BlockPlaceEvent e){if(block(e.getPlayer(),e.getBlockPlaced()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breakBlock(BlockBreakEvent e){if(block(e.getPlayer(),e.getBlock()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST) public void redstone(BlockRedstoneEvent e){Key k=key(e.getBlock());if(quarantined(k))e.setNewCurrent(e.getOldCurrent());WindowLimiter.Result r=redstoneRate.hit(k,System.currentTimeMillis(),1000,redstone);if(r!=WindowLimiter.Result.ALLOW){if(enforce)e.setNewCurrent(e.getOldCurrent());if(r==WindowLimiter.Result.LIMIT)chunkSignal(k,"REDSTONE_RATE","紅石事件超過閾值");else event("SECURITY_CAPACITY","",null,"紅石追蹤容量已滿");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void spawn(EntitySpawnEvent e){Key k=key(e.getLocation());if(quarantined(k))e.setCancelled(true);WindowLimiter.Result r=spawnRate.hit(k,System.currentTimeMillis(),1000,spawns);if(r!=WindowLimiter.Result.ALLOW){if(enforce)e.setCancelled(true);if(r==WindowLimiter.Result.LIMIT)chunkSignal(k,"ENTITY_SPAWN_RATE","實體生成事件超過閾值");else event("SECURITY_CAPACITY","",null,"實體追蹤容量已滿");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explode(EntityExplodeEvent e){Key k=key(e.getLocation());if(quarantined(k)||e.blockList().size()>explosions){if(enforce||persistent.contains(k))e.setCancelled(true);if(e.blockList().size()>explosions)chunkSignal(k,"EXPLOSION_RATE","受影響方塊數："+e.blockList().size());else event("EXPLOSION","",k,"隔離區塊");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void explodeBlock(BlockExplodeEvent e){Key k=key(e.getBlock());if(quarantined(k)||e.blockList().size()>explosions){if(enforce||persistent.contains(k))e.setCancelled(true);if(e.blockList().size()>explosions)chunkSignal(k,"EXPLOSION_RATE","受影響方塊數："+e.blockList().size());else event("EXPLOSION","",k,"隔離區塊");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){if(quarantined(key(e.getBlock()))||e.getBlocks().stream().anyMatch(b->quarantined(key(b))||quarantined(key(b.getRelative(e.getDirection())))))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void pistonBack(BlockPistonRetractEvent e){if(quarantined(key(e.getBlock()))||e.getBlocks().stream().anyMatch(b->quarantined(key(b))||quarantined(key(b.getRelative(e.getDirection().getOppositeFace())))))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void transfer(InventoryMoveItemEvent e){if(isolated(e.getSource().getLocation())||isolated(e.getDestination().getLocation()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void interact(PlayerInteractEvent e){if(e.getClickedBlock()!=null&&quarantined(key(e.getClickedBlock())))e.setCancelled(true);}
    private void move(PlayerMoveEvent e){if(e.getTo()==null)return;Key from=key(e.getFrom()),to=key(e.getTo());if(!from.equals(to)&&quarantined(to))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void moveEvent(PlayerMoveEvent e){move(e);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e){move(e);}
}
