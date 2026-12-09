package tw.chatguard;

import com.google.gson.Gson;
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
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),16);
        pool=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),
            new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(pool); server.createContext("/",this::handle); server.start();
        log.accept("SentryBridge read-only console: http://127.0.0.1:"+boundPort());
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
            String host=single(in,"Host"); int bound=boundPort();
            if (!(("127.0.0.1:"+bound).equals(host) || ("localhost:"+bound).equalsIgnoreCase(host))) {
                fail(x,403,"Invalid host"); return;
            }
            if (!"GET".equals(x.getRequestMethod())) {
                out.set("Allow","GET"); fail(x,405,"GET only"); return;
            }
            // No routes use parameters or a request body. Never reflect untrusted input in an error.
            URI uri=x.getRequestURI();
            if (uri.getRawQuery()!=null || uri.isAbsolute() || in.containsKey("Transfer-Encoding")
                    || !optionalMatch(in,"Content-Length","0")) {
                out.set("Connection","close"); fail(x,400,"Invalid request"); return;
            }
            String path=uri.getRawPath(); // route on literal allowlisted paths, not decoded aliases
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
    }
}
