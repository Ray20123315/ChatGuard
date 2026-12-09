package tw.chatguard;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicLong;
import tw.chatguard.core.*;
import static tw.chatguard.core.Policy.*;

public final class ChatGuard extends JavaPlugin implements Listener {
    Store store; NetworkSession network; Settings settings; AiClient ai; Menus menus; SecurityGuard security; WebPanel web;
    private WebAppealSessions webAppeals;
    private ThreadPoolExecutor jobs;
    private Semaphore requests;
    private final Set<UUID> inFlight=ConcurrentHashMap.newKeySet();
    private final Map<AsyncChatEvent,Store.Message> accepted=Collections.synchronizedMap(new WeakHashMap<>());
    private final WindowLimiter<UUID> chatRate=new WindowLimiter<>(10000);
    private final WindowLimiter<UUID> noticeRate=new WindowLimiter<>(10000);
    final AtomicLong latestLatencyMs=new AtomicLong();
    String prompt,reviewPrompt,policyId;
    private volatile boolean running;
    @Override public void onEnable(){
        try{
            saveDefaultConfig();saveIfAbsent("moderation.txt");saveIfAbsent("review.txt");settings=new Settings(getConfig());
            prompt=Files.readString(getDataFolder().toPath().resolve("moderation.txt"));reviewPrompt=Files.readString(getDataFolder().toPath().resolve("review.txt"));
            if(prompt.isBlank()||reviewPrompt.isBlank()||prompt.length()>16000||reviewPrompt.length()>16000)throw new IllegalArgumentException("invalid prompt length");
            policyId=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((prompt+"\n---\n"+reviewPrompt+"\n"+settings.primary.model()+"\n"+settings.review.model()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            Files.createDirectories(getDataFolder().toPath().resolve("data/policies"));
            var snapshot=getDataFolder().toPath().resolve("data/policies/"+policyId+".txt");
            if(!Files.exists(snapshot))Files.writeString(snapshot,"primary="+settings.primary.model()+"\nreview="+settings.review.model()+"\n--- PRIMARY ---\n"+prompt+"\n--- REVIEW ---\n"+reviewPrompt,java.nio.file.StandardOpenOption.CREATE_NEW);
            Class.forName("org.sqlite.JDBC");
            String shared=getConfig().getString("network.shared-db","");
            store=new Store(NetworkSession.database(getDataFolder().toPath().resolve("data/moderation.db"),shared));
            if(!shared.isBlank())network=new NetworkSession(store,getConfig().getString("network.server-id",""),
                NetworkSession.fingerprint(settings.mode,settings.termsVersion,settings.terms,settings.points,settings.thresholds,settings.dailyCap,settings.chatDays,settings.caseDays,settings.securityDays,prompt,reviewPrompt));
            jobs=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256),r->{Thread t=new Thread(r,"AIChatGuard-storage");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
            requests=new Semaphore(settings.concurrency,true);ai=new AiClient(store,settings.dailyCap);menus=new Menus(this);security=new SecurityGuard(this);
            running=true;Bukkit.getPluginManager().registerEvents(this,this);Bukkit.getPluginManager().registerEvents(menus,this);Bukkit.getPluginManager().registerEvents(security,this);Bukkit.getPluginManager().registerEvents(new IllegalItems(this),this);
            Objects.requireNonNull(getCommand("cgsecurity")).setExecutor((sender,cmd,label,args)->security.trustedCommand(sender,args));
            Objects.requireNonNull(getCommand("chatguard")).setExecutor(menus);Objects.requireNonNull(getCommand("chatguard")).setTabCompleter(menus);
            Bukkit.getScheduler().runTaskTimer(this,()->work(()->store.cleanup(System.currentTimeMillis(),settings.chatDays,settings.caseDays,settings.securityDays)),20L,20L*60*30);
            Bukkit.getScheduler().runTaskTimer(this,()->work(()->{
                if(network!=null)network.pulse();
                security.pulse();
                Set<UUID> banned=store.bannedPlayers();
                main(()->{for(Player p:Bukkit.getOnlinePlayers())if(banned.contains(p.getUniqueId()))p.kick(Component.text("ChatGuard：安全封鎖中"));});
            }),20L,40L);
            if(getConfig().getBoolean("web.enabled")) startWebPanel(shared);
            getLogger().info("Started in "+settings.mode+"; primary configured="+settings.primary.configured()+", review configured="+settings.review.configured()+". World repair is offline and requires a separately authorized recovery supervisor.");
        }catch(Exception e){getLogger().severe("Startup failed: "+e.getClass().getSimpleName()+": check configuration/dependencies; plugin disabled.");Bukkit.getPluginManager().disablePlugin(this);}
    }
    private void saveIfAbsent(String name){if(!getDataFolder().toPath().resolve(name).toFile().exists())saveResource(name,false);}
    private void startWebPanel(String sharedDb) {
        int port=Settings.range(getConfig(),"web.port",8765,1024,65535);
        String tokenEnv=getConfig().getString("web.token-env","AI_CHATGUARD_WEB_TOKEN");
        boolean optIn=getConfig().getBoolean("web.appeals-enabled",false);
        if(optIn && Bukkit.getOnlineMode() && sharedDb.isBlank())
            webAppeals=new WebAppealSessions(this::webReviewerAllowed);
        else if(optIn)
            getLogger().warning("Web appeals unavailable: use a standalone online-mode server with a local database.");
        try {
            web=webAppeals==null
                ?new WebPanel(store,port,tokenEnv,getLogger()::info)
                :new WebPanel(store,port,tokenEnv,getLogger()::info,webAppeals,settings.points,settings.mode);
            web.start();
        } catch(Exception ex){
            if(web!=null)web.close(); web=null;
            if(webAppeals!=null)webAppeals.clear(); webAppeals=null;
            getLogger().warning("Optional Web dashboard unavailable; check local port and token.");
        }
    }
    private boolean webReviewerAllowed(UUID id) {
        if(!running)return false;
        Callable<Boolean> allowed=()->{
            Player p=Bukkit.getPlayer(id);
            return running&&p!=null&&p.isOnline()&&p.hasPermission("chatguard.admin");
        };
        if(Bukkit.isPrimaryThread())try{return allowed.call();}catch(Exception ignored){return false;}
        Future<Boolean> check=null;
        try{
            check=Bukkit.getScheduler().callSyncMethod(this,allowed);
            return Boolean.TRUE.equals(check.get(1,TimeUnit.SECONDS));
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();return false;
        }catch(Exception unavailable){return false;}
        finally{if(check!=null&&!check.isDone())check.cancel(false);}
    }
    boolean webAppealsEnabled(){return running&&web!=null&&webAppeals!=null;}
    void issueWebAppeal(Player player,boolean reviewer){
        if(!webAppealsEnabled()){
            tell(player,"網頁申訴未啟用；仍可用 /cg appeal 查詢或提出申訴。",NamedTextColor.YELLOW);return;
        }
        if(reviewer&&!player.hasPermission("chatguard.admin")){
            tell(player,"你沒有網頁裁決權限。",NamedTextColor.RED);return;
        }
        String grant;
        try{grant=webAppeals.issue(player.getUniqueId(),reviewer);}
        catch(IllegalArgumentException|IllegalStateException unavailable){grant=null;}
        if(grant==null||grant.isBlank()){
            tell(player,"目前無法產生登入碼，請稍後再試。",NamedTextColor.YELLOW);return;
        }
        tell(player,"在 SentryBridge 私有面板貼上登入碼。約 10 分鐘有效；登出遊戲即失效。請勿轉傳。",NamedTextColor.AQUA);
        player.sendMessage(Component.text("[點我複製"+(reviewer?"裁決":"申訴")+"登入碼]",NamedTextColor.GREEN)
            .clickEvent(ClickEvent.copyToClipboard(grant)));
    }
    @Override public void onDisable(){running=false;if(webAppeals!=null)webAppeals.clear();if(web!=null)web.close();if(jobs!=null){jobs.shutdownNow();try{jobs.awaitTermination(2,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}if(network!=null)try{network.close();}catch(Exception ignored){}if(store!=null)try{store.close();}catch(Exception ignored){}accepted.clear();inFlight.clear();}
    interface Job {void run()throws Exception;}
    interface Query<T>{T get()throws Exception;}
    void main(Runnable r){if(!running)return;try{if(Bukkit.isPrimaryThread())r.run();else Bukkit.getScheduler().runTask(this,()->{if(running)r.run();});}catch(IllegalStateException ignored){}}
    boolean work(Job j){if(!running)return false;try{jobs.execute(()->{try{j.run();}catch(Exception e){getLogger().warning("Background operation failed: "+e.getClass().getSimpleName());}});return true;}catch(RejectedExecutionException e){getLogger().warning("Background queue full; operation not recorded");return false;}}
    <T>void query(Player p,Query<T> q,Consumer<T> onSuccess){UUID id=p.getUniqueId();if(!running)return;try{jobs.execute(()->{try{T value=q.get();main(()->{Player live=Bukkit.getPlayer(id);if(live!=null&&live.isOnline())onSuccess.accept(value);});}catch(Exception e){main(()->{Player live=Bukkit.getPlayer(id);if(live!=null)tell(live,e instanceof IllegalArgumentException?e.getMessage():"操作失敗，請聯絡管理員。",NamedTextColor.RED);});}});}catch(RejectedExecutionException e){tell(p,"系統忙碌，請稍後重試。",NamedTextColor.YELLOW);}}
    static void tell(Player p,String message,NamedTextColor color){p.sendMessage(Component.text("[ChatGuard] ",NamedTextColor.AQUA).append(Component.text(message,color)));}
    private void tell(UUID id,String message,NamedTextColor color){main(()->{Player p=Bukkit.getPlayer(id);if(p!=null)tell(p,message,color);});}
    void notifyAdmins(String message){main(()->{for(Player p:Bukkit.getOnlinePlayers())if(p.hasPermission("chatguard.admin"))tell(p,message,NamedTextColor.YELLOW);});}
    private void limitedNotice(UUID id,String text){if(noticeRate.hit(id,System.currentTimeMillis(),3000,1)==WindowLimiter.Result.ALLOW)tell(id,text,NamedTextColor.YELLOW);}
    @EventHandler public void onJoin(PlayerJoinEvent e){Player p=e.getPlayer();tell(p,"聊天可能接受第三方 AI 審查，/cg 可查看條款、紀錄、檢舉與申訴。",NamedTextColor.GRAY);String id=p.getUniqueId().toString();work(()->store.audit(System.currentTimeMillis(),id,"JOIN","",""));}
    @EventHandler public void onQuit(PlayerQuitEvent e){UUID player=e.getPlayer().getUniqueId();if(webAppeals!=null)webAppeals.revoke(player);String id=player.toString();work(()->store.audit(System.currentTimeMillis(),id,"QUIT","",""));}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void chat(AsyncChatEvent e){
        if(!running){e.setCancelled(true);return;}Player player=e.getPlayer();UUID uid=player.getUniqueId();String id=uid.toString(),name=player.getName();
        // Never wait on HTTP or SQLite from a synchronous chat event.
        if(!e.isAsynchronous()||Bukkit.isPrimaryThread()){e.setCancelled(true);limitedNotice(uid,"此聊天事件為同步事件，無法安全審查；請使用 /cg 聯絡管理員。 ");return;}
        if(!inFlight.add(uid)){e.setCancelled(true);limitedNotice(uid,"上一則訊息仍在審查，請稍後再發言。");return;}
        boolean permit=false;String lease=null;long now=System.currentTimeMillis();
        try{
            if(chatRate.hit(uid,now,settings.minInterval,1)!=WindowLimiter.Result.ALLOW){e.setCancelled(true);limitedNotice(uid,"發言過快，請降低頻率。");return;}
            if(!requests.tryAcquire()){e.setCancelled(true);limitedNotice(uid,"審查佇列已滿，請稍後再發言。");return;}permit=true;
            if(network!=null&&(lease=network.tryChat(id))==null){e.setCancelled(true);limitedNotice(uid,"跨服狀態未就緒或另一服正在審查。");return;}
            if(store.banned(id)){e.setCancelled(true);limitedNotice(uid,"安全封鎖中。");return;}
            if(!store.consented(id,settings.termsVersion)){e.setCancelled(true);if(noticeRate.hit(uid,now,3000,1)==WindowLimiter.Result.ALLOW)main(()->{Player live=Bukkit.getPlayer(uid);if(live!=null)menus.terms(live);});return;}
            State state=store.state(id,settings.thresholds,now);if(state.muteUntil()>now){e.setCancelled(true);limitedNotice(uid,"目前禁言中，剩餘約 "+Math.max(1,(state.muteUntil()-now+999)/1000)+" 秒。/cg 可申訴。");return;}
            String text=PlainTextComponentSerializer.plainText().serialize(e.message());
            if(text.length()>settings.maxLength){e.setCancelled(true);limitedNotice(uid,"訊息過長，未送出。");return;}
            String msgId=UUID.randomUUID().toString();String normalized=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC);
            boolean local=settings.local.stream().anyMatch(p->p.matcher(normalized).find());
            Outcome outcome;String firstResult="LOCAL",secondResult="NOT_RUN";long start=System.nanoTime();
            if(local)outcome=new Outcome(settings.mode==Mode.OBSERVE,false,false,settings.mode==Mode.OBSERVE?"OBSERVED_LOCAL":"LOCAL_BLOCK",null);
            else{
                long deadline=start+TimeUnit.MILLISECONDS.toNanos(settings.timeout);
                // Leave part of the total budget for an independent review when needed.
                Decision first=ai.classify(settings.primary,prompt,text,start+TimeUnit.MILLISECONDS.toNanos(settings.timeout*2L/3));
                Decision second=(first.verdict()==Verdict.BLOCK||first.verdict()==Verdict.REVIEW)?ai.classify(settings.review,reviewPrompt,text,deadline):null;
                firstResult=settings.primary.model()+" / "+first.verdict()+(first.category()==null?"":" / "+first.category());
                if(second!=null)secondResult=settings.review.model()+" / "+second.verdict()+(second.category()==null?"":" / "+second.category());
                outcome=Policy.decide(settings.mode,first,second);
            }
            latestLatencyMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
            Store.Message m=new Store.Message(msgId,id,name,text,outcome.status(),outcome.category()==null?null:outcome.category().name(),now,Set.of(),firstResult,secondResult,policyId);
            if(outcome.broadcast()){
                if(store.banned(id)||store.state(id,settings.thresholds,System.currentTimeMillis()).muteUntil()>System.currentTimeMillis()||(network!=null&&!network.healthy())){
                    e.setCancelled(true);limitedNotice(uid,"跨服處罰或狀態已更新，訊息未送出。");return;
                }
                accepted.put(e,m);return;
            }
            e.setCancelled(true);
            if(outcome.points()){
                long applied=System.currentTimeMillis();long caseId=store.block(m,outcome.category(),settings.points.get(outcome.category()),outcome.mute(),applied);State newState=store.state(id,settings.thresholds,applied);
                main(()->{Player live=Bukkit.getPlayer(uid);if(live==null)return;tell(live,"訊息未送出："+Menus.category(outcome.category())+"，本週 "+newState.points()+" 分，案件 #"+caseId,NamedTextColor.RED);
                    if(newState.muteUntil()>applied)tell(live,"禁言至 "+Menus.time(newState.muteUntil()),NamedTextColor.RED);
                    live.sendMessage(Component.text("[回報誤判／申訴]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cg appeal "+caseId)).append(Component.text("  [我的紀錄]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cg"))));});
            }else{long holdId=store.hold(m,System.currentTimeMillis());main(()->{Player live=Bukkit.getPlayer(uid);if(live==null)return;tell(live,(local?"訊息命中本地規則，未計分。":"審查未確認或服務不可用，未送出；未計分。")+" 案件 #"+holdId,NamedTextColor.YELLOW);live.sendMessage(Component.text("[回報誤判／申訴]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cg appeal "+holdId)));});}
        }catch(Exception ex){e.setCancelled(true);limitedNotice(uid,"審查或紀錄失敗，訊息未送出；請稍後再試。");getLogger().warning("Chat moderation failed: "+ex.getClass().getSimpleName());}
        finally{if(network!=null&&lease!=null)try{network.releaseChat(id,lease);}catch(Exception ignored){}if(permit)requests.release();inFlight.remove(uid);}
    }
    @EventHandler(priority=EventPriority.MONITOR) public void monitorChat(AsyncChatEvent e){
        Store.Message m=accepted.remove(e);if(m==null||e.isCancelled())return;
        Set<String> viewers=new HashSet<>();for(var audience:e.viewers())if(audience instanceof Player p)viewers.add(p.getUniqueId().toString());
        Store.Message completed=new Store.Message(m.id(),m.sender(),m.name(),PlainTextComponentSerializer.plainText().serialize(e.message()),m.text().equals(PlainTextComponentSerializer.plainText().serialize(e.message()))?m.status():"MODIFIED_AFTER_REVIEW",m.category(),m.at(),Set.copyOf(viewers),m.initial(),m.review(),m.policy());
        work(()->store.record(completed));
    }
    Decision review(Store.Case c){if(!requests.tryAcquire())return Decision.of(Verdict.UNAVAILABLE);try{return ai.classify(settings.review,reviewPrompt,c.text(),System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(settings.timeout));}finally{requests.release();}}
}
