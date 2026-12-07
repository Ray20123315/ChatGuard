package tw.chatguard;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static tw.chatguard.core.Policy.*;

final class NativeSettings {
    static final List<String> TERMS=List.of(
        "禁止現實政治、色情、侮辱、挑釁、引戰、歧視、恐嚇及公開他人個資。",
        "禁止洗頻、廣告、惡意破壞伺服器及製作卡服設施。",
        "聊天可能交由第三方 AI 審查；伺服器保存必要紀錄供管理及申訴。",
        "違規可能被攔截、警告、禁言；經確認的攻擊可能被封鎖。",
        "危害設施可能被隔離及修復；玩家可檢舉及申訴。",
        "不同意者仍可查看規則及使用申訴，但不能發言。"
    );
    final Properties p=new Properties();
    final Mode mode;
    final String version,sharedDb,serverId;
    final Set<UUID> admins;
    final Map<Category,Integer> points;
    final NavigableMap<Integer,Integer> thresholds;
    final int timeout, concurrent, maxLength, minInterval, dailyCap, chatDays, caseDays, securityDays, breaks;
    final boolean securityEnforce,webEnabled,autoBan,autoChunk;
    final int commandLimit,spawnLimit,neighborLimit,minMspt,quarantineSeconds;
    final String recoveryQueue,recoveryWorld,recoveryIdentity;
    final tw.chatguard.core.RecoveryScope recoveryScope;
    final int webPort;
    final String webTokenEnv;
    final List<String> local;
    final AiClient.Provider primary, review;
    final boolean itemsEnabled,itemsAutoBan;
    final tw.chatguard.core.IllegalItemPolicy itemPolicy;

    NativeSettings(Path path) throws IOException {
        try(var in=Files.newBufferedReader(path,StandardCharsets.UTF_8)){p.load(in);}
        mode=Mode.valueOf(s("mode","OBSERVE"));
        version=s("terms.version","1");sharedDb=s("network.shared-db","");serverId=s("network.server-id","");
        if(!version.matches("[A-Za-z0-9._-]{1,32}"))throw new IllegalArgumentException("invalid terms.version");
        Set<UUID> a=new HashSet<>();
        for(String id:s("admin.uuids","").split(","))if(!id.isBlank())a.add(UUID.fromString(id.trim()));
        admins=Set.copyOf(a);
        timeout=n("timeout.ms",4500,500,10000); concurrent=n("concurrency",8,1,32);
        maxLength=n("chat.max-length",512,32,2048);minInterval=n("chat.min-interval-ms",700,100,10000);
        dailyCap=n("api.daily-request-limit",5000,1,1000000);
        chatDays=n("retention.chat-days",7,1,90);caseDays=n("retention.case-days",30,21,365);securityDays=n("retention.security-days",90,7,365);
        itemsEnabled=Boolean.parseBoolean(s("items.enabled","false"));
        itemsAutoBan=Boolean.parseBoolean(s("items.auto-ban-creation","true"));
        itemPolicy=new tw.chatguard.core.IllegalItemPolicy(Arrays.asList(s("items.forbidden-ids",String.join(",",tw.chatguard.core.IllegalItemPolicy.DEFAULT_FORBIDDEN)).split(",")),Arrays.asList(s("items.exempt-ids","").split(",")),Boolean.parseBoolean(s("items.check-stack-size","true")),Boolean.parseBoolean(s("items.check-enchantment-level","true")));
        securityEnforce=Boolean.parseBoolean(s("security.enforce","false"));breaks=n("security.breaks-per-10s",120,10,10000);
        commandLimit=n("security.commands-per-10s",30,5,1000);
        spawnLimit=n("security.spawn-per-chunk-per-second",100,10,10000);
        neighborLimit=n("security.neighbor-per-chunk-per-second",800,100,100000);
        quarantineSeconds=n("security.quarantine-seconds",120,10,600);
        minMspt=n("security.recovery.min-mspt",75,55,10000);
        autoBan=Boolean.parseBoolean(s("security.auto-ban-confirmed-abuse","false"));
        autoChunk=Boolean.parseBoolean(s("security.recovery.auto-queue-corroborated","false"));
        recoveryQueue=s("security.recovery.queue","");recoveryWorld=s("security.recovery.overworld-key","");
        recoveryIdentity=s("security.recovery.overworld-identity","");
        recoveryScope=new tw.chatguard.core.RecoveryScope(Arrays.asList(s("security.recovery.allow-rectangles","").split(";")),Arrays.asList(s("security.recovery.protect-rectangles","").split(";")));
        if(!recoveryQueue.isBlank()){if(!recoveryWorld.matches("[A-Za-z0-9_.-]{1,64}"))throw new IllegalArgumentException("recovery world key required");UUID.fromString(recoveryIdentity);}
        webEnabled=Boolean.parseBoolean(s("web.enabled","false"));webPort=n("web.port",8765,1024,65535);
        webTokenEnv=s("web.token-env","AI_CHATGUARD_WEB_TOKEN");
        List<String> words=new ArrayList<>();
        for(String key:p.stringPropertyNames())if(key.startsWith("local-deny.")){
            String value=normalize(s(key,""));if(value.isBlank()||value.length()>256)throw new IllegalArgumentException("invalid local deny literal");
            words.add(value);
        }
        if(words.size()>128)throw new IllegalArgumentException("too many local deny rules");
        local=List.copyOf(words);
        EnumMap<Category,Integer> m=new EnumMap<>(Category.class);
        for(Category c:Category.values())m.put(c,n("points."+c.name(),switch(c){case POLITICS,SPAM->1;case INSULT,PROVOCATION,FLAMEBAIT->2;case SEXUAL,DISCRIMINATION->3;case THREAT,DOXXING->5;},1,20));
        points=Map.copyOf(m);TreeMap<Integer,Integer> t=new TreeMap<>();
        for(String k:p.stringPropertyNames())if(k.startsWith("punishments.")){
            int threshold=Integer.parseInt(k.substring("punishments.".length()));
            if(threshold<1||threshold>1000)throw new IllegalArgumentException("invalid punishment threshold");
            t.put(threshold,n(k,0,1,10080));
        }
        if(t.isEmpty())throw new IllegalArgumentException("punishments missing");
        thresholds=Collections.unmodifiableNavigableMap(t);
        primary=provider("primary");review=provider("review");
        if(mode!=Mode.OBSERVE&&!primary.model().isBlank()&&primary.model().equalsIgnoreCase(review.model()))
            throw new IllegalArgumentException("strict review requires a distinct model");
    }
    private static String normalize(String value){return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);}
    boolean localDenied(String text){String n=normalize(text);return local.stream().anyMatch(n::contains);}
    private String s(String k,String d){return p.getProperty(k,d).trim();}
    private int n(String k,int d,int lo,int hi){int v=Integer.parseInt(s(k,Integer.toString(d)));if(v<lo||v>hi)throw new IllegalArgumentException("out of range: "+k);return v;}
    private AiClient.Provider provider(String k){return new AiClient.Provider(s(k+".type","OPENAI_COMPATIBLE"),s(k+".endpoint",""),s(k+".model",""),s(k+".key-env",""),Double.parseDouble(s(k+".input-usd-per-million","0")),Double.parseDouble(s(k+".output-usd-per-million","0")),s(k+".output-limit-field","max_completion_tokens"),n(k+".max-output-tokens",128,32,2048),s(k+".extra-auth-header",""),s(k+".extra-auth-env",""));}
}
