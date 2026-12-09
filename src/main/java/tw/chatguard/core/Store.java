package tw.chatguard.core;

import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import static tw.chatguard.core.Policy.*;

/** One serialized connection, all normal calls on bounded worker/chat threads. */
public final class Store implements AutoCloseable {
    public record Message(String id,String sender,String name,String text,String status,String category,long at,Set<String> viewers,String initial,String review,String policy) {}
    public record Case(long id,String kind,String messageId,String actor,String subject,long parent,String category,int points,boolean enforce,String state,long at,String note,String text,String initial,String review,String policy) {}
    public record Incident(long id,String type,String subject,String location,String detail,long at,String state) {}
    public record Stats(long messages,long blocked,long uncertain,long pending,long requests,long errors,long inputTokens,long outputTokens,double estimatedUsd) {}
    public static final int WEB_NODE_LIMIT = 128;
    public record NetworkView(List<String> readyNodes, boolean truncated) {
        public NetworkView(List<String> readyNodes) { this(readyNodes, false); }
    }
    /** Display-only cap. Never use this subset for routing or enforcement. */
    public synchronized NetworkView dashboardNetwork(long now) throws SQLException {
        List<String> nodes=new ArrayList<>();
        try(PreparedStatement p=db.prepareStatement(
                "SELECT node FROM network_nodes WHERE expires>? ORDER BY node LIMIT ?")) {
            bind(p,now,WEB_NODE_LIMIT+1);
            try(ResultSet rows=p.executeQuery()) {
                while(rows.next()) {
                    if(nodes.size()==WEB_NODE_LIMIT) return new NetworkView(List.copyOf(nodes),true);
                    nodes.add(rows.getString(1));
                }
            }
        }
        return new NetworkView(List.copyOf(nodes), false);
    }
    public record Dashboard(long generatedAt,Stats stats,List<Case> cases,List<Case> history,List<Incident> incidents,NetworkView network) {}
    /** Bounded, transaction-consistent snapshot; no network or rendering inside the transaction. */
    public synchronized Dashboard dashboard(long now)throws SQLException{
        return tx(()->new Dashboard(now,stats(now),queue(0),history(0),incidents(),
            dashboardNetwork(now)));
    }
    private final Connection db;
    public Store(Path file) throws SQLException {
        Properties options=new Properties();
        options.setProperty("transaction_mode","IMMEDIATE");
        options.setProperty("busy_timeout","1500");
        db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath(),options);
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL"); s.execute("PRAGMA foreign_keys=ON"); s.execute("PRAGMA busy_timeout=1500");
            s.execute("CREATE TABLE IF NOT EXISTS consent(player TEXT PRIMARY KEY,version TEXT NOT NULL,at INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS messages(id TEXT PRIMARY KEY,sender TEXT NOT NULL,name TEXT NOT NULL,body TEXT NOT NULL,status TEXT NOT NULL,category TEXT,at INTEGER NOT NULL,initial_result TEXT NOT NULL,review_result TEXT NOT NULL,policy_id TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS viewers(message_id TEXT REFERENCES messages(id) ON DELETE CASCADE,viewer TEXT,PRIMARY KEY(message_id,viewer))");
            s.execute("CREATE INDEX IF NOT EXISTS viewers_by_player ON viewers(viewer,message_id)");
            s.execute("CREATE INDEX IF NOT EXISTS messages_time ON messages(at)");
            s.execute("CREATE TABLE IF NOT EXISTS cases(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,message_id TEXT NOT NULL REFERENCES messages(id),actor TEXT NOT NULL,subject TEXT NOT NULL,parent INTEGER NOT NULL DEFAULT 0,category TEXT NOT NULL,points INTEGER NOT NULL DEFAULT 0,enforce INTEGER NOT NULL DEFAULT 0,state TEXT NOT NULL,at INTEGER NOT NULL,note TEXT NOT NULL DEFAULT '')");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS unique_violation ON cases(message_id) WHERE kind='VIOLATION'");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS unique_hold ON cases(message_id) WHERE kind='HOLD'");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS unique_report ON cases(actor,message_id) WHERE kind='REPORT'");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS unique_appeal ON cases(parent) WHERE kind='APPEAL'");
            s.execute("CREATE INDEX IF NOT EXISTS cases_player ON cases(subject,kind,state,at)");
            s.execute("CREATE TABLE IF NOT EXISTS audit(id INTEGER PRIMARY KEY AUTOINCREMENT,at INTEGER NOT NULL,actor TEXT NOT NULL,action TEXT NOT NULL,ref TEXT NOT NULL,note TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS incidents(id INTEGER PRIMARY KEY AUTOINCREMENT,type TEXT NOT NULL,subject TEXT NOT NULL,location TEXT NOT NULL,detail TEXT NOT NULL,at INTEGER NOT NULL,state TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS security_bans(player TEXT PRIMARY KEY,incident INTEGER NOT NULL,reason TEXT NOT NULL,at INTEGER NOT NULL,actor TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS security_timed_bans(player TEXT PRIMARY KEY,incident INTEGER NOT NULL,reason TEXT NOT NULL,at INTEGER NOT NULL,actor TEXT NOT NULL,until_ms INTEGER NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS security_timed_expiry ON security_timed_bans(until_ms)");
            s.execute("CREATE TABLE IF NOT EXISTS usage(day TEXT PRIMARY KEY,requests INTEGER NOT NULL DEFAULT 0,errors INTEGER NOT NULL DEFAULT 0,in_tokens INTEGER NOT NULL DEFAULT 0,out_tokens INTEGER NOT NULL DEFAULT 0,usd REAL NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE IF NOT EXISTS network_policy(id INTEGER PRIMARY KEY CHECK(id=1),fingerprint TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS network_nodes(node TEXT PRIMARY KEY,owner TEXT NOT NULL,expires INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS chat_leases(player TEXT PRIMARY KEY,owner TEXT NOT NULL,expires INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS verified_security_events(source TEXT NOT NULL,event_id TEXT NOT NULL,player TEXT NOT NULL,incident INTEGER NOT NULL,PRIMARY KEY(source,event_id))");
        } catch(SQLException e) { db.close(); throw e; }
    }
    private int update(String sql,Object... args) throws SQLException {
        try (PreparedStatement p=db.prepareStatement(sql)) { bind(p,args); return p.executeUpdate(); }
    }
    private static void bind(PreparedStatement p,Object... args) throws SQLException { for(int i=0;i<args.length;i++) p.setObject(i+1,args[i]); }
    private long number(String sql,Object... args) throws SQLException {
        try (PreparedStatement p=db.prepareStatement(sql)) { bind(p,args); try(ResultSet r=p.executeQuery()) { return r.next()?r.getLong(1):0; } }
    }
    private interface Tx<T> { T call() throws SQLException; }
    private <T> T tx(Tx<T> work) throws SQLException {
        db.setAutoCommit(false);
        try { T result=work.call(); db.commit(); return result; }
        catch(SQLException|RuntimeException e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
    }
    public synchronized boolean registerNode(String node,String owner,String fingerprint,long now)throws SQLException {
        return tx(()->{
            update("INSERT OR IGNORE INTO network_policy VALUES(1,?)",fingerprint);
            if(number("SELECT count(*) FROM network_policy WHERE id=1 AND fingerprint=?",fingerprint)!=1)
                throw new IllegalStateException("Shared moderation policy mismatch");
            update("DELETE FROM network_nodes WHERE expires<=?",now);
            update("DELETE FROM chat_leases WHERE expires<=?",now);
            return update("INSERT INTO network_nodes VALUES(?,?,?) ON CONFLICT(node) DO UPDATE SET expires=excluded.expires WHERE network_nodes.owner=excluded.owner",node,owner,now+NetworkSession.NODE_TTL)==1;
        });
    }
    public synchronized boolean heartbeatNode(String node,String owner,long now)throws SQLException {
        return update("UPDATE network_nodes SET expires=? WHERE node=? AND owner=? AND expires>?",now+NetworkSession.NODE_TTL,node,owner,now)==1;
    }
    public synchronized void releaseNode(String node,String owner)throws SQLException {
        update("DELETE FROM network_nodes WHERE node=? AND owner=?",node,owner);
    }
    public synchronized Set<String> readyNodes(long now)throws SQLException {
        Set<String> out=new HashSet<>();
        try(PreparedStatement p=db.prepareStatement("SELECT node FROM network_nodes WHERE expires>?")){
            bind(p,now);try(ResultSet r=p.executeQuery()){while(r.next())out.add(r.getString(1));}
        }
        return Set.copyOf(out);
    }
    public synchronized boolean acquireChatLease(String player,String owner,long now)throws SQLException {
        return tx(()->{
            update("DELETE FROM chat_leases WHERE expires<=?",now);
            return update("INSERT OR IGNORE INTO chat_leases VALUES(?,?,?)",player,owner,now+NetworkSession.CHAT_TTL)==1;
        });
    }
    public synchronized void releaseChatLease(String player,String owner)throws SQLException{
        update("DELETE FROM chat_leases WHERE player=? AND owner=?",player,owner);
    }
    public synchronized boolean consented(String player,String version) throws SQLException { return number("SELECT count(*) FROM consent WHERE player=? AND version=?",player,version)>0; }
    public synchronized void accept(String player,String version,long at) throws SQLException {
        tx(()->{ update("INSERT INTO consent VALUES(?,?,?) ON CONFLICT(player) DO UPDATE SET version=excluded.version,at=excluded.at",player,version,at); audit0(at,player,"CONSENT",version,""); return null; });
    }
    private void insertMessage(Message m) throws SQLException {
        update("INSERT INTO messages VALUES(?,?,?,?,?,?,?,?,?,?)",m.id,m.sender,m.name,m.text,m.status,m.category,m.at,m.initial,m.review,m.policy);
        try (PreparedStatement p=db.prepareStatement("INSERT OR IGNORE INTO viewers VALUES(?,?)")) {
            for(String v:m.viewers) { bind(p,m.id,v); p.addBatch(); } p.executeBatch();
        }
    }
    public synchronized void record(Message m) throws SQLException { tx(()->{ insertMessage(m); return null; }); }
    private long violation0(String message,String subject,Category category,int points,boolean enforce,long now,String actor) throws SQLException {
        long old=number("SELECT id FROM cases WHERE kind='VIOLATION' AND message_id=?",message);
        if(old!=0) return old;
        update("INSERT INTO cases(kind,message_id,actor,subject,category,points,enforce,state,at) VALUES('VIOLATION',?,?,?,?,?,?,'ACTIVE',?)",message,actor,subject,category.name(),points,enforce?1:0,now);
        long id=number("SELECT last_insert_rowid()"); audit0(now,actor,"VIOLATION",Long.toString(id),category.name()); return id;
    }
    public synchronized long block(Message m,Category category,int points,boolean enforce,long now) throws SQLException {
        return tx(()->{ insertMessage(m); return violation0(m.id,m.sender,category,points,enforce,now,"AI"); });
    }
    public synchronized long hold(Message m,long now) throws SQLException {
        return tx(()->{insertMessage(m);update("INSERT INTO cases(kind,message_id,actor,subject,category,state,at) VALUES('HOLD',?,?,?,?,'HELD',?)",m.id,"AI",m.sender,m.category==null?"UNKNOWN":m.category,now);
            long id=number("SELECT last_insert_rowid()");audit0(now,"AI","HOLD",Long.toString(id),m.status);return id;});
    }
    public synchronized State state(String player,NavigableMap<Integer,Integer> thresholds,long now) throws SQLException {
        List<Violation> rows=new ArrayList<>();
        try(PreparedStatement p=db.prepareStatement("SELECT at,points,enforce FROM cases WHERE subject=? AND kind='VIOLATION' AND state='ACTIVE' AND at>=? ORDER BY at,id")) {
            // Include the complete previous week of the longest possible still active mute.
            long lookback=Duration.ofMinutes(thresholds.values().stream().mapToInt(Integer::intValue).max().orElse(0)).toMillis();
            bind(p,player,weekStart(now-lookback)); try(ResultSet r=p.executeQuery()){ while(r.next()) rows.add(new Violation(r.getLong(1),r.getInt(2),r.getBoolean(3))); }
        }
        return Policy.replay(rows,thresholds,now);
    }
    public synchronized List<Message> visible(String player,int limit) throws SQLException {
        List<Message> result=new ArrayList<>();
        try(PreparedStatement p=db.prepareStatement("SELECT m.* FROM messages m JOIN viewers v ON v.message_id=m.id WHERE v.viewer=? AND m.sender<>? AND m.status IN ('ALLOW','OBSERVED_BLOCK','OBSERVED_LOCAL','DISPUTED','UNAVAILABLE') ORDER BY m.at DESC LIMIT ?")){
            bind(p,player,player,limit);try(ResultSet r=p.executeQuery()){while(r.next())result.add(message(r));}
        } return result;
    }
    private Message message(ResultSet r) throws SQLException {return new Message(r.getString("id"),r.getString("sender"),r.getString("name"),r.getString("body"),r.getString("status"),r.getString("category"),r.getLong("at"),Set.of(),r.getString("initial_result"),r.getString("review_result"),r.getString("policy_id"));}
    public synchronized long report(String reporter,String message,Category category,long now) throws SQLException {
        return tx(()->{
            long previous=number("SELECT id FROM cases WHERE kind='REPORT' AND actor=? AND message_id=?",reporter,message);
            if(previous!=0)return previous;
            if(number("SELECT count(*) FROM cases WHERE kind='REPORT' AND actor=? AND at>?",reporter,now-60000)>=3) throw new IllegalArgumentException("檢舉頻率過高");
            String subject;
            try(PreparedStatement p=db.prepareStatement("SELECT m.sender FROM messages m JOIN viewers v ON v.message_id=m.id WHERE m.id=? AND v.viewer=? AND m.sender<>? AND m.status IN ('ALLOW','OBSERVED_BLOCK','OBSERVED_LOCAL','DISPUTED','UNAVAILABLE')")){
                bind(p,message,reporter,reporter);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("無可檢舉訊息");subject=r.getString(1);}
            }
            update("INSERT INTO cases(kind,message_id,actor,subject,category,state,at) VALUES('REPORT',?,?,?,?,'PENDING',?)",message,reporter,subject,category.name(),now);
            long id=number("SELECT last_insert_rowid()");audit0(now,reporter,"REPORT",Long.toString(id),category.name());return id;
        });
    }
    public synchronized long appeal(String player,long violation,long now) throws SQLException {
        return tx(()->appeal0(player,violation,now));
    }
    private long appeal0(String player,long violation,long now) throws SQLException {
        Case c=get0(violation);if(c==null||!c.subject.equals(player)||!(c.kind.equals("VIOLATION")&&c.state.equals("ACTIVE")||c.kind.equals("HOLD")&&c.state.equals("HELD")))throw new IllegalArgumentException("無可申訴案件");
        long old=number("SELECT id FROM cases WHERE kind='APPEAL' AND parent=?",violation);if(old!=0)return old;
        update("INSERT INTO cases(kind,message_id,actor,subject,parent,category,state,at) VALUES('APPEAL',?,?,?,?,?,'PENDING',?)",c.messageId,player,player,violation,c.category,now);
        long id=number("SELECT last_insert_rowid()");audit0(now,player,"APPEAL",Long.toString(id),"");return id;
    }
    /** Only called for the explicitly enabled web appeals mode. Old stores/rows need no rewrite. */
    public synchronized void enableWebAppeals() throws SQLException {
        try(Statement s=db.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS web_appeal_intake(case_id INTEGER PRIMARY KEY REFERENCES cases(id) ON DELETE CASCADE,reason TEXT NOT NULL CHECK(length(reason) BETWEEN 1 AND 240))");
        }
    }
    public static String webReason(String value) {
        if(value==null) throw new IllegalArgumentException("reason required");
        String s=value.strip();
        if(s.isEmpty() || s.length()>240 || s.codePoints().anyMatch(cp->
              (Character.isISOControl(cp) && cp!=10 && cp!=13 && cp!=9) || (cp>=0xd800 && cp<=0xdfff)))
            throw new IllegalArgumentException("invalid reason");
        return s;
    }
    public synchronized long webAppeal(UUID who,long parent,String reason,long now) throws SQLException {
        String actor=who.toString(), note=webReason(reason);
        return tx(()->{
            // No information about other people's cases is returned. Same request can be retried.
            try(PreparedStatement p=db.prepareStatement("SELECT a.id,w.reason FROM cases a LEFT JOIN web_appeal_intake w ON w.case_id=a.id WHERE a.parent=? AND a.kind='APPEAL' AND a.actor=? AND a.subject=?")){
                bind(p,parent,actor,actor);try(ResultSet r=p.executeQuery()){if(r.next()){
                    if(note.equals(r.getString(2))) return r.getLong(1);
                    throw new IllegalArgumentException("unavailable");
                }}
            }
            long id=appeal0(actor,parent,now);
            update("INSERT INTO web_appeal_intake(case_id,reason) VALUES(?,?)",id,note);
            return id;
        });
    }
    public record AppealCard(long id,long parent,String kind,String state,String category,long at,
            String reason,String decisionReason,String excerpt,boolean canDecide,String parentKind,int parentPoints,boolean parentEnforce,boolean excerptTruncated) {}
    public record AppealView(String role,List<AppealCard> cases,List<AppealCard> eligible,
            boolean casesTruncated,boolean eligibleTruncated) {}
    private static final int APPEAL_WEB_LIMIT=45;
    private List<AppealCard> webCards(String where,boolean reviewer,String actor,Object... args) throws SQLException {
        List<AppealCard> out=new ArrayList<>();
        // Project only what this view needs; no reporting player, prompt/model details or full messages.
        String sql="SELECT c.id,c.parent,c.kind,c.state,c.category,c.at,COALESCE(w.reason,''),"
            +"CASE WHEN c.kind='APPEAL' AND c.state<>'PENDING' THEN substr(c.note,1,240) ELSE '' END,"
            +"substr(m.body,1,2048),c.subject,COALESCE(parent.kind,c.kind),COALESCE(parent.points,c.points),"
            +"COALESCE(parent.enforce,c.enforce),length(m.body)>2048,"
            +"(parent.kind='VIOLATION' AND parent.state='ACTIVE' OR parent.kind='HOLD' AND parent.state='HELD')"
            +" AND parent.subject=c.subject AND parent.message_id=c.message_id "
            +"FROM cases c JOIN messages m ON m.id=c.message_id LEFT JOIN cases parent ON parent.id=c.parent "
            +"LEFT JOIN web_appeal_intake w ON w.case_id=c.id "+where+" LIMIT "+(APPEAL_WEB_LIMIT+1);
        try(PreparedStatement p=db.prepareStatement(sql)){
            bind(p,args);try(ResultSet r=p.executeQuery()){while(r.next()){
                boolean canDecide=reviewer && r.getString(3).equals("APPEAL") && r.getString(4).equals("PENDING") && !actor.equals(r.getString(10)) && !r.getBoolean(14) && r.getBoolean(15);
                out.add(new AppealCard(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),
                    r.getLong(6),r.getString(7),r.getString(8),r.getString(9),canDecide,r.getString(11),r.getInt(12),r.getBoolean(13),r.getBoolean(14)));
            }}
        }return out;
    }
    public synchronized AppealView webAppeals(UUID who,boolean reviewer) throws SQLException {
        String actor=who.toString();
        return tx(()->{
            String order=" ORDER BY (c.state='PENDING') DESC,CASE WHEN c.state='PENDING' THEN c.id END ASC,c.id DESC";
            var cases=reviewer ? webCards("WHERE c.kind='APPEAL'"+order,true,actor)
                : webCards("WHERE c.kind='APPEAL' AND c.actor=? AND c.subject=?"+order,false,actor,actor,actor);
            List<AppealCard> eligible=reviewer ? List.of() : webCards("WHERE c.subject=? AND "
                +"((c.kind='VIOLATION' AND c.state='ACTIVE') OR (c.kind='HOLD' AND c.state='HELD')) "
                +"AND NOT EXISTS(SELECT 1 FROM cases a WHERE a.kind='APPEAL' AND a.parent=c.id) ORDER BY c.id DESC",
                false,actor,actor);
            return new AppealView(reviewer?"reviewer":"player",List.copyOf(cases.subList(0,Math.min(cases.size(),APPEAL_WEB_LIMIT))),
                List.copyOf(eligible.subList(0,Math.min(eligible.size(),APPEAL_WEB_LIMIT))),cases.size()>APPEAL_WEB_LIMIT,eligible.size()>APPEAL_WEB_LIMIT);
        });
    }
    private static final String CASE_SQL="SELECT c.*,m.body,m.initial_result,m.review_result,m.policy_id FROM cases c JOIN messages m ON m.id=c.message_id ";
    private Case caseRow(ResultSet r)throws SQLException{return new Case(r.getLong("id"),r.getString("kind"),r.getString("message_id"),r.getString("actor"),r.getString("subject"),r.getLong("parent"),r.getString("category"),r.getInt("points"),r.getBoolean("enforce"),r.getString("state"),r.getLong("at"),r.getString("note"),r.getString("body"),r.getString("initial_result"),r.getString("review_result"),r.getString("policy_id"));}
    private Case get0(long id)throws SQLException{try(PreparedStatement p=db.prepareStatement(CASE_SQL+"WHERE c.id=?")){bind(p,id);try(ResultSet r=p.executeQuery()){return r.next()?caseRow(r):null;}}}
    public synchronized Case get(long id)throws SQLException{return get0(id);}
    private List<Case> cases(String sql,Object... args)throws SQLException{List<Case> out=new ArrayList<>();try(PreparedStatement p=db.prepareStatement(CASE_SQL+sql)){bind(p,args);try(ResultSet r=p.executeQuery()){while(r.next())out.add(caseRow(r));}}return out;}
    public synchronized List<Case> mine(String player,int offset)throws SQLException{return cases("WHERE (c.kind IN ('VIOLATION','HOLD') AND c.subject=?) OR (c.kind IN ('REPORT','APPEAL') AND c.actor=?) ORDER BY c.id DESC LIMIT 46 OFFSET ?",player,player,offset);}
    public synchronized List<Case> queue(int offset)throws SQLException{return cases("WHERE c.state='PENDING' ORDER BY c.id LIMIT 46 OFFSET ?",offset);}
    public synchronized List<Case> history(int offset)throws SQLException{return cases("ORDER BY c.id DESC LIMIT 46 OFFSET ?",offset);}
    public synchronized void resolve(long id,boolean uphold,String admin,String reason,Map<Category,Integer> points,Mode mode,long now)throws SQLException{
        tx(()->{resolve0(id,uphold,admin,reason,points,mode,now,false);return null;});
    }
    public synchronized void decideWebAppeal(UUID reviewer,long id,boolean uphold,String reason,Map<Category,Integer> points,Mode mode,long now)throws SQLException{
        String note=webReason(reason);
        tx(()->{resolve0(id,uphold,reviewer.toString(),note,points,mode,now,true);return null;});
    }
    private void resolve0(long id,boolean uphold,String admin,String reason,Map<Category,Integer> points,Mode mode,long now,boolean webOnly)throws SQLException{
            if(webOnly && number("SELECT COUNT(*) FROM cases a JOIN cases parent ON parent.id=a.parent "
                +"JOIN messages m ON m.id=a.message_id WHERE a.id=? AND a.kind='APPEAL' AND a.state='PENDING' "
                +"AND a.subject<>? AND parent.subject=a.subject AND parent.message_id=a.message_id AND length(m.body)<=2048 "
                +"AND ((parent.kind='VIOLATION' AND parent.state='ACTIVE') OR (parent.kind='HOLD' AND parent.state='HELD'))",id,admin)!=1)
                throw new IllegalArgumentException("unavailable");
            Case c=get0(id);if(c==null)throw new IllegalArgumentException("案件不存在");
            if(webOnly && (!"APPEAL".equals(c.kind) || !"PENDING".equals(c.state) || admin.equals(c.subject)))
                throw new IllegalArgumentException("unavailable");
            if(c.kind.equals("VIOLATION")||c.kind.equals("HOLD")) {
                if(uphold||!(c.state.equals("ACTIVE")||c.state.equals("HELD")))throw new IllegalArgumentException("無法撤銷");
                revoke0(id,reason);
            } else {
                if(!c.state.equals("PENDING"))throw new IllegalArgumentException("案件已處理");
                if(c.kind.equals("APPEAL")) {
                    if(!uphold)revoke0(c.parent,reason);else update("UPDATE cases SET state='UPHELD',note=? WHERE id=? AND kind='HOLD' AND state='HELD'",reason,c.parent);
                } else if(c.kind.equals("REPORT")&&uphold) {
                    Category cat=Category.valueOf(c.category);
                    if(mode!=Mode.OBSERVE)violation0(c.messageId,c.subject,cat,points.get(cat),mode==Mode.ENFORCE,now,admin);
                }
                update("UPDATE cases SET state=?,note=? WHERE id=?",uphold?"UPHELD":"REVOKED",reason,id);
            }
            audit0(now,admin,uphold?"UPHOLD":"REVOKE",Long.toString(id),reason);
    }
    private void revoke0(long id,String reason)throws SQLException {
        update("UPDATE cases SET state='REVOKED',note=? WHERE id=? AND ((kind='VIOLATION' AND state='ACTIVE') OR (kind='HOLD' AND state='HELD'))",reason,id);
        update("UPDATE cases SET state='REVOKED',note=? WHERE kind='APPEAL' AND parent=? AND state='PENDING'",reason,id);
    }
    private void audit0(long now,String actor,String action,String ref,String note)throws SQLException{update("INSERT INTO audit(at,actor,action,ref,note) VALUES(?,?,?,?,?)",now,actor,action,ref,note);}
    public synchronized void audit(long now,String actor,String action,String ref,String note)throws SQLException{audit0(now,actor,action,ref,note);}
    public synchronized long incident(String type,String subject,String location,String detail,long now)throws SQLException{
        return tx(()->{update("INSERT INTO incidents(type,subject,location,detail,at,state) VALUES(?,?,?,?,?,'OPEN')",type,subject,location,detail,now);long id=number("SELECT last_insert_rowid()");audit0(now,"SECURITY",type,Long.toString(id),location);return id;});
    }
    public synchronized List<Incident> incidents()throws SQLException{List<Incident> out=new ArrayList<>();try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT * FROM incidents ORDER BY id DESC LIMIT 45")){while(r.next())out.add(new Incident(r.getLong("id"),r.getString("type"),r.getString("subject"),r.getString("location"),r.getString("detail"),r.getLong("at"),r.getString("state")));}return out;}
    public synchronized Set<UUID> bannedPlayers()throws SQLException{return bannedPlayers(System.currentTimeMillis());}
    public synchronized Set<UUID> bannedPlayers(long now)throws SQLException{
        Set<UUID> out=new HashSet<>();
        try(PreparedStatement p=db.prepareStatement("SELECT player FROM security_bans UNION SELECT player FROM security_timed_bans WHERE until_ms>?")){
            bind(p,now);try(ResultSet r=p.executeQuery()){while(r.next())out.add(UUID.fromString(r.getString(1)));}
        }
        return Set.copyOf(out);
    }
    public synchronized long banUntil(String player,long now)throws SQLException{
        return number("SELECT max(expiry) FROM (SELECT 9223372036854775807 AS expiry FROM security_bans WHERE player=? UNION ALL SELECT until_ms AS expiry FROM security_timed_bans WHERE player=? AND until_ms>?)",player,player,now);
    }
    public synchronized boolean banned(String player)throws SQLException{return banUntil(player,System.currentTimeMillis())>0;}
    public record TimedBan(boolean fresh,long until){}
    public synchronized TimedBan verifiedTimedBan(String player,String source,String eventId,SecurityViolation type,String location,String evidence,long now)throws SQLException{
        UUID.fromString(player);UUID.fromString(eventId);Objects.requireNonNull(type);
        if(now<0||source==null||!source.matches("[A-Za-z0-9_.-]{1,64}")||evidence==null||evidence.isBlank()||evidence.length()>2048||location==null||location.length()>256)
            throw new IllegalArgumentException("invalid confirmed security evidence");
        return tx(()->{
            try(PreparedStatement p=db.prepareStatement("SELECT player FROM verified_security_events WHERE source=? AND event_id=?")){
                bind(p,source,eventId);try(ResultSet r=p.executeQuery()){if(r.next()){
                    if(!player.equals(r.getString(1)))throw new IllegalArgumentException("security event ID collision");
                    return new TimedBan(false,banUntil(player,now));
                }}
            }
            update("INSERT INTO incidents(type,subject,location,detail,at,state) VALUES(?,?,?,?,?,'CONFIRMED')",type.name(),player,location,source+" | "+evidence,now);
            long incident=number("SELECT last_insert_rowid()");
            update("INSERT INTO verified_security_events VALUES(?,?,?,?)",source,eventId,player,incident);
            long previous=number("SELECT COALESCE(max(until_ms),0) FROM security_timed_bans WHERE player=?",player);
            long until=SecurityViolation.extend(now,previous);
            update("INSERT INTO security_timed_bans VALUES(?,?,?,?,?,?) ON CONFLICT(player) DO UPDATE SET incident=excluded.incident,reason=excluded.reason,at=excluded.at,actor=excluded.actor,until_ms=excluded.until_ms",
                player,incident,evidence,now,source,until);
            audit0(now,source,"SECURITY_TIMED_BAN",player,"incident="+incident+" type="+type+" until="+until+" "+evidence);
            return new TimedBan(true,banUntil(player,now));
        });
    }
    public synchronized String confirmAttack(long id,String admin,String reason,long now)throws SQLException {
        return tx(()->{String subject;try(PreparedStatement p=db.prepareStatement("SELECT subject FROM incidents WHERE id=? AND state='OPEN'")){bind(p,id);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("安全事件不存在或已結案");subject=r.getString(1);}}
            try{UUID.fromString(subject);}catch(IllegalArgumentException e){throw new IllegalArgumentException("事件沒有已識別的行為者，不可封鎖");}
            update("INSERT INTO security_bans VALUES(?,?,?,?,?) ON CONFLICT(player) DO UPDATE SET incident=excluded.incident,reason=excluded.reason,at=excluded.at,actor=excluded.actor",subject,id,reason,now,admin);
            update("UPDATE incidents SET state='CONFIRMED' WHERE id=?",id);audit0(now,admin,"SECURITY_BAN",subject,"incident="+id+" "+reason);return subject;});
    }
    /** A trusted server/console detector has already confirmed the rule or attack. Replays never re-ban. */
    public synchronized boolean verifiedBan(String player,String source,String eventId,String location,String evidence,long now)throws SQLException {
        UUID.fromString(player);UUID.fromString(eventId);
        if(source==null||!source.matches("[A-Za-z0-9_.-]{1,64}")||evidence==null||evidence.isBlank()||evidence.length()>2048||location==null||location.length()>256)
            throw new IllegalArgumentException("invalid trusted security evidence");
        return tx(()->{
            try(PreparedStatement p=db.prepareStatement("SELECT player FROM verified_security_events WHERE source=? AND event_id=?")){
                bind(p,source,eventId);try(ResultSet r=p.executeQuery()){if(r.next()){
                    if(!player.equals(r.getString(1)))throw new IllegalArgumentException("security event ID collision");
                    return false;
                }}
            }
            update("INSERT INTO incidents(type,subject,location,detail,at,state) VALUES('VERIFIED_SECURITY_ABUSE',?,?,?,?,'CONFIRMED')",player,location,source+" | "+evidence,now);
            long incident=number("SELECT last_insert_rowid()");
            update("INSERT INTO verified_security_events VALUES(?,?,?,?)",source,eventId,player,incident);
            update("INSERT INTO security_bans VALUES(?,?,?,?,?) ON CONFLICT(player) DO UPDATE SET incident=excluded.incident,reason=excluded.reason,at=excluded.at,actor=excluded.actor",player,incident,evidence,now,source);
            audit0(now,source,"SECURITY_BAN",player,"incident="+incident+" "+evidence);
            return true;
        });
    }
    public synchronized boolean unban(String player,String admin,String reason,long now)throws SQLException {
        return tx(()->{boolean removed=update("DELETE FROM security_bans WHERE player=?",player)>0;removed=(update("DELETE FROM security_timed_bans WHERE player=?",player)>0)||removed;if(removed)audit0(now,admin,"SECURITY_UNBAN",player,reason);return removed;});
    }
    public synchronized boolean reserveRequest(String day,int cap)throws SQLException{
        return tx(()->{update("INSERT OR IGNORE INTO usage(day) VALUES(?)",day);return update("UPDATE usage SET requests=requests+1 WHERE day=? AND requests<?",day,cap)==1;});
    }
    public synchronized void usage(String day,boolean success,long in,long out,double usd)throws SQLException{update("UPDATE usage SET errors=errors+?,in_tokens=in_tokens+?,out_tokens=out_tokens+?,usd=usd+? WHERE day=?",success?0:1,in,out,usd,day);}
    public synchronized Stats stats(long now)throws SQLException{
        String day=Policy.day(now);long start=java.time.LocalDate.parse(day).atStartOfDay(Policy.ZONE).toInstant().toEpochMilli();
        long all=number("SELECT count(*) FROM messages WHERE at>=?",start), blocked=number("SELECT count(*) FROM messages WHERE status IN ('BLOCK','OBSERVED_BLOCK','LOCAL_BLOCK','OBSERVED_LOCAL') AND at>=?",start), uncertain=number("SELECT count(*) FROM messages WHERE status IN ('DISPUTED','UNAVAILABLE') AND at>=?",start), pending=number("SELECT count(*) FROM cases WHERE state='PENDING'");
        try(PreparedStatement p=db.prepareStatement("SELECT * FROM usage WHERE day=?")){bind(p,day);try(ResultSet r=p.executeQuery()){return r.next()?new Stats(all,blocked,uncertain,pending,r.getLong("requests"),r.getLong("errors"),r.getLong("in_tokens"),r.getLong("out_tokens"),r.getDouble("usd")):new Stats(all,blocked,uncertain,pending,0,0,0,0,0);}}
    }
    public synchronized void cleanup(long now,int chatDays,int caseDays,int securityDays)throws SQLException{
        tx(()->{
            long cutoff=now-Duration.ofDays(caseDays).toMillis();
            // Keep whole case families if any are pending or recently created. Max configured mute is seven days.
            update("DELETE FROM cases WHERE message_id IN (SELECT message_id FROM cases GROUP BY message_id HAVING max(at)<? AND sum(CASE WHEN state='PENDING' THEN 1 ELSE 0 END)=0)",cutoff);
            update("DELETE FROM messages WHERE at<? AND NOT EXISTS (SELECT 1 FROM cases WHERE message_id=messages.id)",now-Duration.ofDays(chatDays).toMillis());
            update("DELETE FROM security_timed_bans WHERE until_ms<=?",now);
            update("DELETE FROM incidents WHERE at<? AND NOT EXISTS (SELECT 1 FROM security_bans WHERE incident=incidents.id) AND NOT EXISTS (SELECT 1 FROM security_timed_bans WHERE incident=incidents.id)",now-Duration.ofDays(securityDays).toMillis());
            update("DELETE FROM audit WHERE at<?",now-Duration.ofDays(Math.max(caseDays,securityDays)).toMillis());
            update("DELETE FROM usage WHERE day<?",Policy.day(now-Duration.ofDays(90).toMillis()));return null;
        });
    }
    @Override public synchronized void close()throws SQLException{db.close();}
}
