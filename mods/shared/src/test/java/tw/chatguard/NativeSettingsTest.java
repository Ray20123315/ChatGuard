package tw.chatguard;

import java.nio.file.*;
import java.util.*;
import static tw.chatguard.core.Policy.*;

public final class NativeSettingsTest {
    private static int checks;
    private static void check(boolean value,String name){if(!value)throw new AssertionError(name);checks++;}
    private static void rejects(Path p,String config)throws Exception{
        Files.writeString(p,config);try{new NativeSettings(p);throw new AssertionError("invalid config accepted");}
        catch(IllegalArgumentException expected){checks++;}
    }
    public static void main(String[] args)throws Exception{
        Path p=Files.createTempFile("chatguard-native-settings-",".properties");
        String original;
        try(var in=NativeSettingsTest.class.getResourceAsStream("/chatguard-native.properties")){
            if(in==null)throw new AssertionError("missing default configuration");
            original=new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
        try{
            Files.writeString(p,original);
            NativeSettings s=new NativeSettings(p);
            check(s.mode==Mode.OBSERVE,"safe default");check(s.version.equals("1"),"terms version");
            check(s.admins.isEmpty(),"no default admin");
            check(!s.primary.configured()&&!s.review.configured(),"no default external API");
            check(s.thresholds.equals(new TreeMap<>(Map.of(3,5,5,30,8,120,12,1440,16,10080))),"penalty schedule");
            check(s.points.get(Category.POLITICS)==1&&s.points.get(Category.THREAT)==5,"point weights");
            check(!s.webEnabled&&!s.securityEnforce,"optional protections initially off");
            UUID u=UUID.randomUUID();
            Files.writeString(p,original+"\nadmin.uuids="+u+"\nlocal-deny.1=BadWord\n");
            s=new NativeSettings(p);
            check(s.admins.contains(u),"exact UUID authorization");
            check(s.localDenied("ＢＡＤＷＯＲＤ")&&!s.localDenied("good word"),"normalization and local matching");
            rejects(p,original+"\nterms.version=bad version\n");
            rejects(p,original+"\nadmin.uuids=not-a-uuid\n");
            rejects(p,original+"\npunishments.3=999999\n");
            rejects(p,original+"\nweb.port=80\n");
            rejects(p,original+"\nmode=ENFORCE\nprimary.model=same\nreview.model=same\n");
            rejects(p,original+"\nprimary.endpoint=http://example.invalid/\n");
            rejects(p,original+"\nlocal-deny.1=\n");
        }finally{Files.deleteIfExists(p);}
        System.out.println("PASS: "+checks+" native configuration assertions");
    }
}
