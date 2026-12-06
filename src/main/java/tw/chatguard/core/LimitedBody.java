package tw.chatguard.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** Bound upstream response memory before decoding untrusted JSON. */
public final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final int limit;private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
    private final CompletableFuture<byte[]> result=new CompletableFuture<>();private Flow.Subscription subscription;
    public LimitedBody(int limit){if(limit<1)throw new IllegalArgumentException();this.limit=limit;}
    @Override public CompletionStage<byte[]> getBody(){return result;}
    @Override public void onSubscribe(Flow.Subscription s){if(subscription!=null){s.cancel();return;}subscription=s;s.request(1);}
    @Override public void onNext(List<ByteBuffer> items){
        if(result.isDone()){subscription.cancel();return;}
        for(ByteBuffer b:items){if(b.remaining()>limit-bytes.size()){subscription.cancel();result.completeExceptionally(new IOException("response too large"));return;}byte[] part=new byte[b.remaining()];b.get(part);bytes.writeBytes(part);}
        subscription.request(1);
    }
    @Override public void onError(Throwable error){result.completeExceptionally(error);}
    @Override public void onComplete(){result.complete(bytes.toByteArray());}
}
