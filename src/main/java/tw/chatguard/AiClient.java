package tw.chatguard;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;
import tw.chatguard.core.FailureGate;
import tw.chatguard.core.LimitedBody;
import tw.chatguard.core.StrictDecision;
import tw.chatguard.core.Policy;
import tw.chatguard.core.Store;
import static tw.chatguard.core.Policy.*;

final class AiClient {
    record Provider(String type,String endpoint,String model,String keyEnv,double inputRate,double outputRate,String outputLimitField,int outputLimit,String extraHeader,String extraEnv) {
        private static boolean present(String env){return !env.isBlank()&&System.getenv(env)!=null&&!System.getenv(env).isBlank();}
        boolean configured() { return !endpoint.isBlank()&&!model.isBlank()&&(keyEnv.isBlank()||present(keyEnv))&&(extraEnv.isBlank()||present(extraEnv))&&(present(keyEnv)||present(extraEnv)); }
        Provider { if(!Set.of("OPENAI_COMPATIBLE","GEMINI").contains(type)) throw new IllegalArgumentException("unknown provider type");
            if(!endpoint.isBlank()){URI u=URI.create(endpoint);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null||u.getFragment()!=null||u.getRawQuery()!=null)throw new IllegalArgumentException("endpoint must be HTTPS without credentials/query");}
            if(extraHeader.isBlank()!=extraEnv.isBlank()||!extraHeader.isBlank()&&!extraHeader.toLowerCase(java.util.Locale.ROOT).matches("(?:x-[a-z0-9-]+|cf-aig-authorization)"))throw new IllegalArgumentException("invalid additional auth header");
            if(!Set.of("max_tokens","max_completion_tokens","none").contains(outputLimitField)||outputLimit<32||outputLimit>2048)throw new IllegalArgumentException("invalid output limit");
            if(!Double.isFinite(inputRate)||!Double.isFinite(outputRate)||inputRate<0||outputRate<0)throw new IllegalArgumentException("invalid rate"); }
    }
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Gson gson=new Gson();
    private final Store store; private final int cap;
    private final ConcurrentMap<Provider,FailureGate> breakers=new ConcurrentHashMap<>();
    AiClient(Store store,int cap){this.store=store;this.cap=cap;}
    Decision classify(Provider p,String prompt,String text,long deadlineNanos){
        if(!p.configured())return Decision.of(Verdict.UNAVAILABLE);
        long left=deadlineNanos-System.nanoTime();if(left<=0)return Decision.of(Verdict.UNAVAILABLE);
        FailureGate gate=breakers.computeIfAbsent(p,ignored->new FailureGate(3,TimeUnit.SECONDS.toNanos(30)));
        FailureGate.Ticket ticket=gate.enter(System.nanoTime());if(ticket==null)return Decision.of(Verdict.UNAVAILABLE);
        String day=Policy.day(System.currentTimeMillis()); boolean reserved=false, success=false, attempted=false; long in=0,out=0;
        try {
            reserved=store.reserveRequest(day,cap);if(!reserved)return Decision.of(Verdict.UNAVAILABLE);
            left=deadlineNanos-System.nanoTime();if(left<=0)return Decision.of(Verdict.UNAVAILABLE);
            JsonObject payload=new JsonObject(); HttpRequest.Builder req=HttpRequest.newBuilder(URI.create(p.endpoint)).timeout(Duration.ofNanos(left)).header("Content-Type","application/json").header("Accept","application/json");
            if(p.type.equals("GEMINI")){
                JsonObject system=new JsonObject();system.add("parts",parts(prompt));payload.add("systemInstruction",system);
                JsonObject user=new JsonObject();user.addProperty("role","user");user.add("parts",parts(text));JsonArray contents=new JsonArray();contents.add(user);payload.add("contents",contents);
                JsonObject cfg=new JsonObject();cfg.addProperty("temperature",0);cfg.addProperty("maxOutputTokens",p.outputLimit);cfg.addProperty("responseMimeType","application/json");payload.add("generationConfig",cfg);
                if(!p.keyEnv.isBlank())req.header("x-goog-api-key",System.getenv(p.keyEnv));
            }else{
                payload.addProperty("model",p.model);JsonArray messages=new JsonArray();messages.add(msg("system",prompt));messages.add(msg("user",text));payload.add("messages",messages);
                if(!p.outputLimitField.equals("none"))payload.addProperty(p.outputLimitField,p.outputLimit);
                if(!p.keyEnv.isBlank())req.header("Authorization","Bearer "+System.getenv(p.keyEnv));
            }
            if(!p.extraHeader.isBlank())req.header(p.extraHeader,System.getenv(p.extraEnv));
            attempted=true;CompletableFuture<HttpResponse<byte[]>> future=http.sendAsync(req.POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload))).build(),info->new LimitedBody(65536));
            HttpResponse<byte[]> result;
            try { long remaining=deadlineNanos-System.nanoTime();if(remaining<=0)throw new TimeoutException();result=future.get(remaining,TimeUnit.NANOSECONDS); }
            finally { if(!future.isDone())future.cancel(true); }
            if(result.statusCode()!=200||result.body().length>65536||System.nanoTime()>deadlineNanos)return Decision.of(Verdict.UNAVAILABLE);
            JsonObject body=JsonParser.parseString(new String(result.body(),java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();String content;
            if(p.type.equals("GEMINI")){
                JsonObject usage=body.getAsJsonObject("usageMetadata");in=num(usage,"promptTokenCount");out=num(usage,"candidatesTokenCount")+num(usage,"thoughtsTokenCount");
                JsonObject candidate=body.getAsJsonArray("candidates").get(0).getAsJsonObject();
                if(candidate.has("finishReason")&&!candidate.get("finishReason").getAsString().equals("STOP"))return Decision.of(Verdict.UNAVAILABLE);
                StringBuilder sb=new StringBuilder();for(JsonElement e:candidate.getAsJsonObject("content").getAsJsonArray("parts")){JsonObject part=e.getAsJsonObject();if(part.has("thought")&&part.get("thought").getAsBoolean())continue;if(part.has("text"))sb.append(part.get("text").getAsString());}content=sb.toString();
            }else{
                JsonObject usage=body.getAsJsonObject("usage");in=num(usage,"prompt_tokens");out=num(usage,"completion_tokens");
                JsonObject choice=body.getAsJsonArray("choices").get(0).getAsJsonObject();if(choice.has("finish_reason")&&!choice.get("finish_reason").isJsonNull()&&!choice.get("finish_reason").getAsString().equals("stop"))return Decision.of(Verdict.UNAVAILABLE);
                content=choice.getAsJsonObject("message").get("content").getAsString();
            }
            Decision d=StrictDecision.parse(content);success=d.verdict()!=Verdict.UNAVAILABLE;return d;
        }catch(InterruptedException e){Thread.currentThread().interrupt();return Decision.of(Verdict.UNAVAILABLE);}catch(Exception e){return Decision.of(Verdict.UNAVAILABLE);}
        finally{if(attempted)gate.complete(ticket,success,System.nanoTime());else gate.abandon(ticket);if(reserved)try{store.usage(day,success,in,out,(in*p.inputRate+out*p.outputRate)/1_000_000.0);}catch(Exception ignored){}}
    }
    private static JsonObject msg(String role,String text){JsonObject o=new JsonObject();o.addProperty("role",role);o.addProperty("content",text);return o;}
    private static JsonArray parts(String text){JsonArray a=new JsonArray();JsonObject o=new JsonObject();o.addProperty("text",text);a.add(o);return a;}
    private static long num(JsonObject obj,String key){try{return obj==null?0:Math.max(0,obj.get(key).getAsLong());}catch(Exception e){return 0;}}
}
