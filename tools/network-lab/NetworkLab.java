import com.google.gson.Gson;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.*;

/** JVM contract probe for an existing synthetic v1 lab ONLY.
 * Not on any plugin source path. It accepts no player, proxy, or HTTP traffic.
 */
final class NetworkLab {
    static final int APP_ID = 0x4e434c42;
    static final Gson JSON = new Gson();
    static final Set<String> IDS = Set.of("sim:alice", "sim:bob", "sim:cora");
    static final Map<String,String> NODES = Map.of(
        "lobby-a","lobby","survival-a","survival","survival-b","survival",
        "extraction-a","extraction","extraction-b","extraction");
    static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
    static String slug(String s) {
        require(s != null && s.length() <= 48 && s.matches("[a-z][a-z0-9-]*"), "invalid fixture ID");
        return s;
    }
    static String identity(String s) {
        require(s != null && IDS.contains(s), "unknown synthetic identity");
        return s;
    }
    static String realm(String r) {
        require("survival".equals(r) || "extraction".equals(r), "invalid realm");
        return r;
    }
    static PreparedStatement ps(Connection c, String sql, String... args) throws SQLException {
        var p = c.prepareStatement(sql);
        try {
            for (int i=0;i<args.length;i++) p.setString(i+1,args[i]);
            return p;
        } catch (SQLException e) { p.close(); throw e; }
    }
    static String[] first(Connection c, String sql, String... args) throws SQLException {
        try (var p=ps(c,sql,args); var r=p.executeQuery()) {
            if (!r.next()) return null;
            var vals=new String[r.getMetaData().getColumnCount()];
            for (int i=0;i<vals.length;i++) vals[i]=r.getString(i+1);
            return vals;
        }
    }
    static int update(Connection c, String sql, String... args) throws SQLException {
        try (var p=ps(c,sql,args)) { return p.executeUpdate(); }
    }
    static void exec(Connection c,String sql) throws SQLException {
        try (var s=c.createStatement()) { s.execute(sql); }
    }
    static Connection connect(Path file) throws SQLException {
        require(Files.isRegularFile(file),"lab file missing");
        var uri = file.toAbsolutePath().normalize().toUri().toASCIIString();
        var c=DriverManager.getConnection("jdbc:sqlite:"+uri+"?mode=rw");
        try {
            require(Integer.toString(APP_ID).equals(first(c,"PRAGMA application_id")[0])
                && "1".equals(first(c,"PRAGMA user_version")[0]), "not an isolated lab v1 database");
            require("delete".equalsIgnoreCase(first(c,"PRAGMA journal_mode")[0]), "rollback journal required");
            exec(c,"PRAGMA foreign_keys=ON"); exec(c,"PRAGMA synchronous=FULL"); exec(c,"PRAGMA busy_timeout=4000");
            return c;
        } catch (SQLException | RuntimeException e) { c.close(); throw e; }
    }
    @FunctionalInterface interface Tx<T> { T run() throws SQLException; }
    static <T> T write(Connection c, Tx<T> op) throws SQLException {
        exec(c,"BEGIN IMMEDIATE");
        try {
            T value=op.run();
            exec(c,"COMMIT");
            return value;
        } catch (SQLException | RuntimeException e) { exec(c,"ROLLBACK"); throw e; }
    }
    static boolean allows(Path db,String who,String resolvedNode) {
        if (!IDS.contains(who) || !NODES.containsKey(resolvedNode)) return false;
        try (var c=connect(db)) {
            return "1".equals(first(c,"SELECT EXISTS(SELECT 1 FROM identities WHERE id=?) AND NOT EXISTS("
                +"SELECT 1 FROM cases WHERE owner=? AND realm=? AND revoked=0)",who,who,NODES.get(resolvedNode))[0]);
        } catch (SQLException | IllegalArgumentException ignored) { return false; }
    }
    static boolean issue(Connection c,String id,String who,String scope) throws SQLException {
        slug(id); identity(who); realm(scope);
        return write(c,()->{
            var old=first(c,"SELECT owner,realm FROM cases WHERE id=?",id);
            if (old!=null) {
                require(old[0].equals(who) && old[1].equals(scope),"case ID conflict");
                return false;
            }
            return update(c,"INSERT INTO cases(id,owner,realm) VALUES(?,?,?)",id,who,scope)==1;
        });
    }
    static boolean revoke(Connection c,String id,String scope) throws SQLException {
        slug(id); realm(scope);
        return write(c,()->{
            require(first(c,"SELECT 1 FROM cases WHERE id=? AND realm=?",id,scope)!=null,"unknown scoped case");
            return update(c,"UPDATE cases SET revoked=1 WHERE id=? AND realm=? AND revoked=0",id,scope)>0;
        });
    }
    static String settle(Connection c,String cmd,String game,String outcome,List<String> survivors) throws SQLException {
        slug(cmd); slug(game);
        require("CANCEL".equals(outcome)||"EXTRACT".equals(outcome),"unknown outcome");
        require(survivors.size()<=IDS.size(),"too many survivors");
        var winners=new TreeSet<String>();
        for (String s:survivors) require(winners.add(identity(s)),"duplicate survivor");
        require(!outcome.equals("CANCEL")||winners.isEmpty(),"cancel cannot include survivors");
        String payload=JSON.toJson(List.of(outcome,winners));
        return write(c,()->{
            var match=first(c,"SELECT manifest,settlement,receipt FROM matches WHERE id=?",game);
            require(match!=null,"unknown match");
            var obj=JsonParser.parseString(match[0]).getAsJsonObject();
            require(obj.size()>0 && obj.size()<=64, "invalid fixture manifest size");
            var manifest=new TreeMap<String,String>();
            for (var entry:obj.entrySet()) {
                var value=entry.getValue();
                require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(),"invalid manifest owner");
                manifest.put(slug(entry.getKey()),identity(value.getAsString()));
            }
            require(manifest.values().containsAll(winners),"unknown match participant");
            var old=first(c,"SELECT match_id,payload FROM commands WHERE id=?",cmd);
            require(old==null || (old[0].equals(game) && old[1].equals(payload)),"command conflict");
            require(match[1]==null || match[1].equals(payload),"finalized with different outcome");
            if (old==null) update(c,"INSERT INTO commands(id,match_id,payload) VALUES(?,?,?)",cmd,game,payload);
            if (match[1]!=null) return match[2];
            var returned=new ArrayList<String>(); var sunk=new ArrayList<String>();
            for (var entry:manifest.entrySet()) {
                boolean back=outcome.equals("CANCEL") || winners.contains(entry.getValue());
                (back?returned:sunk).add(entry.getKey());
                require(update(c,"UPDATE items SET state=?,locked_match=NULL WHERE id=? AND owner=? "
                    +"AND realm='extraction' AND state='ESCROW' AND locked_match=?",
                    back?"STASH":"SINK",entry.getKey(),entry.getValue(),game)==1,"escrow mismatch");
            }
            var result=new TreeMap<String,Object>();
            result.put("match",game); result.put("outcome",outcome); result.put("survivors",winners);
            result.put("returned",returned); result.put("sunk",sunk);
            var receipt=JSON.toJson(result);
            require(update(c,"UPDATE matches SET settlement=?,receipt=? WHERE id=? AND settlement IS NULL",
                           payload,receipt,game)==1,"lost match");
            return receipt;
        });
    }
    public static void main(String[] a) {
        try {
            require(a.length>=2,"expected DB and operation");
            Path db=Path.of(a[0]);
            if ("route".equals(a[1])) {
                require(a.length==4,"route: identity node");
                System.out.println(allows(db,a[2],a[3])); return;
            }
            try (var c=connect(db)) {
                switch(a[1]) {
                    case "issue" -> { require(a.length==5,"issue: case identity realm"); System.out.println(issue(c,a[2],a[3],a[4])); }
                    case "revoke" -> { require(a.length==4,"revoke: case realm"); System.out.println(revoke(c,a[2],a[3])); }
                    case "settle" -> { require(a.length>=5 && a.length<=8,"settle: command match outcome [survivors]");
                        System.out.println(settle(c,a[2],a[3],a[4],Arrays.asList(a).subList(5,a.length))); }
                    default -> throw new IllegalArgumentException("unknown operation");
                }
            }
        } catch (RuntimeException | SQLException e) {
            System.err.println("REJECTED: "+e.getClass().getSimpleName()); System.exit(2);
        }
    }
}
