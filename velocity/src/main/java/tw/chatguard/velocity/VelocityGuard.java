package tw.chatguard.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.*;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import tw.chatguard.core.*;

@Plugin(id="chatguard",name="AIChatGuard Velocity",version="0.4.2-dev",description="Shared ChatGuard bans and backend readiness gate")
public final class VelocityGuard {
    private final ProxyServer proxy;
    private final Logger log;
    private final Path directory;
    private final ThreadPoolExecutor io=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128),r->{Thread t=new Thread(r,"ChatGuard-proxy-io");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService monitor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"ChatGuard-proxy-health");t.setDaemon(true);return t;});
    private volatile boolean enabled=true,stopping,acceptEvidence;
    private Path database;
    private Store store;
    private long previousError;
    @Inject public VelocityGuard(ProxyServer proxy,Logger log,@DataDirectory Path directory){this.proxy=proxy;this.log=log;this.directory=directory;}
    @Subscribe public void init(ProxyInitializeEvent event){
        try{
            Files.createDirectories(directory);
            Path cfg=directory.resolve("chatguard-velocity.properties");
            if(!Files.exists(cfg))try(var in=getClass().getResourceAsStream("/chatguard-velocity.properties")){
                if(in==null)throw new IllegalStateException("missing config resource");Files.copy(in,cfg);
            }
            Properties p=new Properties();
            try(var in=Files.newBufferedReader(cfg,StandardCharsets.UTF_8)){p.load(in);}
            String active=p.getProperty("enabled","false").trim();
            if(!Set.of("true","false").contains(active))throw new IllegalArgumentException("invalid enabled");
            enabled=Boolean.parseBoolean(active);acceptEvidence=Boolean.parseBoolean(p.getProperty("security.accept-trusted-evidence","false"));
            if(enabled){
                String shared=p.getProperty("network.shared-db","").trim();
                if(shared.isBlank())throw new IllegalArgumentException("shared-db required");
                database=NetworkSession.database(null,shared);
            }else log.warn("ChatGuard network gate disabled; configure every backend before enabling.");
        }catch(Exception ex){enabled=true;database=null;log.error("ChatGuard network configuration invalid; proxy login will fail closed.");}
        proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("cgnet").plugin(this).build(),new SimpleCommand(){
            @Override public boolean hasPermission(Invocation inv){return inv.source().hasPermission("chatguard.network.admin")||inv.source()==proxy.getConsoleCommandSource();}
            @Override public void execute(Invocation inv){
                if(!hasPermission(inv))return;
                try{io.execute(()->{
                    try{
                        String[] a=inv.arguments();
                        if(a.length>=5&&(a[0].equals("confirm-item")||a[0].equals("confirm-lag-machine"))){
                            if(!enabled||!acceptEvidence||inv.source()!=proxy.getConsoleCommandSource())throw new IllegalArgumentException("trusted local console confirmation is disabled");
                            String player=UUID.fromString(a[1]).toString(),event=UUID.fromString(a[3]).toString();
                            SecurityViolation type=a[0].equals("confirm-item")?SecurityViolation.ILLEGAL_ITEM_CREATION:SecurityViolation.LAG_MACHINE_CREATION;
                            var result=db().verifiedTimedBan(player,a[2],event,type,"",String.join(" ",Arrays.copyOfRange(a,4,a.length)),System.currentTimeMillis());
                            if(result.fresh())proxy.getPlayer(UUID.fromString(player)).ifPresent(p->p.disconnect(message("確認安全違規，已累加封禁。")));
                            inv.source().sendMessage(Component.text(result.fresh()?"Confirmed timed ban until "+result.until():"Duplicate event ignored."));
                        }else if(a.length>=5&&a[0].equals("confirm-attack")){
                            if(!enabled||!acceptEvidence||inv.source()!=proxy.getConsoleCommandSource())throw new IllegalArgumentException("trusted local console confirmation is disabled");
                            String player=UUID.fromString(a[1]).toString(),eventId=UUID.fromString(a[3]).toString();
                            boolean fresh=db().verifiedBan(player,a[2],eventId,"",String.join(" ",Arrays.copyOfRange(a,4,a.length)),System.currentTimeMillis());
                            if(fresh)proxy.getPlayer(UUID.fromString(player)).ifPresent(p->p.disconnect(message("確認安全事件，已封鎖。")));
                            inv.source().sendMessage(Component.text(fresh?"Verified security event persisted.":"Duplicate event ignored."));
                        }else inv.source().sendMessage(Component.text("ChatGuard enabled="+enabled+"; ready backends="+(enabled?db().readyNodes(System.currentTimeMillis()):Set.of())));
                    }
                    catch(Exception ex){inv.source().sendMessage(Component.text("ChatGuard shared database unavailable."));}
                });}catch(RejectedExecutionException ex){inv.source().sendMessage(Component.text("ChatGuard busy."));}
            }
        });
        monitor.scheduleWithFixedDelay(this::sweep,0,2,TimeUnit.SECONDS);
    }
    private synchronized Store db()throws Exception{
        if(stopping||database==null||!Files.isRegularFile(database))throw new IllegalStateException("network DB unavailable");
        if(store==null){Class.forName("org.sqlite.JDBC");store=new Store(database);}
        return store;
    }
    private synchronized void invalidate(){
        if(store!=null)try{store.close();}catch(Exception ignored){}finally{store=null;}
        long now=System.currentTimeMillis();
        if(now-previousError>=10000){previousError=now;log.warn("ChatGuard shared state unavailable; gate is fail-closed.");}
    }
    private static Component message(String text){return Component.text("[ChatGuard] "+text);}
    private EventTask gate(Runnable operation,Runnable deny){
        return EventTask.withContinuation(c->{
            try{io.execute(()->{try{operation.run();}catch(RuntimeException ex){deny.run();}finally{c.resume();}});}
            catch(RejectedExecutionException ex){try{deny.run();}finally{c.resume();}}
        });
    }
    @Subscribe(order=PostOrder.LAST)
    public EventTask login(LoginEvent e){
        if(!enabled||!e.getResult().isAllowed())return null;
        Runnable deny=()->e.setResult(ResultedEvent.ComponentResult.denied(message("無法驗證跨服安全狀態，請稍後重試。")));
        return gate(()->{
            try{
                long until=db().banUntil(e.getPlayer().getUniqueId().toString(),System.currentTimeMillis());if(until>0)e.setResult(ResultedEvent.ComponentResult.denied(message(until==Long.MAX_VALUE?"安全封鎖中，請聯絡管理員。":"安全封禁至 "+java.time.Instant.ofEpochMilli(until).atZone(Policy.ZONE))));
            }catch(Exception ex){invalidate();deny.run();}
        },deny);
    }
    @Subscribe(order=PostOrder.LAST)
    public EventTask switchServer(ServerPreConnectEvent e){
        if(!enabled||!e.getResult().isAllowed())return null;
        Runnable deny=()->{e.setResult(ServerPreConnectEvent.ServerResult.denied());e.getPlayer().sendMessage(message("目標伺服器未就緒或無法驗證安全狀態。"));};
        return gate(()->{
            try{
                RegisteredServer target=e.getResult().getServer().orElse(null);
                if(target==null||db().banned(e.getPlayer().getUniqueId().toString())||
                    !db().readyNodes(System.currentTimeMillis()).contains(target.getServerInfo().getName()))deny.run();
            }catch(Exception ex){invalidate();deny.run();}
        },deny);
    }
    private void sweep(){
        if(stopping||!enabled)return;
        try{
            Store s=db();Set<UUID> bans=s.bannedPlayers();Set<String> nodes=s.readyNodes(System.currentTimeMillis());
            for(Player p:proxy.getAllPlayers()){
                if(bans.contains(p.getUniqueId()))p.disconnect(message("安全封鎖中，請聯絡管理員。"));
                else if(p.getCurrentServer().map(c->!nodes.contains(c.getServerInfo().getName())).orElse(false))p.disconnect(message("後端 ChatGuard 安全狀態失效，請稍後重連。"));
            }
        }catch(Exception ex){
            invalidate();
            for(Player p:proxy.getAllPlayers())p.disconnect(message("跨服安全狀態暫時無法驗證。"));
        }
    }
    @Subscribe public void shutdown(ProxyShutdownEvent e){
        stopping=true;monitor.shutdownNow();io.shutdownNow();
        try{monitor.awaitTermination(2,TimeUnit.SECONDS);io.awaitTermination(2,TimeUnit.SECONDS);}
        catch(InterruptedException ex){Thread.currentThread().interrupt();}
        invalidate();
    }
}
