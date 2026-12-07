package tw.chatguard.core;

import java.util.*;

/** Explicit survival policy, not a proof of all vanilla obtainability. */
public final class IllegalItemPolicy {
    public static final List<String> DEFAULT_FORBIDDEN=List.of(
        "minecraft:command_block","minecraft:chain_command_block","minecraft:repeating_command_block",
        "minecraft:command_block_minecart","minecraft:structure_block","minecraft:structure_void",
        "minecraft:jigsaw","minecraft:barrier","minecraft:debug_stick","minecraft:light","minecraft:bedrock");
    private final Set<String> forbidden,exempt;
    private final boolean checkStack,checkEnchant;
    public IllegalItemPolicy(Collection<String> forbidden,Collection<String> exempt,boolean checkStack,boolean checkEnchant){
        this.forbidden=ids(forbidden);this.exempt=ids(exempt);this.checkStack=checkStack;this.checkEnchant=checkEnchant;
    }
    private static Set<String> ids(Collection<String> values){
        if(values.size()>1024)throw new IllegalArgumentException("too many item IDs");
        Set<String> out=new HashSet<>();
        for(String raw:values){String id=raw.trim();if(id.isEmpty())continue;
            if(!id.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")||id.length()>200)throw new IllegalArgumentException("invalid item ID");out.add(id);}
        return Set.copyOf(out);
    }
    public record Enchant(String id,int level,int max){}
    public String violation(String item,int count,int maxStack,Iterable<Enchant> enchants){
        if(exempt.contains(item))return null;
        if(forbidden.contains(item))return "forbidden item "+item;
        if(checkStack&&(count<1||maxStack<1||count>maxStack))return item+" count="+count+" max="+maxStack;
        if(checkEnchant)for(Enchant e:enchants)if(e.level()<1||e.level()>e.max())return item+" "+e.id()+" level="+e.level()+" max="+e.max();
        return null;
    }
    public static boolean shouldSanction(boolean enabled,boolean optedIn,boolean exempt,boolean direct,boolean held,boolean recent){
        return enabled&&optedIn&&!exempt&&direct&&!held&&!recent;
    }
}
