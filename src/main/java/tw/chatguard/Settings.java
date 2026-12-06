package tw.chatguard;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import java.util.*;
import java.util.regex.Pattern;
import static tw.chatguard.core.Policy.*;
final class Settings {
    final Mode mode;final String termsVersion;final List<String> terms;final NavigableMap<Integer,Integer> thresholds;final Map<Category,Integer> points;
    final List<Pattern> local;final int timeout,concurrency,maxLength,minInterval,dailyCap,chatDays,caseDays,securityDays;
    final AiClient.Provider primary,review;
    Settings(FileConfiguration c){
        mode=Mode.valueOf(c.getString("mode","OBSERVE"));termsVersion=c.getString("terms-version","1");terms=List.copyOf(c.getStringList("terms"));if(termsVersion.isBlank()||terms.isEmpty()||terms.size()>36)throw new IllegalArgumentException("terms required (max 36 lines)");
        timeout=range(c,"moderation.total-timeout-ms",4500,500,10000);concurrency=range(c,"moderation.max-concurrent",8,1,64);maxLength=range(c,"moderation.max-message-length",512,32,2048);minInterval=range(c,"moderation.min-chat-interval-ms",700,100,10000);dailyCap=range(c,"moderation.daily-request-limit",5000,1,1000000);
        chatDays=range(c,"retention.chat-days",7,1,90);caseDays=range(c,"retention.case-days",30,21,365);securityDays=range(c,"retention.security-days",90,7,365);
        EnumMap<Category,Integer> map=new EnumMap<>(Category.class);for(Category cat:Category.values())map.put(cat,range(c,"points."+cat.name(),1,1,20));points=Map.copyOf(map);
        TreeMap<Integer,Integer> t=new TreeMap<>();ConfigurationSection sec=c.getConfigurationSection("punishments");if(sec==null)throw new IllegalArgumentException("punishments missing");for(String key:sec.getKeys(false)){int n=Integer.parseInt(key),m=sec.getInt(key);if(n<1||n>1000||m<1||m>10080)throw new IllegalArgumentException("invalid threshold");t.put(n,m);}if(t.isEmpty())throw new IllegalArgumentException("empty punishments");thresholds=Collections.unmodifiableNavigableMap(t);
        local=c.getStringList("moderation.local-deny-patterns").stream().map(x->Pattern.compile(x,Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE)).toList();primary=provider(c,"moderation.primary");review=provider(c,"moderation.review");
        if(mode!=Mode.OBSERVE&&!primary.model().isBlank()&&primary.model().equalsIgnoreCase(review.model()))throw new IllegalArgumentException("strict review requires a different configured model");
    }
    static int range(FileConfiguration c,String key,int def,int min,int max){int v=c.getInt(key,def);if(v<min||v>max)throw new IllegalArgumentException("out of range: "+key);return v;}
    private static AiClient.Provider provider(FileConfiguration c,String path){return new AiClient.Provider(c.getString(path+".type","OPENAI_COMPATIBLE"),c.getString(path+".endpoint",""),c.getString(path+".model",""),c.getString(path+".key-env",""),c.getDouble(path+".input-usd-per-million",0),c.getDouble(path+".output-usd-per-million",0),c.getString(path+".output-limit-field","max_completion_tokens"),range(c,path+".max-output-tokens",128,32,2048),c.getString(path+".extra-auth-header",""),c.getString(path+".extra-auth-env",""));}
}
