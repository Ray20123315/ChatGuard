package tw.chatguard;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import tw.chatguard.core.*;

/** Server-thread local limits. Native neighbor updates are a broad activity signal, not proof of redstone abuse. */
final class NativeDefense {
    record Chunk(ServerLevel level,int x,int z){String label(){return level.dimension()+":"+x+","+z;}}
    private final NativeGuard g;
    private final MinecraftServer server;
    private final NativeSettings cfg;
    private final WindowLimiter<UUID> commands=new WindowLimiter<>(10000),blocks=new WindowLimiter<>(10000);
    private final WindowLimiter<Chunk> spawn=new WindowLimiter<>(4096),neighbors=new WindowLimiter<>(4096);
    private final WindowLimiter<String> incidents=new WindowLimiter<>(8192);
    private final SafetyEvidence<UUID> abuse=new SafetyEvidence<>(10000,30000,5000,3,20);
    private final SafetyEvidence<Chunk> chunks=new SafetyEvidence<>(4096,15000,0,3,3);
    private final Map<Chunk,Long> quarantined=new HashMap<>();
    private final Set<Chunk> persistent=new HashSet<>(),queued=new HashSet<>();
    private final RecoveryQueue queue;
    private final UUID worldIdentity;
    NativeDefense(NativeGuard g,MinecraftServer server,NativeSettings cfg)throws Exception{
        this.g=g;this.server=server;this.cfg=cfg;
        queue=cfg.recoveryQueue.isBlank()?null:new RecoveryQueue(cfg.recoveryQueue);
        worldIdentity=queue==null?null:UUID.fromString(cfg.recoveryIdentity);
        if(queue!=null)for(var p:queue.pending())if(p.identity().equals(worldIdentity)&&p.world().equals(cfg.recoveryWorld))
            persistent.add(new Chunk(server.overworld(),p.x(),p.z()));
    }
    void pulse()throws Exception{if(queue!=null)queue.heartbeat();}
    private Chunk chunk(ServerLevel level,BlockPos p){return new Chunk(level,p.getX()>>4,p.getZ()>>4);}
    private boolean isolated(Chunk k,long now){return persistent.contains(k)||(cfg.securityEnforce&&quarantined.getOrDefault(k,0L)>now);}
    private void audit(String type,String subject,String location,String detail,long now){
        if(incidents.hit(type+":"+subject+":"+location,now,30000,1)==WindowLimiter.Result.ALLOW)g.incident(type,subject,location,detail);
    }
    private void denied(ServerPlayer p,String type){
        if(!cfg.securityEnforce||cfg.admins.contains(p.getUUID()))return;
        UUID id=p.getUUID();
        var r=abuse.hit(id,type,System.currentTimeMillis(),cfg.autoBan);
        if(r==SafetyEvidence.Result.FIRST)g.notice(p,"伺服器安全限流已啟動；持續跨類別濫用可能封鎖。");
        if(r==SafetyEvidence.Result.READY&&!g.persistVerifiedBan(id,"native-local-policy","Repeated directly denied command and block actions after warning; not inferred malicious intent"))abuse.clear(id);
    }
    boolean allowCommand(ServerPlayer p,String command){
        if(g.isBanned(p.getUUID()))return false;
        String root=command.stripLeading().split(" ",2)[0].toLowerCase(Locale.ROOT);
        if(root.equals("cg")||root.equals("chatguard"))return true; // own command gate is separately limited
        var r=commands.hit(p.getUUID(),System.currentTimeMillis(),10000,cfg.commandLimit);
        if(r==WindowLimiter.Result.ALLOW)return true;
        long now=System.currentTimeMillis();
        if(r==WindowLimiter.Result.LIMIT)denied(p,"COMMAND_RATE");
        audit("COMMAND_RATE",r==WindowLimiter.Result.LIMIT?p.getUUID().toString():"","","Command rate limit; no command content stored",now);
        return !cfg.securityEnforce;
    }
    boolean allowBlock(ServerPlayer p,Object world,BlockPos pos){
        if(g.isBanned(p.getUUID()))return false;
        long now=System.currentTimeMillis();String location=pos.toString();
        if(world instanceof ServerLevel level){Chunk k=chunk(level,pos);location=k.label();if(isolated(k,now))return false;}
        var r=blocks.hit(p.getUUID(),now,10000,cfg.breaks);
        if(r==WindowLimiter.Result.ALLOW)return true;
        if(r==WindowLimiter.Result.LIMIT)denied(p,"BLOCK_ACTION_RATE");
        audit("BLOCK_ACTION_RATE",r==WindowLimiter.Result.LIMIT?p.getUUID().toString():"",location,"Block break limit; no malicious attribution",now);
        return !cfg.securityEnforce;
    }
    boolean allowWorld(ServerLevel level,BlockPos pos,String type){
        if(!server.isSameThread())return true; // worldgen/IO thread is not a player action
        Chunk k=chunk(level,pos);long now=System.currentTimeMillis();
        boolean isSpawn=type.equals("ENTITY_SPAWN_RATE");
        var r=(isSpawn?spawn:neighbors).hit(k,now,1000,isSpawn?cfg.spawnLimit:cfg.neighborLimit);
        if(r==WindowLimiter.Result.LIMIT){
            audit(type,"",k.label(),"Independent local activity threshold exceeded",now);
            if(cfg.securityEnforce){
                if(quarantined.size()>=4096)quarantined.entrySet().removeIf(e->e.getValue()<=now);
                if(quarantined.size()<4096||quarantined.containsKey(k))quarantined.put(k,now+cfg.quarantineSeconds*1000L);
                boolean eligible=cfg.autoChunk&&queue!=null&&level==server.overworld()&&cfg.recoveryScope.allows(cfg.recoveryWorld,k.x,k.z)&&server.getAverageTickTimeNanos()>=cfg.minMspt*1_000_000L;
                if(chunks.hit(k,type,now,eligible)==SafetyEvidence.Result.READY)request(k,"CORROBORATED","Repeated independent chunk activity limits with elevated tick time");
            }
        }
        return !isolated(k,now)&&(r==WindowLimiter.Result.ALLOW||!cfg.securityEnforce);
    }
    void confirmChunk(int x,int z,String evidence){
        if(!cfg.securityEnforce||queue==null)throw new IllegalStateException("Native recovery is not enabled");
        if(Math.abs((long)x)>1875000||Math.abs((long)z)>1875000)throw new IllegalArgumentException("Invalid chunk");
        if(!cfg.recoveryScope.allows(cfg.recoveryWorld,x,z))throw new IllegalArgumentException("Chunk is outside recovery allowlist or protected");
        request(new Chunk(server.overworld(),x,z),"CONFIRMED",evidence);
    }
    private void request(Chunk k,String kind,String evidence){
        if(queue==null||k.level!=server.overworld()||!cfg.recoveryScope.allows(cfg.recoveryWorld,k.x,k.z)||queued.size()>=128||persistent.contains(k)||!queued.add(k))return;
        long now=System.currentTimeMillis();
        if(quarantined.size()<4096||quarantined.containsKey(k))quarantined.put(k,now+cfg.quarantineSeconds*1000L);
        for(ServerPlayer p:List.copyOf(server.getPlayerList().getPlayers())){
            if(k.level.players().contains(p)&&chunk(k.level,p.blockPosition()).equals(k))p.connection.disconnect(Component.literal("ChatGuard：區塊安全隔離，請稍後再登入。"));
        }
        boolean accepted=g.queueRepair(queue,cfg.recoveryWorld,worldIdentity,k.x,k.z,kind,evidence,
            ()->{persistent.add(k);queued.remove(k);},()->queued.remove(k));
        if(!accepted)queued.remove(k);
    }
}
