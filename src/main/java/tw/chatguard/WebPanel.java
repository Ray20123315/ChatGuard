package tw.chatguard;

import com.google.gson.Gson;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.function.Predicate;
import tw.chatguard.core.Policy;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import tw.chatguard.core.Store;

/** Optional read-only local management console. There is no remote/proxy trust mode. */
final class WebPanel implements AutoCloseable {
    static final int MAX_JSON_BYTES = 1024 * 1024;
    private final Store store;
    private final LongSupplier clock;
    private final int port;
    private final String tokenEnv;
    private final Consumer<String> log;
    private final Gson gson = new Gson();
    private final WebAppealSessions appeals;
    private final Map<Policy.Category,Integer> points;
    private final Policy.Mode mode;
    private static final int MAX_FORM_BYTES=4096;
    private HttpServer server;
    private ThreadPoolExecutor pool;
    private byte[] token;
    private Map<String,Asset> assets;

    private record Asset(String type, byte[] bytes) {}
    private static Asset load(String name, String type) throws IOException {
        try (var in = WebPanel.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new IOException("Missing dashboard resource");
            byte[] bytes = in.readNBytes(262145);
            if (bytes.length > 262144) throw new IOException("Dashboard resource too large");
            return new Asset(type, bytes);
        }
    }
    int boundPort() { return server.getAddress().getPort(); }
    WebPanel(Store store, int port, String tokenEnv, Consumer<String> log) {
        this(store,port,tokenEnv,log,System::currentTimeMillis);
    }
    WebPanel(Store store, int port, String tokenEnv, Consumer<String> log, LongSupplier clock) {
        this(store,port,tokenEnv,log,clock,null,Map.of(),Policy.Mode.OBSERVE);
    }
    WebPanel(Store store,int port,String tokenEnv,Consumer<String> log,WebAppealSessions grants,
             Map<Policy.Category,Integer> points,Policy.Mode mode) {
        this(store,port,tokenEnv,log,System::currentTimeMillis,Objects.requireNonNull(grants),points,mode);
    }
    WebPanel(Store store,int port,String tokenEnv,Consumer<String> log,LongSupplier clock,WebAppealSessions grants,
             Map<Policy.Category,Integer> points,Policy.Mode mode) {
        this.appeals=grants; this.points=Map.copyOf(points); this.mode=Objects.requireNonNull(mode);
        this.store=Objects.requireNonNull(store); this.port=port; this.tokenEnv=tokenEnv;
        this.log=Objects.requireNonNull(log); this.clock=Objects.requireNonNull(clock);
    }
    void start() throws IOException {
        String secret=System.getenv(tokenEnv);
        if (secret==null || secret.length()<32 || secret.contains("\r") || secret.contains("\n"))
            throw new IllegalArgumentException("Web token must be at least 32 characters");
        token=("Bearer "+secret).getBytes(StandardCharsets.UTF_8);
        assets=Map.of("/",load("index.html","text/html; charset=utf-8"),
            "/assets/dashboard.css",load("dashboard.css","text/css; charset=utf-8"),
            "/assets/dashboard.js",load("dashboard.js","text/javascript; charset=utf-8"));
        if(appeals!=null) try {store.enableWebAppeals();}
        catch(SQLException ex){throw new IOException("Could not initialize appeals");}
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),16);
        pool=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),
            new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(pool); server.createContext("/",this::handle); server.start();
        log.accept("SentryBridge "+(appeals==null?"read-only":"scoped appeals")+" console: http://127.0.0.1:"+boundPort());
    }

    /** Require an unambiguous single value for authority and credential headers. */
    private static String single(Headers headers, String name) {
        List<String> entries=headers.get(name);
        return entries!=null && entries.size()==1 ? entries.get(0) : null;
    }
    private static boolean optionalMatch(Headers h,String name,String... accepted) {
        if (!h.containsKey(name)) return true; // e.g. a local CLI
        String value=single(h,name);
        return value!=null && Arrays.stream(accepted).anyMatch(s->s.equalsIgnoreCase(value));
    }
    private static void protect(Headers h) {
        h.set("Cache-Control","no-store"); h.set("X-Content-Type-Options","nosniff");
        h.set("Cross-Origin-Resource-Policy","same-origin"); h.set("Cross-Origin-Opener-Policy","same-origin");
        h.set("Referrer-Policy","no-referrer"); h.set("X-Frame-Options","DENY");
        h.set("Permissions-Policy","camera=(), microphone=(), geolocation=()");
        h.set("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; "
            +"connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
    }
    private void handle(HttpExchange x) throws IOException {
        try {
            Headers out=x.getResponseHeaders(), in=x.getRequestHeaders(); protect(out);
            if(!x.getRemoteAddress().getAddress().isLoopbackAddress()) {fail(x,403,"Not local");return;}
            String host=single(in,"Host"); int bound=boundPort();
            if (!(("127.0.0.1:"+bound).equals(host) || ("localhost:"+bound).equalsIgnoreCase(host))) {
                fail(x,403,"Invalid host"); return;
            }
            URI uri=x.getRequestURI();
            if(uri.getRawQuery()!=null || uri.isAbsolute()){
                out.set("Connection","close");fail(x,400,"Invalid request");return;
            }
            String path=uri.getRawPath(); // literal, no decoded route aliases
            if(appeals!=null && ("/api/appeals".equals(path)||"/api/appeals/decision".equals(path))){
                appealRoute(x,path,host);return;
            }
            if (!"GET".equals(x.getRequestMethod())) {
                out.set("Allow","GET"); fail(x,405,"GET only"); return;
            }
            if (in.containsKey("Transfer-Encoding") || !optionalMatch(in,"Content-Length","0")) {
                out.set("Connection","close"); fail(x,400,"Invalid request"); return;
            }
            Asset asset=assets.get(path);
            if (asset!=null) { send(x,200,asset.type(),asset.bytes()); return; }
            if (!optionalMatch(in,"Origin","http://"+host)
                    || !optionalMatch(in,"Sec-Fetch-Site","same-origin","none")) {
                fail(x,403,"Cross-origin request denied"); return;
            }
            String authorization=single(in,"Authorization");
            if (authorization==null || !MessageDigest.isEqual(token,authorization.getBytes(StandardCharsets.UTF_8))) {
                out.set("WWW-Authenticate","Bearer realm=\"SentryBridge\"");
                fail(x,401,"Unauthorized"); return;
            }
            Object body=switch(path) {
                case "/api/dashboard" -> store.dashboard(clock.getAsLong());
                case "/api/stats" -> store.stats(clock.getAsLong());
                case "/api/cases" -> store.queue(0);
                case "/api/history" -> store.history(0);
                case "/api/incidents" -> store.incidents();
                case "/api/network" -> store.dashboardNetwork(clock.getAsLong());
                default -> null;
            };
            if (body==null) { fail(x,404,"Not found"); return; }
            // Finish the bounded snapshot before sending a single byte of response.
            send(x,200,"application/json; charset=utf-8",jsonBytes(gson,body,MAX_JSON_BYTES));
        } catch (Exception e) {
            if (x.getResponseCode()==-1) fail(x,503,"Unavailable");
        } finally { x.close(); }
    }
    private static void denySession(HttpExchange x)throws IOException{
        x.getResponseHeaders().set("WWW-Authenticate","Bearer realm=\"SentryBridge appeals\"");fail(x,401,"Session required");
    }
    private void appealRoute(HttpExchange x,String path,String host)throws IOException,SQLException{
        Headers in=x.getRequestHeaders();String method=x.getRequestMethod();
        boolean decision=path.endsWith("/decision"), post="POST".equals(method);
        if(!post && (decision || !"GET".equals(method))) {
            x.getResponseHeaders().set("Allow",decision?"POST":"GET, POST");fail(x,405,"Unsupported method");return;
        }
        String origin="http://"+host;
        if (!optionalMatch(in,"Origin",origin) || !optionalMatch(in,"Sec-Fetch-Site","same-origin","none")
                || (post && !origin.equals(single(in,"Origin")))){fail(x,403,"Origin denied");return;}
        String authorization=single(in,"Authorization");
        if(authorization!=null && MessageDigest.isEqual(token,authorization.getBytes(StandardCharsets.UTF_8))){
            fail(x,403,"Read-only credential");return;
        }
        var who=appeals.lookup(authorization);
        if(who==null){denySession(x);return;}
        if(!post){
            if(in.containsKey("Transfer-Encoding")||!optionalMatch(in,"Content-Length","0")){fail(x,400,"Invalid request");return;}
            send(x,200,"application/json; charset=utf-8",jsonBytes(gson,store.webAppeals(who.id(),who.reviewer()),MAX_JSON_BYTES));return;
        }
        if(decision!=who.reviewer()){fail(x,403,"Wrong role");return;}
        String type=single(in,"Content-Type");
        if(type==null||!(type.equalsIgnoreCase("application/json")||type.matches("(?i)application/json\\s*;\\s*charset=utf-8"))){
            fail(x,415,"JSON required");return;
        }
        String length=single(in,"Content-Length");
        if(in.containsKey("Transfer-Encoding")||length==null||!length.matches("[0-9]{1,4}")){
            x.getResponseHeaders().set("Connection","close");fail(x,400,"Fixed-length body required");return;
        }
        int n=Integer.parseInt(length);
        if(n<2||n>MAX_FORM_BYTES){x.getResponseHeaders().set("Connection","close");fail(x,413,"Form size invalid");return;}
        Form f;
        try {
            byte[] body=x.getRequestBody().readNBytes(n);
            if(body.length!=n)throw new IOException("Incomplete");
            f=readForm(body,decision);
        }catch(IOException|IllegalArgumentException|IllegalStateException e){fail(x,400,"Invalid form");return;}
        // Input may take time to arrive: re-check expiry, logout, and current reviewer permission just before use.
        if(!who.equals(appeals.lookup(authorization))){denySession(x);return;}
        long id=f.id();
        try{
            if(decision)store.decideWebAppeal(who.id(),id,"uphold".equals(f.decision()),f.reason(),points,mode,clock.getAsLong());
            else id=store.webAppeal(who.id(),id,f.reason(),clock.getAsLong());
        }catch(IllegalArgumentException e){fail(x,409,"Case unavailable or already decided");return;}
        send(x,200,"application/json; charset=utf-8",jsonBytes(gson,Map.of("id",id),256));
    }
    private record Form(long id,String reason,String decision){}
    @SuppressWarnings("deprecation") // JsonReader's non-lenient API is also available to Fabric 1.21's bundled Gson.
    private static Form readForm(byte[] bytes,boolean decision)throws IOException{
        String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        long id=0;String note=null,choice=null;Set<String> seen=new HashSet<>();
        try(var r=new JsonReader(new StringReader(text))){
            r.setLenient(false);r.beginObject();
            while(r.hasNext()){
                String key=r.nextName();
                if(!seen.add(key))throw new IllegalArgumentException();
                switch(key){
                    case "caseId" -> {
                        if(r.peek()!=JsonToken.NUMBER)throw new IllegalArgumentException();
                        String raw=r.nextString();if(!raw.matches("[1-9][0-9]{0,15}"))throw new IllegalArgumentException();
                        id=Long.parseLong(raw);if(id>9007199254740991L)throw new IllegalArgumentException();
                    }
                    case "reason" -> {if(r.peek()!=JsonToken.STRING)throw new IllegalArgumentException();note=Store.webReason(r.nextString());}
                    case "decision" -> {if(!decision||r.peek()!=JsonToken.STRING)throw new IllegalArgumentException();choice=r.nextString();
                        if(!Set.of("uphold","revoke").contains(choice))throw new IllegalArgumentException();}
                    default -> throw new IllegalArgumentException();
                }
            }
            r.endObject();if(r.peek()!=JsonToken.END_DOCUMENT||id==0||note==null||(decision&&choice==null))throw new IllegalArgumentException();
            return new Form(id,note,choice);
        }
    }
    /** Bound encoded bytes, not UTF-16 code units; no partial successful JSON on overflow. */
    static byte[] jsonBytes(Gson gson,Object data,int max) throws IOException {
        var result=new ByteArrayOutputStream(Math.min(8192,max));
        OutputStream output=new OutputStream() {
            @Override public void write(int b) throws IOException {
                if (result.size()>=max) throw new IOException("Snapshot too large");
                result.write(b);
            }
            @Override public void write(byte[] b,int off,int len) throws IOException {
                if (len>max-result.size()) throw new IOException("Snapshot too large");
                result.write(b,off,len);
            }
        };
        try (var writer=new OutputStreamWriter(output,StandardCharsets.UTF_8)) {
            gson.toJson(data,writer);
        }
        return result.toByteArray();
    }
    private static void fail(HttpExchange x,int status,String message) throws IOException {
        send(x,status,"text/plain; charset=utf-8",message.getBytes(StandardCharsets.UTF_8));
    }
    private static void send(HttpExchange x,int status,String type,byte[] bytes) throws IOException {
        x.getResponseHeaders().set("Content-Type",type);
        x.sendResponseHeaders(status,bytes.length);
        try (OutputStream out=x.getResponseBody()) { out.write(bytes); }
    }
    @Override public void close() {
        if (server!=null) server.stop(0);
        if (pool!=null) pool.shutdownNow();
        if (token!=null) Arrays.fill(token,(byte)0);
        if (appeals!=null) appeals.clear();
    }
}

/** In-memory, revocable, 10-minute, server-issued role grants. No database or logging. */
final class WebAppealSessions {
    static final long TTL_MS=600000;
    static final int LIMIT=128;
    record Principal(UUID id,boolean reviewer){}
    private record Entry(Principal principal,long deadline){}
    private final Map<String,Entry> entries=new HashMap<>();
    private final SecureRandom random=new SecureRandom();
    private final LongSupplier time;
    private final Predicate<UUID> reviewerAllowed;
    WebAppealSessions(Predicate<UUID> permitted){this(permitted,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));}
    WebAppealSessions(Predicate<UUID> permitted,LongSupplier monotonic){reviewerAllowed=Objects.requireNonNull(permitted);time=Objects.requireNonNull(monotonic);}
    private static String hash(String raw){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    synchronized String issue(UUID id,boolean reviewer){
        Objects.requireNonNull(id);long now=time.getAsLong();
        entries.values().removeIf(e->e.deadline()<=now||id.equals(e.principal().id()));
        if(entries.size()>=LIMIT)throw new IllegalStateException("Web session capacity reached");
        byte[] material=new byte[32];random.nextBytes(material);
        String raw="sba1_"+Base64.getUrlEncoder().withoutPadding().encodeToString(material);
        Arrays.fill(material,(byte)0);
        entries.put(hash(raw),new Entry(new Principal(id,reviewer),now+TTL_MS));return raw;
    }
    synchronized void revoke(UUID id){entries.values().removeIf(e->e.principal().id().equals(id));}
    synchronized void clear(){entries.clear();}
    private synchronized Entry current(String key){
        Entry e=entries.get(key);
        if(e!=null && e.deadline()<=time.getAsLong()){entries.remove(key);return null;}return e;
    }
    Principal lookup(String header){
        if(header==null||header.length()!=55||!header.startsWith("Bearer sba1_"))return null;
        String key=hash(header.substring(7));Entry e=current(key);
        if(e==null)return null;
        // The Paper predicate marshals to the main thread. Never hold a session monitor while waiting.
        try{if(e.principal().reviewer()&&!reviewerAllowed.test(e.principal().id()))return null;}
        catch(RuntimeException denied){return null;}
        return current(key)==e?e.principal():null;
    }
}
