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

/** Optional authenticated read-only dashboard. Never binds a public interface. */
final class WebPanel implements AutoCloseable {
    private final Store store;private final LongSupplier clock;private final int port;private final String tokenEnv;private final Consumer<String> log;private final Gson gson=new Gson();private HttpServer server;private ThreadPoolExecutor pool;private byte[] token;private Map<String,Asset> assets;
    private record Asset(String type,String body){}
    private static Asset load(String name,String type)throws IOException{
        try(InputStream in=WebPanel.class.getResourceAsStream("/web/"+name)){
            if(in==null)throw new IOException("Missing Web dashboard resource: "+name);
            byte[] bytes=in.readNBytes(262145);if(bytes.length>262144)throw new IOException("Dashboard resource too large");
            return new Asset(type,new String(bytes,StandardCharsets.UTF_8));
        }
    }
    int boundPort(){return server.getAddress().getPort();}
    WebPanel(Store store,int port,String tokenEnv,Consumer<String> log){this(store,port,tokenEnv,log,System::currentTimeMillis);}
    WebPanel(Store store,int port,String tokenEnv,Consumer<String> log,LongSupplier clock){this.store=Objects.requireNonNull(store);this.port=port;this.tokenEnv=tokenEnv;this.log=Objects.requireNonNull(log);this.clock=Objects.requireNonNull(clock);}
    void start()throws IOException{
        String secret=System.getenv(tokenEnv);if(secret==null||secret.length()<32||secret.contains("\r")||secret.contains("\n"))throw new IllegalArgumentException("Web token must be at least 32 characters");token=("Bearer "+secret).getBytes(StandardCharsets.UTF_8);
        assets=Map.of("/",load("index.html","text/html; charset=utf-8"),"/assets/dashboard.css",load("dashboard.css","text/css; charset=utf-8"),"/assets/dashboard.js",load("dashboard.js","text/javascript; charset=utf-8"));
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),16);pool=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),new ThreadPoolExecutor.AbortPolicy());server.setExecutor(pool);server.createContext("/",this::handle);server.start();log.accept("Optional read-only dashboard: http://127.0.0.1:"+port);
    }
    private void handle(HttpExchange x)throws IOException{
        try{
            Headers h=x.getResponseHeaders();h.set("Cache-Control","no-store");h.set("X-Content-Type-Options","nosniff");h.set("Cross-Origin-Resource-Policy","same-origin");h.set("Referrer-Policy","no-referrer");h.set("X-Frame-Options","DENY");h.set("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
            String host=x.getRequestHeaders().getFirst("Host");int port=server.getAddress().getPort();if(!Set.of("127.0.0.1:"+port,"localhost:"+port).contains(host==null?"":host.toLowerCase(Locale.ROOT))){respond(x,403,"text/plain","Invalid host");return;}
            if(!x.getRequestMethod().equals("GET")){h.set("Allow","GET");respond(x,405,"text/plain","GET only");return;}
            String path=x.getRequestURI().getPath();Asset asset=assets.get(path);if(asset!=null){respond(x,200,asset.type(),asset.body());return;}
            String authorization=x.getRequestHeaders().getFirst("Authorization");if(authorization==null||!MessageDigest.isEqual(token,authorization.getBytes(StandardCharsets.UTF_8))){respond(x,401,"text/plain","Unauthorized");return;}
            Object body=switch(path){case "/api/dashboard"->store.dashboard(clock.getAsLong());case "/api/stats"->store.stats(clock.getAsLong());case "/api/cases"->store.queue(0);case "/api/history"->store.history(0);case "/api/incidents"->store.incidents();case "/api/network"->Map.of("readyNodes",new TreeSet<>(store.readyNodes(clock.getAsLong())));default->null;};
            if(body==null){respond(x,404,"text/plain","Not found");return;}respond(x,200,"application/json; charset=utf-8",gson.toJson(body));
        }catch(Exception e){try{respond(x,503,"text/plain","Unavailable");}catch(IOException ignored){}}finally{x.close();}
    }
    private static void respond(HttpExchange x,int status,String type,String body)throws IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type",type);x.sendResponseHeaders(status,b.length);try(OutputStream out=x.getResponseBody()){out.write(b);}}
    @Override public void close(){if(server!=null)server.stop(0);if(pool!=null)pool.shutdownNow();if(token!=null)Arrays.fill(token,(byte)0);}
}
