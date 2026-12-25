package com.game.payment.channel;

import com.game.common.deadline.Deadline;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 有总时限、有应答体上限的 HTTP 调用，渠道与商城客户端共用。 */
public final class BoundedHttp {

    private BoundedHttp() {
    }

    /**
     * 发送并读完应答。建连、应答头、应答体共用一个截止：{@code HttpRequest.timeout} 只管到应答头，对端发一半正文就卡住的话，
     * 工作线程会被一直占住，几笔这样的调用就能占满整个线程池。应答体超过上限立即取消，不接收无限长的错误页。
     */
    public static HttpResponse<byte[]> exchange(HttpClient http, HttpRequest request, int maxBodyBytes, Deadline deadline)
            throws IOException {
        if (deadline.expired()) {
            throw new HttpTimeoutException("call budget is already used up");
        }
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request, info -> new LimitedBody(maxBodyBytes));
        try {
            return pending.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new HttpTimeoutException("no complete answer within the call budget");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException("http exchange failed", e.getCause());
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for the answer");
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final int maxBytes;
        private Flow.Subscription subscription;
        private int received;
        private boolean rejected;

        LimitedBody(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> chunks) {
            if (rejected) {
                return;
            }
            for (ByteBuffer chunk : chunks) {
                if (chunk.remaining() > maxBytes - received) {
                    rejected = true;
                    subscription.cancel();
                    delegate.onError(new IOException("answer is larger than " + maxBytes + " bytes"));
                    return;
                }
                received += chunk.remaining();
            }
            delegate.onNext(chunks);
        }

        @Override
        public void onError(Throwable error) {
            if (!rejected) {
                delegate.onError(error);
            }
        }

        @Override
        public void onComplete() {
            if (!rejected) {
                delegate.onComplete();
            }
        }
    }
}
