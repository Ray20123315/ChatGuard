package tw.chatguard;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import tw.chatguard.core.Store;
import tw.chatguard.core.Policy;
import static tw.chatguard.core.Policy.Category;

public final class WebPanelTest {
    private static final String TOKEN_ENV="CHATGUARD_WEB_TEST_TOKEN";
    private static final String TOKEN=System.getenv(TOKEN_ENV);
    private static final String P1="11111111-1111-4111-8111-111111111111",P2="22222222-2222-4222-8222-222222222222",
        P3="33333333-3333-4333-8333-333333333333",P4="44444444-4444-4444-8444-444444444444";
    private static int assertions;
    private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static void check(boolean pass,String label){if(!pass)throw new AssertionError(label);assertions++;}
    private static Store.Message msg(String player,String name,String text,String state,String category,long at,Set<String> viewers){
        return new Store.Message(UUID.randomUUID().toString(),player,name,text,state,category,at,viewers,
            state.equals("BLOCK")?"fixture-primary / BLOCK":"fixture-primary / ALLOW",
            state.equals("BLOCK")?"fixture-review / BLOCK":"NOT_RUN","synthetic-fixture-v1");
    }
    private static long stamp(long now,int minutes){
        long start=java.time.LocalDate.parse(Policy.day(now)).atStartOfDay(Policy.ZONE).toInstant().toEpochMilli();
        return Math.max(start,now-minutes*60000L);
    }
    private static void seed(Store s,long now)throws Exception{
        String[] messages={"需要管理員複核的測試訊息 A","聊天爭議測試 B","疑似洗頻的測試訊息 C","<img src=x onerror=\"window.__chatguardXss=1\">"};
        Category[] categories={Category.INSULT,Category.PROVOCATION,Category.SPAM,Category.INSULT};
        String[] reporters={P2,P2,P3,P4};
        for(int i=0;i<4;i++){
            long at=stamp(now,2+i);
            Store.Message m=msg(P1,"FixturePlayer",messages[i],"ALLOW",null,at,Set.of(reporters[i]));
            s.record(m);s.report(reporters[i],m.id(),categories[i],at);
        }
        for(int i=4;i<1239;i++)s.record(msg(P2,"FixturePlayer","一般測試聊天 "+i,"ALLOW",null,stamp(now,i%60),Set.of()));
        for(int i=0;i<38;i++){
            long at=stamp(now,i%20);
            long v=s.block(msg(P3,"FixturePlayer","審查命中測試 "+i,"BLOCK","INSULT",at,Set.of()),Category.INSULT,2,true,at);
            if(i<2)s.appeal(P3,v,at);
        }
        for(int i=0;i<7;i++){long at=stamp(now,i+1);s.hold(msg(P4,"FixturePlayer","等待審查測試 "+i,"UNAVAILABLE",null,at,Set.of()),at);}
        s.incident("REDSTONE_RATE","","world:12,-8","合成測試：紅石事件超過閾值",stamp(now,9));
        s.incident("ENTITY_SPAWN_RATE","","world:4,18","合成測試：實體生成頻率異常",stamp(now,5));
        s.incident("COMMAND_RATE",P2,"lobby:0,0","合成測試：指令頻率異常",stamp(now,3));
        long confirmed=s.incident("VERIFIED_SECURITY_ABUSE",P4,"survival:18,12","合成測試：可信任事件已確認",stamp(now,1));
        s.confirmAttack(confirmed,"fixture-admin","synthetic fixture",now);
        String day=Policy.day(now);
        for(int i=0;i<1246;i++){s.reserveRequest(day,2000);s.usage(day,i<1243,500,25,0.00006);}
    }
    private static final List<String> NODES=List.of("lobby","survival","creative","2b2t");
    private static void register(Store s,long n)throws Exception{for(String name:NODES)if(!s.registerNode(name,"fixture-"+name,"fixture-policy",n))throw new AssertionError("fixture node collision");}
    private static HttpResponse<String> request(int port,String path,String token,String method)throws Exception{
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(5));
        if(token!=null)b.header("Authorization","Bearer "+token);
        return CLIENT.send(b.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static JsonObject json(HttpResponse<String> r){return JsonParser.parseString(r.body()).getAsJsonObject();}
    private static void contract(int port,long now)throws Exception{
        var root=request(port,"/",null,"GET");
        check(root.statusCode()==200&&root.body().contains("登入管理中心"),"login served");
        check(root.body().contains("/assets/dashboard.js")&&root.body().contains("/assets/dashboard.css"),"local assets");
        String csp=root.headers().firstValue("Content-Security-Policy").orElse("");
        check(csp.contains("script-src 'self'")&&csp.contains("style-src 'self'")&&!csp.contains("unsafe-inline")&&csp.contains("form-action 'none'"),"strict CSP");
        check(root.headers().firstValue("Cache-Control").orElse("").equals("no-store"),"no-store");
        check(root.headers().firstValue("Cross-Origin-Resource-Policy").orElse("").equals("same-origin"),"same-origin resource policy");
        check(request(port,"/assets/dashboard.css",null,"GET").headers().firstValue("Content-Type").orElse("").startsWith("text/css"),"CSS content type");
        check(request(port,"/assets/dashboard.js",null,"GET").headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"),"JS content type");
        for(String path:List.of("/api/dashboard","/api/stats","/api/cases","/api/history","/api/incidents","/api/network")){
            check(request(port,path,null,"GET").statusCode()==401,path+" requires authentication");
            check(request(port,path,"wrong","GET").statusCode()==401,path+" rejects wrong token");
            check(request(port,path,TOKEN,"GET").statusCode()==200,path+" authorized read");
        }
        check(request(port,"/api/dashboard",TOKEN,"POST").statusCode()==405,"read only");
        check(request(port,"/api/not-found",TOKEN,"GET").statusCode()==404,"unknown route");
        check(request(port,"/assets/../dashboard.js",TOKEN,"GET").statusCode()==404,"no arbitrary resource route");
        try(Socket socket=new Socket("127.0.0.1",port)){
            socket.setSoTimeout(5000);socket.getOutputStream().write(("GET /api/dashboard HTTP/1.1\r\nHost: evil.invalid\r\nAuthorization: Bearer "+TOKEN+"\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            check(new String(socket.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).startsWith("HTTP/1.1 403"),"host validation");
        }
        var response=request(port,"/api/dashboard",TOKEN,"GET");var snap=json(response);var stats=snap.getAsJsonObject("stats");
        check(snap.get("generatedAt").getAsLong()==now,"server snapshot time");
        check(stats.get("messages").getAsLong()==1284&&stats.get("blocked").getAsLong()==38&&stats.get("uncertain").getAsLong()==7,"real DB stats");
        check(stats.get("pending").getAsLong()==6&&snap.getAsJsonArray("cases").size()==6,"pending cases");
        check(snap.getAsJsonArray("history").size()==46,"bounded history");
        check(snap.getAsJsonArray("incidents").size()==4,"incidents");
        check(snap.getAsJsonObject("network").getAsJsonArray("readyNodes").size()==4,"live nodes");
        check(stats.get("requests").getAsLong()==1246&&stats.get("errors").getAsLong()==3,"usage totals");
        check(stats.get("inputTokens").getAsLong()==623000&&stats.get("outputTokens").getAsLong()==31150,"token totals");
        check(!root.body().contains(TOKEN)&&!response.body().contains(TOKEN),"no credential in responses");
        System.out.println("PASS: "+assertions+" authenticated dashboard HTTP assertions");
    }
    private static HttpResponse<String> withHeaders(int port,String path,String body,String... headers)throws Exception{
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(5));
        b.headers(headers);
        return CLIENT.send(b.method("GET",body.isEmpty()?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }
    private static void securityContract(Store s,int port,long now)throws Exception{
        String url="http://127.0.0.1:"+port;
        check(withHeaders(port,"/api/network","","Authorization","Bearer "+TOKEN,"Origin",url,"Sec-Fetch-Site","same-origin").statusCode()==200,"same-origin web client");
        var foreign=withHeaders(port,"/api/network","","Authorization","Bearer "+TOKEN,"Origin","https://example.invalid");
        check(foreign.statusCode()==403,"wrong browser origin denied");
        check(!foreign.headers().firstValue("Access-Control-Allow-Origin").isPresent()
            &&foreign.headers().firstValue("Cache-Control").orElse("").equals("no-store"),"private rejection not cacheable or CORS-readable");
        check(withHeaders(port,"/api/network","","Authorization","Bearer "+TOKEN,"Sec-Fetch-Site","cross-site").statusCode()==403,"cross-site browser denied");
        check(withHeaders(port,"/api/network?view=default","","Authorization","Bearer "+TOKEN).statusCode()==400,"query parameters not accepted");
        check(withHeaders(port,"/api/network","not-used","Authorization","Bearer "+TOKEN).statusCode()==400,"GET body not accepted");
        var duplicate=withHeaders(port,"/api/network","","Authorization","Bearer "+TOKEN,"Authorization","Bearer "+TOKEN);
        check(duplicate.statusCode()==401,"ambiguous credentials refused");
        check(duplicate.headers().firstValue("WWW-Authenticate").orElse("").startsWith("Bearer"),"standard auth challenge");
        check(!duplicate.body().contains(TOKEN),"error response does not echo credential");
        check(request(port,"/api/network",TOKEN,"PATCH").statusCode()==405,"no management mutation route");
        var gson=new com.google.gson.Gson();
        check(WebPanel.jsonBytes(gson,"測",5).length==5,"UTF-8 boundary measured in bytes");
        try {WebPanel.jsonBytes(gson,"測",4);throw new AssertionError("JSON should exceed byte cap");}
        catch(java.io.IOException|com.google.gson.JsonIOException expected){check(true,"over-budget JSON rejected before success");}

        // The limited display query must not truncate the gameplay/operational node registry.
        List<String> extra=new ArrayList<>();
        try{
            for(int i=NODES.size();i<Store.WEB_NODE_LIMIT;i++){
                String name=String.format(Locale.ROOT,"web-fixture-%03d",i);
                if(!s.registerNode(name,name,"fixture-policy",now)) throw new AssertionError("node collision");
                extra.add(name);
            }
            var exact=json(request(port,"/api/network",TOKEN,"GET"));
            check(exact.getAsJsonArray("readyNodes").size()==Store.WEB_NODE_LIMIT&&!exact.get("truncated").getAsBoolean(),"exactly at display cap");
            String last="web-fixture-last";
            if(!s.registerNode(last,last,"fixture-policy",now)) throw new AssertionError("node collision");
            extra.add(last);
            var bounded=json(request(port,"/api/network",TOKEN,"GET"));
            check(bounded.getAsJsonArray("readyNodes").size()==Store.WEB_NODE_LIMIT&&bounded.get("truncated").getAsBoolean(),"bounded list with explicit truncation");
            check(bounded.equals(json(request(port,"/api/dashboard",TOKEN,"GET")).getAsJsonObject("network")),"both endpoints use identical bounded view");
            check(s.readyNodes(now).size()==Store.WEB_NODE_LIMIT+1,"operational registry unaffected");
        }finally{for(String node:extra)s.releaseNode(node,node);}
        System.out.println("PASS: "+assertions+" total authenticated dashboard HTTP and boundary assertions");
    }
    public static void main(String[] args)throws Exception{
        if(TOKEN==null||TOKEN.length()<32)throw new IllegalStateException("test token missing");
        Class.forName("org.sqlite.JDBC");
        Path dir=Files.createTempDirectory("cg-web-fixture");
        // One stable instant for all test rows and HTTP snapshots; independent of midnight.
        long now=System.currentTimeMillis();
        try(Store s=new Store(dir.resolve("fixture.db"));WebPanel panel=new WebPanel(s,0,TOKEN_ENV,System.out::println,()->now)){
            seed(s,now);
            register(s,now);
            panel.start();int port=panel.boundPort();contract(port,now);securityContract(s,port,now);
            if(Arrays.asList(args).contains("--browser")){
                ProcessBuilder pb=new ProcessBuilder("python3","tools/web/browser_test.py");
                pb.environment().put("CHATGUARD_TEST_URL","http://127.0.0.1:"+port);
                pb.environment().put(TOKEN_ENV,TOKEN);
                Process p=pb.inheritIO().start();
                if(!p.waitFor(180,TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("browser test timed out");}
                check(p.exitValue()==0,"browser integration");
            }
        }finally{try(var paths=Files.walk(dir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
}
