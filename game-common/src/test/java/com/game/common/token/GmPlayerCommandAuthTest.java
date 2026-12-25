package com.game.common.token;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.token.GmRequestAuth.Result;
import com.game.proto.GmAddCurrencyRequest;
import com.game.proto.GmDeductCurrencyRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** 在线玩家命令的签名：与 mmorpg 的共用向量逐字节相同，改哪一项都不认，同一条只过一次。 */
class GmPlayerCommandAuthTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final int NODE = 7;
    private long now = 1_700_000_000L;

    private static GmExecutePlayerCommandRequest command() {
        return GmExecutePlayerCommandRequest.newBuilder().setCommandId(9007199254740993L).setPlayerId(9007199254740995L)
                .setOperator("gm-test").setReason("test-only").setTargetNodeId(NODE).setExpectedSessionId(10)
                .setExpectedLoginGeneration(9007199254740999L).setIssuedAtMs(1_700_000_000_123L)
                .setAddCurrency(GmAddCurrencyRequest.newBuilder().setCurrencyType(2).setAmount(123456)).build();
    }

    private GmPlayerCommandAuth auth(String secret) {
        return new GmPlayerCommandAuth(secret, NODE, () -> now);
    }

    @Test
    void 与主仓共用的签名向量逐字节相同() {
        assertThat(GmPlayerCommandAuth.digest(command())).isEqualTo("596cbd6cc4d472b1ee7bcf964d1f8c990b99ee5d734b3e93c63b4b46b6bd1078");
        GmExecutePlayerCommandRequest signed = GmPlayerCommandAuth.sign(command(), SECRET);
        assertThat(signed.getAuth()).isEqualTo(
                "gm-test|1700000000|9007199254740993|dedbaa0b050bd6dba806c474571f1adf395fc840e9470f347932fc8d44fea056");
        assertThat(auth(SECRET).verify(signed)).isEqualTo(Result.OK);
    }

    @Test
    void 签完再改任何一项都不认() {
        GmExecutePlayerCommandRequest signed = GmPlayerCommandAuth.sign(command(), SECRET);
        List<UnaryOperator<GmExecutePlayerCommandRequest.Builder>> changes = List.of(
                b -> b.setCommandId(1), b -> b.setPlayerId(1), b -> b.setReason("another reason"), b -> b.setOperator("another-operator"),
                b -> b.setTargetNodeId(8), b -> b.setExpectedSessionId(11), b -> b.setExpectedLoginGeneration(1),
                b -> b.setIssuedAtMs(1_700_000_000_124L), b -> b.setIssuedAtMs(1_700_000_001_123L),
                b -> b.setAddCurrency(GmAddCurrencyRequest.newBuilder().setCurrencyType(2).setAmount(123457)),
                b -> b.setDeductCurrency(GmDeductCurrencyRequest.newBuilder().setCurrencyType(2).setAmount(123456)),
                GmExecutePlayerCommandRequest.Builder::clearCommand);
        assertThat(changes).allSatisfy(change ->
                assertThat(auth(SECRET).verify(change.apply(signed.toBuilder()).build())).isNotEqualTo(Result.OK));
    }

    @Test
    void 没配密钥_重复_过期都拒() {
        GmExecutePlayerCommandRequest signed = GmPlayerCommandAuth.sign(command(), SECRET);
        assertThat(auth(null).verify(signed)).isEqualTo(Result.SECRET_NOT_CONFIGURED);
        assertThat(auth("short-key").verify(signed)).as("太短当没配").isEqualTo(Result.SECRET_NOT_CONFIGURED);

        GmPlayerCommandAuth auth = auth(SECRET);
        assertThat(auth.verify(signed)).isEqualTo(Result.OK);
        assertThat(auth.verify(signed)).isEqualTo(Result.REPLAYED_NONCE);

        now += 301;
        assertThat(auth(SECRET).verify(signed)).isEqualTo(Result.TIMESTAMP_OUT_OF_WINDOW);
        now -= 602;
        assertThat(auth(SECRET).verify(signed)).isEqualTo(Result.TIMESTAMP_OUT_OF_WINDOW);
    }
}
