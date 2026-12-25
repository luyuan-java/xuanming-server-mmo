package com.game.scene.testing;

import com.game.proto.CraftProxyStallInfo;
import com.game.scene.craft.CraftProxyStallDirectory;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongFunction;

/**
 * 假的代打摊位目录（生产是同区共享的 Redis Hash）：缺省写入当场落地并确认、现读当场作答。{@link #holdWrites} 之后写入挂起，由测试决定
 * 落不落地、确不确认；{@link #reads} 可以换掉。口碑与热榜不走这里（接口的缺省空实现）。
 *
 * <p>只在一个线程上用（测试线程）。
 */
public final class FakeProxyStallStore implements CraftProxyStallDirectory.BackingStore {

    /** 发出来的一次写入；{@code payload} 为 null = 删除。 */
    public record Write(long masterId, byte[] payload, CompletableFuture<Void> done) {
    }

    /** 目录此刻的内容（宗师号 → {@link CraftProxyStallInfo} 字节）。 */
    public final Map<Long, byte[]> entries = new HashMap<>();
    /** 到目前为止发出来的全部写入，按发出顺序。 */
    public final List<Write> writes = new ArrayList<>();
    public boolean holdWrites;
    /** 现读的口。 */
    public LongFunction<CompletionStage<byte[]>> reads = id -> CompletableFuture.completedFuture(entries.get(id));

    @Override
    public CompletionStage<Void> putAsync(long masterPlayerId, byte[] payload) {
        return write(masterPlayerId, payload);
    }

    @Override
    public CompletionStage<Void> removeAsync(long masterPlayerId) {
        return write(masterPlayerId, null);
    }

    @Override
    public CompletionStage<byte[]> readAsync(long masterPlayerId) {
        return reads.apply(masterPlayerId);
    }

    private CompletionStage<Void> write(long masterId, byte[] payload) {
        Write write = new Write(masterId, payload, new CompletableFuture<>());
        writes.add(write);
        if (!holdWrites) {
            land(write);
        }
        return write.done();
    }

    /** 让一次写入落地并确认。 */
    public void land(Write write) {
        if (write.payload() != null) {
            entries.put(write.masterId(), write.payload());
        } else {
            entries.remove(write.masterId());
        }
        write.done().complete(null);
    }

    /** 直接改目录里的一条，不经本节点的发布（等于别的节点写的）。 */
    public void put(CraftProxyStallInfo stall) {
        entries.put(stall.getMasterPlayerId(), stall.toByteArray());
    }

    /** 目录里这名宗师的摊位；没有为 null。 */
    public CraftProxyStallInfo stall(long masterId) {
        try {
            byte[] payload = entries.get(masterId);
            return payload == null ? null : CraftProxyStallInfo.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 整表读的结果（键同生产：宗师号的无符号十进制）。 */
    public Map<String, byte[]> snapshot() {
        Map<String, byte[]> out = new HashMap<>();
        entries.forEach((id, payload) -> out.put(Long.toUnsignedString(id), payload));
        return out;
    }
}
