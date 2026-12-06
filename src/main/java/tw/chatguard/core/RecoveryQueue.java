package tw.chatguard.core;

import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** Trusted local queue only. The offline engine independently validates world and area authorization. */
public final class RecoveryQueue {
    public record Pending(UUID id,String world,UUID identity,int x,int z){}
    private final Path dir;
    public RecoveryQueue(String path)throws java.io.IOException{
        Path p=Path.of(path);
        if(!p.isAbsolute()||!p.normalize().equals(p)||!Files.isDirectory(p)||!p.toRealPath().equals(p))
            throw new IllegalArgumentException("Recovery queue must be an existing absolute local directory without symlinks");
        dir=p;
        String fs=Files.getFileStore(p).type().toLowerCase(Locale.ROOT);
        if(fs.contains("nfs")||fs.contains("cifs")||fs.contains("smb")||fs.contains("fuse"))throw new IllegalArgumentException("local recovery queue required");
    }
    public synchronized void heartbeat()throws java.io.IOException{
        Path temp=Files.createTempFile(dir,".heartbeat-",".tmp");
        try{Files.writeString(temp,Long.toString(System.currentTimeMillis())+"\n",StandardCharsets.US_ASCII,WRITE,TRUNCATE_EXISTING);Files.move(temp,dir.resolve("heartbeat"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(temp);}
    }
    private static void validate(String world,UUID identity,int x,int z){
        if(world==null||!world.matches("[A-Za-z0-9_.-]{1,64}")||world.equals(".")||world.equals("..")||identity==null||Math.abs((long)x)>1875000||Math.abs((long)z)>1875000)
            throw new IllegalArgumentException("invalid recovery target");
    }
    public synchronized List<Pending> pending()throws java.io.IOException{
        List<Pending> out=new ArrayList<>();
        try(var files=Files.newDirectoryStream(dir,"*.job")){
            for(Path p:files){
                if(out.size()>=1000||Files.isSymbolicLink(p)||!Files.isRegularFile(p)||Files.size(p)>8192)throw new IllegalStateException("invalid/full recovery queue");
                Map<String,String> m=new HashMap<>();
                for(String line:Files.readAllLines(p,StandardCharsets.US_ASCII)){
                    int at=line.indexOf('=');
                    if(at<1||m.putIfAbsent(line.substring(0,at),line.substring(at+1))!=null)throw new IllegalStateException("bad recovery request");
                }
                if(!m.keySet().equals(Set.of("id","world","identity","x","z","kind","evidence","created","mode","parent")))throw new IllegalStateException("bad request schema");
                UUID id=UUID.fromString(m.get("id")),identity=UUID.fromString(m.get("identity"));
                int x=Integer.parseInt(m.get("x")),z=Integer.parseInt(m.get("z"));
                validate(m.get("world"),identity,x,z);
                if(!p.getFileName().toString().equals(id+".job"))throw new IllegalStateException("request ID mismatch");
                out.add(new Pending(id,m.get("world"),identity,x,z));
            }
        }
        return List.copyOf(out);
    }
    public synchronized Pending enqueue(String world,UUID identity,int x,int z,String kind,String evidence)throws java.io.IOException{
        validate(world,identity,x,z);
        if(!Set.of("CONFIRMED","CORROBORATED").contains(kind)||evidence==null||evidence.isBlank()||evidence.length()>2048)throw new IllegalArgumentException("invalid recovery evidence");
        List<Pending> pending=pending();
        for(Pending p:pending)if(p.world.equals(world)&&p.identity.equals(identity)&&p.x==x&&p.z==z)return p;
        if(pending.size()>=1000)throw new IllegalStateException("recovery queue full");
        UUID id=UUID.randomUUID();
        String encoded=Base64.getUrlEncoder().withoutPadding().encodeToString(evidence.getBytes(StandardCharsets.UTF_8));
        if(encoded.length()>4096)throw new IllegalArgumentException("encoded evidence too long");
        String body="id="+id+"\nworld="+world+"\nidentity="+identity+"\nx="+x+"\nz="+z+"\nkind="+kind+"\nevidence="+encoded+"\ncreated="+System.currentTimeMillis()+"\nmode=repair\nparent=\n";
        Path temp=Files.createTempFile(dir,".chatguard-",".tmp");
        try{
            try(FileChannel c=FileChannel.open(temp,WRITE,TRUNCATE_EXISTING)){
                ByteBuffer b=StandardCharsets.US_ASCII.encode(body);while(b.hasRemaining())c.write(b);c.force(true);
            }
            Files.move(temp,dir.resolve(id+".job"),StandardCopyOption.ATOMIC_MOVE);
            try(FileChannel c=FileChannel.open(dir,READ)){c.force(true);}
        }finally{Files.deleteIfExists(temp);}
        return new Pending(id,world,identity,x,z);
    }
}
