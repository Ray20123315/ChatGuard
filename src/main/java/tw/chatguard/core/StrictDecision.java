package tw.chatguard.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static tw.chatguard.core.Policy.*;

/** Deliberately accepts only the exact enum schema, without duplicate keys, escapes or commentary. */
public final class StrictDecision {
    private static final String WS="[ \\t\\r\\n]*";
    private static final String D="\"decision\""+WS+":"+WS;
    private static final String C="\"category\""+WS+":"+WS+"\"([A-Z]+)\"";
    private static final Pattern SIMPLE=Pattern.compile("\\A"+WS+"\\{"+WS+D+"\"(ALLOW|REVIEW)\""+WS+"\\}"+WS+"\\z");
    private static final Pattern BLOCK=Pattern.compile("\\A"+WS+"\\{"+WS+D+"\"BLOCK\""+WS+","+WS+C+WS+"\\}"+WS+"\\z");
    private static final Pattern REVERSED=Pattern.compile("\\A"+WS+"\\{"+WS+C+WS+","+WS+D+"\"BLOCK\""+WS+"\\}"+WS+"\\z");
    private StrictDecision(){}
    public static Decision parse(String text){
        if(text==null||text.length()>512)return Decision.of(Verdict.UNAVAILABLE);
        Matcher m=SIMPLE.matcher(text);if(m.matches())return Decision.of(Verdict.valueOf(m.group(1)));
        m=BLOCK.matcher(text);if(!m.matches())m=REVERSED.matcher(text);
        if(m.matches())try{return new Decision(Verdict.BLOCK,Category.valueOf(m.group(1)));}catch(IllegalArgumentException ignored){}
        return Decision.of(Verdict.UNAVAILABLE);
    }
}
