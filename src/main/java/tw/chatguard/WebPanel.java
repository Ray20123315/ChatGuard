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
import tw.chatguard.core.Store;

/** Optional authenticated read-only dashboard. Never binds a public interface. */
final class WebPanel implements AutoCloseable {
    private final Store store;private final int port;private final String tokenEnv;private final Consumer<String> log;private final Gson gson=new Gson();private HttpServer server;private ThreadPoolExecutor pool;private byte[] token;
    WebPanel(Store store,int port,String tokenEnv,Consumer<String> log){this.store=Objects.requireNonNull(store);this.port=port;this.tokenEnv=tokenEnv;this.log=Objects.requireNonNull(log);}
    void start()throws IOException{
        String secret=System.getenv(tokenEnv);if(secret==null||secret.length()<32||secret.contains("\r")||secret.contains("\n"))throw new IllegalArgumentException("Web token must be at least 32 characters");token=("Bearer "+secret).getBytes(StandardCharsets.UTF_8);
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),16);pool=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),new ThreadPoolExecutor.AbortPolicy());server.setExecutor(pool);server.createContext("/",this::handle);server.start();log.accept("Optional read-only dashboard: http://127.0.0.1:"+port);
    }
    private void handle(HttpExchange x)throws IOException{
        try{
            Headers h=x.getResponseHeaders();h.set("Cache-Control","no-store");h.set("X-Content-Type-Options","nosniff");h.set("Referrer-Policy","no-referrer");h.set("X-Frame-Options","DENY");h.set("Content-Security-Policy","default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
            String host=x.getRequestHeaders().getFirst("Host");int port=server.getAddress().getPort();if(!Set.of("127.0.0.1:"+port,"localhost:"+port).contains(host==null?"":host.toLowerCase(Locale.ROOT))){respond(x,403,"text/plain","Invalid host");return;}
            if(!x.getRequestMethod().equals("GET")){respond(x,405,"text/plain","GET only");return;}
            String path=x.getRequestURI().getPath();if(path.equals("/")){respond(x,200,"text/html; charset=utf-8",HTML);return;}
            String authorization=x.getRequestHeaders().getFirst("Authorization");if(authorization==null||!MessageDigest.isEqual(token,authorization.getBytes(StandardCharsets.UTF_8))){respond(x,401,"text/plain","Unauthorized");return;}
            Object body=switch(path){case "/api/stats"->store.stats(System.currentTimeMillis());case "/api/cases"->store.queue(0);case "/api/incidents"->store.incidents();default->null;};
            if(body==null){respond(x,404,"text/plain","Not found");return;}respond(x,200,"application/json; charset=utf-8",gson.toJson(body));
        }catch(Exception e){try{respond(x,503,"text/plain","Unavailable");}catch(IOException ignored){}}finally{x.close();}
    }
    private static void respond(HttpExchange x,int status,String type,String body)throws IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type",type);x.sendResponseHeaders(status,b.length);try(OutputStream out=x.getResponseBody()){out.write(b);}}
    @Override public void close(){if(server!=null)server.stop(0);if(pool!=null)pool.shutdownNow();if(token!=null)Arrays.fill(token,(byte)0);}
    private static final String HTML="""
<!doctype html><html lang="zh-Hant"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>AIChatGuard</title>
<style>body{background:#101010;color:#eee;font:15px system-ui,sans-serif;margin:24px auto;max-width:1000px;padding:0 16px}header{border-bottom:1px solid #555;padding-bottom:12px}h1{color:#67e8f9}input,button{background:#242424;color:#eee;border:1px solid #777;padding:10px;margin:4px}input{width:min(360px,90%)}button{cursor:pointer}pre{white-space:pre-wrap;overflow-wrap:anywhere;border:1px solid #555;padding:16px;font:14px ui-monospace,monospace}#status{color:#facc15}table{width:100%;border-collapse:collapse}th,td{padding:9px;border-bottom:1px solid #444;text-align:left;vertical-align:top;overflow-wrap:anywhere}td:last-child{max-width:45vw}.scroll{overflow-x:auto}</style>
<header><h1>AIChatGuard 管理總覽</h1><p>僅供本機管理員查閱；案件裁決請使用遊戲內 GUI。</p><label>管理 Token <input id="token" type="password" autocomplete="off"></label><button id="load">讀取</button><button id="lock">清除</button><p id="status" role="status">尚未登入</p></header>
<h2>今日統計（臺灣時間）</h2><pre id="stats">—</pre><h2>待複核案件</h2><div class="scroll" id="cases">—</div><h2>最近安全事件</h2><div class="scroll" id="incidents">—</div>
<script>const $=id=>document.getElementById(id);let seq=0;const labels={messages:'已記錄訊息',blocked:'攔截／觀察命中',uncertain:'未確認',pending:'待處理案件',requests:'API 請求',errors:'API 錯誤',inputTokens:'輸入 Token',outputTokens:'輸出 Token',estimatedUsd:'費用估算 USD（需填費率）'};
function table(el,rows,fields){el.replaceChildren();if(!rows.length){el.textContent='無資料';return}const t=document.createElement('table'),head=t.createTHead().insertRow();for(const [,label] of fields){const th=document.createElement('th');th.textContent=label;head.append(th)}const body=t.createTBody();for(const r of rows){const tr=body.insertRow();for(const [key] of fields){const cell=tr.insertCell();cell.textContent=key==='at'?new Date(r[key]).toLocaleString('zh-TW',{timeZone:'Asia/Taipei'}):String(r[key]??'')}}el.append(t)}
$('load').onclick=async()=>{const n=++seq;const headers={Authorization:'Bearer '+$('token').value};$('status').textContent='讀取中';try{const data=await Promise.all(['/api/stats','/api/cases','/api/incidents'].map(async p=>{const r=await fetch(p,{headers,cache:'no-store'});if(!r.ok)throw Error('HTTP '+r.status);return r.json()}));if(n!==seq)return;$('stats').textContent=Object.entries(data[0]).map(([k,v])=>(labels[k]??k)+'：'+v).join('\\n');table($('cases'),data[1],[['id','案件'],['kind','類型'],['category','類別'],['at','時間'],['text','原始訊息']]);table($('incidents'),data[2],[['id','事件'],['type','類型'],['location','區塊'],['state','狀態'],['detail','證據']]);$('status').textContent='已載入'}catch(e){if(n===seq){for(const id of ['stats','cases','incidents'])$(id).textContent='—';$('status').textContent='讀取失敗：'+e.message}}};$('lock').onclick=()=>{++seq;$('token').value='';for(const id of ['stats','cases','incidents'])$(id).textContent='—';$('status').textContent='已清除'};</script></html>
""";
}
