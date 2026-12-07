package tw.chatguard;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.logging.Logger;
import tw.chatguard.core.*;
import tw.chatguard.mod.NativeMenu;
import tw.chatguard.mod.NativeChatHook;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import tw.chatguard.mod.ClickText;
import static tw.chatguard.core.Policy.*;

/** Shared server runtime. No Bukkit dependency; no HTTP/SQLite wait on the tick thread. */
public final class NativeGuard implements AutoCloseable {
    private static final Logger LOG=Logger.getLogger("AIChatGuard");
    private static volatile NativeGuard instance;
    private static final ThreadLocal<Delivery> DELIVERY=new ThreadLocal<>();
    private record Delivery(String text,UUID sender,Set<String> viewers){}
    private final MinecraftServer server;
    private final Store store;
    private final NetworkSession network;
    private final NativeSettings cfg;
    private final AiClient ai;
    private final String prompt,reviewPrompt,policy;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService cleanup;
    private final Semaphore capacity;
    private final Set<UUID> pending=ConcurrentHashMap.newKeySet(),banned=ConcurrentHashMap.newKeySet();
    private final Object banMutationLock=new Object();
    private WebPanel web;
    private NativeDefense defense;
    private NativeIllegalItems items;
    private final java.util.concurrent.atomic.AtomicBoolean pulsePending=new java.util.concurrent.atomic.AtomicBoolean();
    private final WindowLimiter<UUID> chatRate=new WindowLimiter<>(10000),noticeRate=new WindowLimiter<>(10000),commands=new WindowLimiter<>(10000);
    private volatile boolean running=true;

    public static void start(MinecraftServer server,Path dir){
        if(instance!=null)throw new IllegalStateException("ChatGuard runtime already started");
        if(!NativeChatHook.class.isAssignableFrom(ServerGamePacketListenerImpl.class))
            throw new IllegalStateException("ChatGuard chat interception mixin is absent; refusing unprotected startup");
        try{instance=new NativeGuard(server,dir);LOG.info("ChatGuard native adapter started in "+instance.cfg.mode);}
        catch(Exception e){throw new IllegalStateException("ChatGuard startup failed; check config and SQLite runtime",e);}
    }
    public static void stop(){NativeGuard g=instance;instance=null;if(g!=null)g.close();}
    private NativeGuard(MinecraftServer server,Path dir)throws Exception{
        this.server=server;Files.createDirectories(dir);
        copy(dir,"chatguard-native.properties");copy(dir,"moderation.txt");copy(dir,"review.txt");
        cfg=new NativeSettings(dir.resolve("chatguard-native.properties"));
        prompt=Files.readString(dir.resolve("moderation.txt"));reviewPrompt=Files.readString(dir.resolve("review.txt"));
        if(prompt.isBlank()||reviewPrompt.isBlank()||prompt.length()>16000||reviewPrompt.length()>16000)throw new IllegalArgumentException("invalid prompts");
        policy=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((prompt+"\n"+reviewPrompt+"\n"+cfg.primary.model()+"\n"+cfg.review.model()).getBytes(StandardCharsets.UTF_8)));
        Class.forName("org.sqlite.JDBC");
        store=new Store(NetworkSession.database(dir.resolve("moderation.db"),cfg.sharedDb));
        network=cfg.sharedDb.isBlank()?null:new NetworkSession(store,cfg.serverId,NetworkSession.fingerprint(cfg.mode,cfg.version,NativeSettings.TERMS,cfg.points,cfg.thresholds,cfg.dailyCap,cfg.chatDays,cfg.caseDays,cfg.securityDays,prompt,reviewPrompt));
        banned.addAll(store.bannedPlayers());
        ai=new AiClient(store,cfg.dailyCap);capacity=new Semaphore(cfg.concurrent,true);
        workers=new ThreadPoolExecutor(cfg.concurrent+2,cfg.concurrent+2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(128),r->{Thread t=new Thread(r,"ChatGuard-native-worker");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        cleanup=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"ChatGuard-retention");t.setDaemon(true);return t;});
        cleanup.scheduleWithFixedDelay(()->submit(()->store.cleanup(System.currentTimeMillis(),cfg.chatDays,cfg.caseDays,cfg.securityDays)),0,30,TimeUnit.MINUTES);
        defense=new NativeDefense(this,server,cfg);
        items=new NativeIllegalItems(this,server,cfg);
        cleanup.scheduleWithFixedDelay(()->{
            if(!running||!pulsePending.compareAndSet(false,true))return;
            server.execute(()->{if(!running){pulsePending.set(false);return;}
                items.sweep();
                if(!submit(()->{try{
            if(network!=null)network.pulse();
            defense.pulse();
            Set<UUID> snapshot;
            synchronized(banMutationLock){snapshot=store.bannedPlayers();banned.addAll(snapshot);banned.removeIf(u->!snapshot.contains(u));}
            server.execute(()->{if(!running)return;for(ServerPlayer p:List.copyOf(server.getPlayerList().getPlayers()))if(banned.contains(p.getUUID()))p.connection.disconnect(Component.literal("ChatGuard：安全封鎖中"));});
        }finally{pulsePending.set(false);}}))pulsePending.set(false);
            });
        },0,2,TimeUnit.SECONDS);
        if(cfg.webEnabled){try{web=new WebPanel(store,cfg.webPort,cfg.webTokenEnv,LOG::info);web.start();}catch(Exception e){if(web!=null)web.close();web=null;LOG.warning("Optional loopback dashboard unavailable");}}
    }
    private static void copy(Path dir,String file)throws Exception{
        Path path=dir.resolve(file);if(Files.exists(path))return;
        try(var in=NativeGuard.class.getResourceAsStream("/"+file)){
            if(in==null)throw new IllegalStateException("missing resource "+file);
            Files.copy(in,path);
        }
    }
    @FunctionalInterface interface Job{void run()throws Exception;}
    boolean submit(Job job){
        if(!running)return false;
        try{workers.execute(()->{try{job.run();}catch(Exception e){LOG.warning("Background operation failed: "+e.getClass().getSimpleName());}});return true;}
        catch(RejectedExecutionException e){return false;}
    }
    private boolean live(ServerPlayer p){return running&&server.getPlayerList().getPlayer(p.getUUID())==p&&!p.hasDisconnected();}
    private void main(ServerPlayer p,Runnable action){if(running)server.execute(()->{if(live(p))action.run();});}
    private static void tell(ServerPlayer p,String text){p.sendSystemMessage(Component.literal("[ChatGuard] "+text));}
    void notice(ServerPlayer p,String text){if(noticeRate.hit(p.getUUID(),System.currentTimeMillis(),2500,1)==WindowLimiter.Result.ALLOW)main(p,()->tell(p,text));}
    public static boolean isAdmin(ServerPlayer p){NativeGuard g=instance;return g!=null&&g.cfg.admins.contains(p.getUUID());}
    public static String termsVersion(){NativeGuard g=instance;return g==null?"unavailable":g.cfg.version;}
    public static List<String> termsLines(){return NativeSettings.TERMS;}
    public static void joined(ServerPlayer p){
        NativeGuard g=instance;if(g==null)return;
        String id=p.getUUID().toString();
        if(g.banned.contains(p.getUUID())||(g.network!=null&&!g.network.healthy())){
            p.connection.disconnect(Component.literal("ChatGuard：安全封鎖中，請聯絡管理員。"));
            g.submit(()->g.store.audit(System.currentTimeMillis(),id,"JOIN_DENIED","",""));return;
        }
        g.items.scan(p);
        tell(p,"聊天可能接受第三方 AI 審查；/cg 開啟管理中心。");
        if(!g.submit(()->g.store.audit(System.currentTimeMillis(),id,"JOIN","","")))LOG.warning("Join audit queue full");
    }
    public static void left(ServerPlayer p){
        NativeGuard g=instance;if(g!=null){String id=p.getUUID().toString();g.submit(()->g.store.audit(System.currentTimeMillis(),id,"QUIT","",""));}
    }

    /** Called only from the vanilla ordinary-chat broadcast boundary after text filtering. */
    public static void intercept(ServerPlayer p,PlayerChatMessage message,Runnable nativeBroadcast){
        NativeGuard g=instance;if(g==null){tell(p,"審查服務尚未啟動；訊息未送出。");return;}
        g.acceptChat(p,message,nativeBroadcast);
    }
    private void acceptChat(ServerPlayer p,PlayerChatMessage original,Runnable nativeBroadcast){
        UUID uid=p.getUUID();String id=uid.toString(),name=p.getName().getString();
        // Preserve the original object (signature, filter mask and decorators). No raw system rebroadcast.
        String text=original.decoratedContent().getString(),signed=original.signedContent();
        if(!running||!live(p))return;
        if(banned.contains(uid)){p.connection.disconnect(Component.literal("ChatGuard：安全封鎖中"));return;}
        long now=System.currentTimeMillis(),arrival=System.nanoTime();
        if(text.length()>cfg.maxLength||signed.length()>cfg.maxLength){notice(p,"訊息過長。");return;}
        if(chatRate.hit(uid,now,cfg.minInterval,1)!=WindowLimiter.Result.ALLOW){notice(p,"發言過快。");return;}
        if(!pending.add(uid)){notice(p,"上一則訊息仍在審查。");return;}
        if(!capacity.tryAcquire()){pending.remove(uid);notice(p,"審查佇列已滿。");return;}
        boolean submitted=submit(()->{
            boolean transferred=false;String lease=null;
            try{
                if(network!=null&&(lease=network.tryChat(id))==null){notice(p,"跨服狀態未就緒或另一服正在審查。");return;}
                if(store.banned(id)){main(p,()->p.connection.disconnect(Component.literal("ChatGuard：安全封鎖中")));return;}
                if(!store.consented(id,cfg.version)){main(p,()->NativeMenu.terms(p));return;}
                State state=store.state(id,cfg.thresholds,System.currentTimeMillis());
                if(state.muteUntil()>System.currentTimeMillis()){notice(p,"目前禁言中，/cg cases 可申訴。");return;}
                // Audit both variants when a different decorator could conceal the signed text.
                String modelText=text.equals(signed)?text:"原始簽章文字：\n"+signed+"\n顯示文字：\n"+text;
                long deadline=arrival+TimeUnit.MILLISECONDS.toNanos(cfg.timeout);
                Outcome out;String initial,reviewed;
                if(cfg.localDenied(text)||cfg.localDenied(signed)){
                    out=new Outcome(cfg.mode==Mode.OBSERVE,false,false,cfg.mode==Mode.OBSERVE?"OBSERVED_LOCAL":"LOCAL_BLOCK",null);
                    initial="LOCAL_LITERAL";reviewed="NOT_RUN";
                }else{
                    Decision first=ai.classify(cfg.primary,prompt,modelText,arrival+TimeUnit.MILLISECONDS.toNanos(cfg.timeout*2L/3));
                    Decision second=(first.verdict()==Verdict.BLOCK||first.verdict()==Verdict.REVIEW)?ai.classify(cfg.review,reviewPrompt,modelText,deadline):null;
                    out=Policy.decide(cfg.mode,first,second);initial=cfg.primary.model()+" / "+first;
                    reviewed=second==null?"NOT_RUN":cfg.review.model()+" / "+second;
                }
                Store.Message m=new Store.Message(UUID.randomUUID().toString(),id,name,text,out.status(),out.category()==null?null:out.category().name(),now,Set.of(),initial,reviewed,policy);
                if(out.broadcast()){
                    if(store.banned(id)||store.state(id,cfg.thresholds,System.currentTimeMillis()).muteUntil()>System.currentTimeMillis()||(network!=null&&!network.healthy())){notice(p,"跨服處罰或狀態已更新，訊息未送出。");return;}
                    final String deliveryLease=lease;
                    // Keep the pending slot until the native continuation has actually run or been discarded.
                    server.execute(()->{
                        try{
                            if(!live(p)||banned.contains(uid)||(network!=null&&!network.healthy())||System.nanoTime()-arrival>TimeUnit.SECONDS.toNanos(15))return;
                            Set<String> recipients=new HashSet<>();
                            Delivery old=DELIVERY.get();DELIVERY.set(new Delivery(text,uid,recipients));
                            try{nativeBroadcast.run();}
                            finally{if(old==null)DELIVERY.remove();else DELIVERY.set(old);}
                            Store.Message done=new Store.Message(m.id(),m.sender(),m.name(),m.text(),m.status(),m.category(),m.at(),Set.copyOf(recipients),m.initial(),m.review(),m.policy());
                            if(!submit(()->store.record(done)))LOG.warning("Delivery audit queue full");
                        }catch(RuntimeException e){LOG.warning("Native chat continuation failed: "+e.getClass().getSimpleName());}
                        finally{pending.remove(uid);if(network!=null&&deliveryLease!=null)submit(()->network.releaseChat(id,deliveryLease));}
                    });transferred=true;
                }else if(out.points()){
                    long at=System.currentTimeMillis(),cid=store.block(m,out.category(),cfg.points.get(out.category()),out.mute(),at);
                    State updated=store.state(id,cfg.thresholds,at);
                    main(p,()->{tell(p,"訊息未送出："+out.category()+"，本週 "+updated.points()+" 分，案件 #"+cid);
                        if(updated.muteUntil()>at)tell(p,"禁言至 "+Instant.ofEpochMilli(updated.muteUntil()).atZone(Policy.ZONE));
                        p.sendSystemMessage(ClickText.run("[回報誤判／申訴]","/cg appeal "+cid));});
                }else{
                    long cid=store.hold(m,System.currentTimeMillis());
                    main(p,()->{tell(p,(out.status().equals("LOCAL_BLOCK")?"命中本地規則":"審查未確認或服務不可用")+"；未送出、未計分。案件 #"+cid);
                        p.sendSystemMessage(ClickText.run("[回報誤判／申訴]","/cg appeal "+cid));});
                }
            }catch(Exception e){notice(p,"審查或儲存失敗；訊息未送出。");LOG.warning("Moderation failed: "+e.getClass().getSimpleName());}
            finally{capacity.release();if(!transferred){pending.remove(uid);if(network!=null&&lease!=null)try{network.releaseChat(id,lease);}catch(Exception ignored){}}}
        });
        if(!submitted){capacity.release();pending.remove(uid);notice(p,"審查服務忙碌。");}
    }
    /** Collect only actual unfiltered, matching signed deliveries in this continuation. */
    public static void delivered(ServerPlayer recipient,PlayerChatMessage message){
        Delivery d=DELIVERY.get();
        if(d!=null&&d.sender.equals(message.sender())&&message.filterMask().isEmpty()
            &&message.signedContent().equals(d.text)&&message.decoratedContent().getString().equals(d.text))
            d.viewers.add(recipient.getUUID().toString());
    }
    /** Local block-break burst detector; never attributes redstone/TPS to the nearest player. */
    public static boolean allowCreativeItem(ServerPlayer p,net.minecraft.world.item.ItemStack stack,int slot){
        NativeGuard g=instance;return g==null||g.items.creative(p,stack,slot);
    }
    public static boolean allowItemEntity(net.minecraft.world.entity.item.ItemEntity e){
        NativeGuard g=instance;return g==null||g.items.allowEntity(e);
    }
    boolean persistItemBan(UUID id,String evidence,Runnable finish){
        String source=network==null?"native-item":network.node(),event=UUID.randomUUID().toString();
        return submit(()->{Store.TimedBan result=null;
            try{synchronized(banMutationLock){
                result=store.verifiedTimedBan(id.toString(),source,event,SecurityViolation.ILLEGAL_ITEM_CREATION,"","Novel illegal creative inventory submission; "+evidence,System.currentTimeMillis());
                if(result.until()>0)banned.add(id);
            }}finally{Store.TimedBan done=result;server.execute(()->{
                finish.run();ServerPlayer p=server.getPlayerList().getPlayer(id);
                if(done==null)LOG.warning("Illegal item sanction persistence failed; no completed ban claimed");
                if(p!=null)p.connection.disconnect(Component.literal(done==null?"ChatGuard：非法物品提交已阻擋，安全紀錄暫時無法保存。":done.until()==Long.MAX_VALUE?"ChatGuard：安全封鎖中。":"ChatGuard：非法物品製造，封禁至 "+Instant.ofEpochMilli(done.until()).atZone(Policy.ZONE)));
            });}
        });
    }
    public static boolean allowCommand(ServerPlayer p,String command){
        NativeGuard g=instance;return g==null||g.defense.allowCommand(p,command);
    }
    public static boolean allowSpawn(ServerLevel level,BlockPos pos){
        NativeGuard g=instance;return g==null||g.defense.allowWorld(level,pos,"ENTITY_SPAWN_RATE");
    }
    public static boolean allowNeighbor(ServerLevel level,BlockPos pos){
        NativeGuard g=instance;return g==null||g.defense.allowWorld(level,pos,"NEIGHBOR_UPDATE_RATE");
    }
    public static boolean allowBreak(ServerPlayer p,Object world,BlockPos pos){
        NativeGuard g=instance;if(g==null)return true;
        return g.defense.allowBlock(p,world,pos);
    }
    boolean isBanned(UUID id){return banned.contains(id);}
    void incident(String type,String subject,String location,String detail){
        submit(()->store.incident(type,subject,location,detail,System.currentTimeMillis()));
    }
    boolean persistVerifiedBan(UUID id,String source,String evidence){
        return submit(()->{boolean fresh;synchronized(banMutationLock){
            fresh=store.verifiedBan(id.toString(),source,UUID.randomUUID().toString(),"",evidence,System.currentTimeMillis());
            if(fresh)banned.add(id);
        }
        if(fresh)server.execute(()->{ServerPlayer p=server.getPlayerList().getPlayer(id);if(p!=null&&banned.contains(id))p.connection.disconnect(Component.literal("ChatGuard：持續濫用安全限制，已封鎖。"));});
        });
    }
    boolean queueRepair(RecoveryQueue q,String world,UUID identity,int x,int z,String kind,String evidence,Runnable finish,Runnable failed){
        return submit(()->{boolean ok=false;try{
            long incident=store.incident("CHUNK_REPAIR_REQUEST","",identity+":"+x+","+z,kind+" | "+evidence,System.currentTimeMillis());
            q.enqueue(world,identity,x,z,kind,"incident="+incident+" "+evidence);ok=true;
        }finally{boolean committed=ok;server.execute(()->{if(committed)finish.run();else failed.run();});}});
    }
    public static void register(CommandDispatcher<CommandSourceStack> d){
        d.register(Commands.literal("cg").executes(c->{command(c.getSource().getPlayerOrException(),"");return 1;})
            .then(Commands.argument("action",StringArgumentType.greedyString()).executes(c->{command(c.getSource().getPlayerOrException(),StringArgumentType.getString(c,"action"));return 1;})));
        d.register(Commands.literal("chatguard").executes(c->{command(c.getSource().getPlayerOrException(),"");return 1;})
            .then(Commands.argument("action",StringArgumentType.greedyString()).executes(c->{command(c.getSource().getPlayerOrException(),StringArgumentType.getString(c,"action"));return 1;})));
    }
    public static void command(ServerPlayer p,String raw){
        NativeGuard g=instance;if(g==null){tell(p,"系統尚未啟動。");return;}
        g.execute(p,raw.trim());
    }
    private void execute(ServerPlayer p,String raw){
        if(raw.isEmpty()){NativeMenu.home(p);return;}
        if(raw.equals("terms")){NativeMenu.terms(p);return;}
        if(raw.equals("admin")){if(isAdmin(p))NativeMenu.admin(p);else tell(p,"權限不足。");return;}
        if(raw.equals("rules")){tell(p,"條款版本 "+cfg.version);for(String line:NativeSettings.TERMS)tell(p,line);p.sendSystemMessage(ClickText.run("[我已閱讀並同意]","/cg accept "+cfg.version));return;}
        if(raw.length()>1024){tell(p,"參數過長。");return;}
        if(commands.hit(p.getUUID(),System.currentTimeMillis(),10000,20)!=WindowLimiter.Result.ALLOW){notice(p,"操作過快。");return;}
        String[] a=raw.split(" ",4);String actor=p.getUUID().toString();long now=System.currentTimeMillis();boolean admin=isAdmin(p);
        if(!submit(()->{
            try{
                switch(a[0]){
                    case "accept"->{if(a.length!=2||!a[1].equals(cfg.version))throw new IllegalArgumentException("條款版本已變更，請重新閱讀。");store.accept(actor,cfg.version,now);main(p,()->tell(p,"已同意條款，請重新發送訊息。"));}
                    case "status"->{State s=store.state(actor,cfg.thresholds,now);boolean ok=store.consented(actor,cfg.version);main(p,()->tell(p,"本週積分 "+s.points()+"；條款 "+(ok?"已同意":"未同意")+"；禁言 "+(s.muteUntil()>now?Instant.ofEpochMilli(s.muteUntil()).atZone(Policy.ZONE).toString():"無")));}
                    case "cases"->{var list=store.mine(actor,0);main(p,()->{tell(p,"我的案件（最新 20 筆）");for(var c:list.stream().limit(20).toList()){tell(p,"#"+c.id()+" "+c.kind()+" "+c.category()+" "+c.state()+" "+c.points()+" 分");if(c.kind().equals("VIOLATION")||c.kind().equals("HOLD"))p.sendSystemMessage(ClickText.run("[申訴]","/cg appeal "+c.id()));}});}
                    case "appeal"->{need(a,2);long cid=store.appeal(actor,Long.parseLong(a[1]),now);main(p,()->tell(p,"申訴已建立 #"+cid));}
                    case "report"->{if(a.length==1){var list=store.visible(actor,15);main(p,()->{tell(p,"可檢舉的已接收訊息");for(var m:list){tell(p,m.name()+": "+m.text());p.sendSystemMessage(ClickText.suggest("[檢舉／選擇類別]","/cg report "+m.id()+" "));}tell(p,"類別："+Arrays.toString(Category.values()));});}else{need(a,3);long cid=store.report(actor,a[1],Category.valueOf(a[2].toUpperCase(Locale.ROOT)),now);main(p,()->tell(p,"檢舉已建立 #"+cid));}}
                    case "queue","history"->{requireAdmin(admin);var list=a[0].equals("queue")?store.queue(0):store.history(0);main(p,()->{tell(p,"案件列表（最多 20 筆）");for(var c:list.stream().limit(20).toList())p.sendSystemMessage(ClickText.run("#"+c.id()+" "+c.kind()+" "+c.category()+" "+c.state(),"/cg case "+c.id()));});}
                    case "case"->{requireAdmin(admin);need(a,2);var c=store.get(Long.parseLong(a[1]));if(c==null)throw new IllegalArgumentException("案件不存在");main(p,()->{tell(p,"#"+c.id()+" "+c.kind()+" "+c.state()+" 玩家 "+c.subject());tell(p,"原文："+c.text());tell(p,"初審："+c.initial());tell(p,"複核："+c.review());p.sendSystemMessage(ClickText.run("[AI 再複核]","/cg review "+c.id()));p.sendSystemMessage(ClickText.suggest("[維持]","/cg resolve "+c.id()+" uphold "));p.sendSystemMessage(ClickText.suggest("[撤銷]","/cg resolve "+c.id()+" revoke "));});}
                    case "review"->{requireAdmin(admin);need(a,2);var c=store.get(Long.parseLong(a[1]));if(c==null)throw new IllegalArgumentException("案件不存在");if(!capacity.tryAcquire())throw new IllegalArgumentException("審查佇列已滿");Decision result;try{result=ai.classify(cfg.review,reviewPrompt,c.text(),System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(cfg.timeout));}finally{capacity.release();}store.audit(now,actor,"AI_REVIEW",a[1],result.toString());main(p,()->tell(p,"AI 複核建議（不自動改判）："+result));}
                    case "resolve"->{requireAdmin(admin);need(a,4);if(!Set.of("uphold","revoke").contains(a[2]))throw new IllegalArgumentException("請輸入 uphold 或 revoke");store.resolve(Long.parseLong(a[1]),a[2].equals("uphold"),actor,a[3],cfg.points,cfg.mode,now);main(p,()->tell(p,"案件已裁決。"));}
                    case "stats"->{requireAdmin(admin);var s=store.stats(now);main(p,()->tell(p,"今日訊息 "+s.messages()+"、攔截 "+s.blocked()+"、未確認 "+s.uncertain()+"、待處理 "+s.pending()+"、API "+s.requests()+" 次、錯誤 "+s.errors()+" 次、估計費用 US$"+s.estimatedUsd()));}
                    case "repairchunk"->{requireAdmin(admin);String[] b=raw.split(" ",4);need(b,4);int x=Integer.parseInt(b[1]),z=Integer.parseInt(b[2]);main(p,()->{try{defense.confirmChunk(x,z,b[3]);tell(p,"已要求隔離及離線修復；仍須確認佇列及備份。");}catch(RuntimeException e){tell(p,e.getMessage());}});}
                    case "incidents"->{requireAdmin(admin);var list=store.incidents();main(p,()->{for(var i:list)tell(p,"#"+i.id()+" "+i.type()+" "+i.subject()+" "+i.location()+" "+i.state());});}
                    case "confirm-item","confirm-lag-machine"->{requireAdmin(admin);String[] b=raw.split(" ",5);need(b,5);
                        UUID id=UUID.fromString(b[1]);SecurityViolation type=b[0].equals("confirm-item")?SecurityViolation.ILLEGAL_ITEM_CREATION:SecurityViolation.LAG_MACHINE_CREATION;
                        Store.TimedBan result;synchronized(banMutationLock){result=store.verifiedTimedBan(id.toString(),b[2],UUID.fromString(b[3]).toString(),type,"",b[4],now);if(result.until()>0)banned.add(id);}
                        server.execute(()->{if(!running)return;ServerPlayer victim=server.getPlayerList().getPlayer(id);if(result.fresh()&&victim!=null&&banned.contains(id))victim.connection.disconnect(Component.literal("ChatGuard：確認安全違規，已累加封禁。"));if(live(p))tell(p,result.fresh()?"已保存累加安全封禁。":"重複事件，不追加處罰。");});}
                    case "confirmattack"->{requireAdmin(admin);String[] b=raw.split(" ",3);need(b,3);UUID targetId;synchronized(banMutationLock){targetId=UUID.fromString(store.confirmAttack(Long.parseLong(b[1]),actor,b[2],now));banned.add(targetId);}server.execute(()->{if(!running)return;ServerPlayer victim=server.getPlayerList().getPlayer(targetId);if(victim!=null&&banned.contains(targetId))victim.connection.disconnect(Component.literal("ChatGuard：管理員已確認安全事件"));if(live(p))tell(p,"已保存封鎖。");});}
                    case "unban"->{requireAdmin(admin);String[] b=raw.split(" ",3);need(b,3);UUID target=UUID.fromString(b[1]);synchronized(banMutationLock){store.unban(target.toString(),actor,b[2],now);banned.remove(target);}main(p,()->tell(p,"已解除 ChatGuard 安全封鎖（若存在）。"));}
                    default->main(p,()->tell(p,"未知操作，請使用 /cg。"));
                }
            }catch(IllegalArgumentException ex){main(p,()->tell(p,ex.getMessage()==null?"參數錯誤":ex.getMessage()));}
            catch(Exception ex){main(p,()->tell(p,"操作失敗，請聯絡管理員。"));LOG.warning("Command failed: "+ex.getClass().getSimpleName());}
        }))notice(p,"系統忙碌，請稍後重試。");
    }
    private static void need(String[] a,int count){if(a.length!=count||Arrays.stream(a).anyMatch(String::isBlank))throw new IllegalArgumentException("參數不足或錯誤。");}
    private static void requireAdmin(boolean admin){if(!admin)throw new IllegalArgumentException("權限不足。");}
    @Override public void close(){
        running=false;if(web!=null)web.close();cleanup.shutdownNow();workers.shutdownNow();
        try{if(workers.awaitTermination(2,TimeUnit.SECONDS)){if(network!=null)network.close();store.close();}else LOG.warning("Workers did not terminate; database close deferred to process exit");}
        catch(Exception e){LOG.warning("Shutdown incomplete: "+e.getClass().getSimpleName());}
        pending.clear();
    }
}
