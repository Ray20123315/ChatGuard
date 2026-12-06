package tw.chatguard.core;

import java.nio.file.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static tw.chatguard.core.Policy.*;

/** Trusted single-host deployment. Never use SQLite WAL on a network filesystem. */
public final class NetworkSession implements AutoCloseable {
    public static final long NODE_TTL=15_000, CHAT_TTL=30_000;
    private final Store store;
    private final String node,owner=UUID.randomUUID().toString(),fingerprint;
    private volatile long lastOk=Long.MIN_VALUE;
    private volatile boolean closed;
    public static Path database(Path local,String shared)throws java.io.IOException {
        if(shared==null||shared.isBlank())return local;
        Path path=Path.of(shared);
        if(!path.isAbsolute()||!path.normalize().equals(path)||path.getParent()==null)
            throw new IllegalArgumentException("Shared database requires a normalized absolute path");
        Path parent=path.getParent().toRealPath();
        if(!Files.isDirectory(parent)||Files.isSymbolicLink(path))throw new IllegalArgumentException("Invalid shared database path");
        String fs=Files.getFileStore(parent).type().toLowerCase(Locale.ROOT);
        if(fs.contains("nfs")||fs.contains("cifs")||fs.contains("smb")||fs.contains("sshfs")||fs.contains("ceph")||fs.contains("fuse"))
            throw new IllegalArgumentException("Network/FUSE filesystem unsupported for shared SQLite");
        return parent.resolve(path.getFileName());
    }
    public static String fingerprint(Mode mode,String version,List<String> terms,
            Map<Category,Integer> points,Map<Integer,Integer> thresholds,int cap,int chatDays,int caseDays,int securityDays,
            String prompt,String reviewPrompt){
        StringBuilder b=new StringBuilder();
        for(String s:List.of("chatguard-network-v1",mode.name(),version,String.valueOf(cap),
                String.valueOf(chatDays),String.valueOf(caseDays),String.valueOf(securityDays),prompt,reviewPrompt))
            add(b,s);
        terms.forEach(s->add(b,s));
        for(Category c:Category.values())add(b,c.name()+":"+points.get(c));
        new TreeMap<>(thresholds).forEach((k,v)->add(b,k+":"+v));
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b.toString().getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static void add(StringBuilder b,String s){b.append(s.length()).append(':').append(s).append(';');}
    public NetworkSession(Store store,String node,String fingerprint)throws Exception{
        if(node==null||!node.matches("[A-Za-z0-9_.-]{1,64}"))throw new IllegalArgumentException("invalid network server-id");
        this.store=store;this.node=node;this.fingerprint=fingerprint;
        if(!store.registerNode(node,owner,fingerprint,System.currentTimeMillis()))throw new IllegalStateException("duplicate live server-id");
        lastOk=System.nanoTime();
    }
    public synchronized void pulse()throws Exception{
        if(closed)return;
        if(!store.heartbeatNode(node,owner,System.currentTimeMillis())){
            if(!store.registerNode(node,owner,fingerprint,System.currentTimeMillis())){
                lastOk=Long.MIN_VALUE;throw new IllegalStateException("server-id lease lost");
            }
        }
        lastOk=System.nanoTime();
    }
    public boolean healthy(){
        long t=lastOk;return !closed&&t!=Long.MIN_VALUE&&System.nanoTime()-t<TimeUnit.SECONDS.toNanos(8);
    }
    public String node(){return node;}
    public String tryChat(String player)throws Exception{
        if(!healthy())return null;
        String token=owner+":"+UUID.randomUUID();
        return store.acquireChatLease(player,token,System.currentTimeMillis())?token:null;
    }
    public void releaseChat(String player,String token)throws Exception{if(token!=null)store.releaseChatLease(player,token);}
    @Override public synchronized void close()throws Exception{closed=true;store.releaseNode(node,owner);}
}
