package tw.chatguard.core;
import java.util.*;

/** Independent explicit chunk allowlist and denylist, evaluated before publishing a repair job. */
public final class RecoveryScope {
    public record Rect(String world,int minX,int minZ,int maxX,int maxZ) {
        public Rect {
            if(world==null||!world.matches("[A-Za-z0-9_.-]{1,64}")||minX>maxX||minZ>maxZ||
               Math.abs((long)minX)>1875000||Math.abs((long)maxX)>1875000||
               Math.abs((long)minZ)>1875000||Math.abs((long)maxZ)>1875000)throw new IllegalArgumentException("invalid chunk rectangle");
        }
        boolean matches(String world,int x,int z){return this.world.equals(world)&&x>=minX&&x<=maxX&&z>=minZ&&z<=maxZ;}
    }
    private final List<Rect> allow,protect;
    public RecoveryScope(Collection<String> allow,Collection<String> protect){this.allow=parse(allow);this.protect=parse(protect);}
    private static List<Rect> parse(Collection<String> values){
        if(values.size()>256)throw new IllegalArgumentException("too many repair rectangles");
        List<Rect> out=new ArrayList<>();
        for(String value:values){
            if(value.isBlank())continue;
            String[] a=value.split(":",-1);if(a.length!=2)throw new IllegalArgumentException("expected world:x1,z1,x2,z2");
            String[] b=a[1].split(",",-1);if(b.length!=4)throw new IllegalArgumentException("invalid repair rectangle");
            out.add(new Rect(a[0],Integer.parseInt(b[0]),Integer.parseInt(b[1]),Integer.parseInt(b[2]),Integer.parseInt(b[3])));
        }
        return List.copyOf(out);
    }
    public boolean allows(String world,int x,int z){return allow.stream().anyMatch(r->r.matches(world,x,z))&&protect.stream().noneMatch(r->r.matches(world,x,z));}
}
