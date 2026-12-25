package com.game.common.token;

import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.LongSupplier;

/**
 * 后台发给场景的在线玩家命令的签名（同 mmorpg {@code gm_player_command_security.h}，签出来逐字节相同）：后台用 {@link #sign} 签，场景用实例校验。
 *
 * <p>{@code auth} = 操作人|Unix 秒|nonce|签名，签名走 {@link GmRequestAuth}：目标是场景节点号，原因段是固定前缀加上清空 {@code auth} 后
 * 整条命令的摘要，改命令里任何一项都得重签。时刻就是命令冻结的时刻，不能靠重签给旧命令续命；nonce 就是命令号，同一条命令在一个节点上只过得了一次。
 */
public final class GmPlayerCommandAuth {

    /** 两端共用的密钥；短于 {@value #MIN_SECRET_BYTES} 字节当没配，这条通道就关着。 */
    public static final String SECRET_ENV = "MMORPG_GM_PLAYER_COMMAND_SECRET";
    public static final int MIN_SECRET_BYTES = 32;
    /** 命令从冻结到场景收到最多隔这么久。 */
    public static final long MAX_AGE_SECONDS = 300;

    private static final String METHOD = "/scene_node.SceneNodeGrpc/GmExecutePlayerCommand";
    private static final String REASON_PREFIX = "gm-player-command-v1\n";
    private static final int MAX_REASON_BYTES = 1000;

    private final GmRequestAuth auth;
    private final int nodeId;

    /**
     * @param secret     环境变量 {@value #SECRET_ENV} 的值；没配或太短时一律拒
     * @param nodeId     本场景节点号
     * @param nowSeconds Unix 秒
     */
    public GmPlayerCommandAuth(String secret, int nodeId, LongSupplier nowSeconds) {
        this.auth = new GmRequestAuth(configured(secret) ? bytes(secret) : null, MAX_AGE_SECONDS, nowSeconds);
        this.nodeId = nodeId;
    }

    /** 密钥配了没有。 */
    public static boolean configured(String secret) {
        return secret != null && bytes(secret).length >= MIN_SECRET_BYTES;
    }

    /** 给命令签名；签名之后不能再改。 */
    public static GmExecutePlayerCommandRequest sign(GmExecutePlayerCommandRequest command, String secret) {
        String issued = issuedSeconds(command);
        String nonce = Long.toUnsignedString(command.getCommandId());
        String signature = GmRequestAuth.sign(bytes(secret), GmRequestAuth.canonical(METHOD, Integer.toUnsignedString(command.getTargetNodeId()),
                command.getOperator(), issued, nonce, reason(command)));
        return command.toBuilder().setAuth(String.join("|", command.getOperator(), issued, nonce, signature)).build();
    }

    /** 命令完整、是发给本节点的、没过期、签名对、第一次来，才是 {@link GmRequestAuth.Result#OK}。 */
    public GmRequestAuth.Result verify(GmExecutePlayerCommandRequest command) {
        String[] parts = command.getAuth().split("\\|", -1);
        if (parts.length != 4 || !parts[0].equals(command.getOperator()) || command.getTargetNodeId() != nodeId || !complete(command)) {
            return GmRequestAuth.Result.MALFORMED_ENVELOPE;
        }
        if (!parts[1].equals(issuedSeconds(command))) {
            return GmRequestAuth.Result.TIMESTAMP_OUT_OF_WINDOW;
        }
        return auth.verify(METHOD, Integer.toUnsignedString(nodeId), new GmRequestAuth.Envelope(parts[0], parts[1], parts[2], parts[3]),
                reason(command));
    }

    private static boolean complete(GmExecutePlayerCommandRequest command) {
        return command.getCommandId() != 0 && command.getPlayerId() != 0 && command.getExpectedSessionId() != 0
                && command.getExpectedLoginGeneration() != 0 && !command.getReason().isEmpty() && command.getReasonBytes().size() <= MAX_REASON_BYTES
                && command.getCommandCase() != GmExecutePlayerCommandRequest.CommandCase.COMMAND_NOT_SET;
    }

    private static String issuedSeconds(GmExecutePlayerCommandRequest command) {
        return Long.toUnsignedString(Long.divideUnsigned(command.getIssuedAtMs(), 1000));
    }

    private static String reason(GmExecutePlayerCommandRequest command) {
        return REASON_PREFIX + digest(command);
    }

    /** 清空 {@code auth} 后按确定性次序编码的 SHA-256，小写 hex。 */
    static String digest(GmExecutePlayerCommandRequest command) {
        GmExecutePlayerCommandRequest unsigned = command.toBuilder().clearAuth().build();
        byte[] wire = new byte[unsigned.getSerializedSize()];
        CodedOutputStream out = CodedOutputStream.newInstance(wire);
        out.useDeterministicSerialization();
        try {
            unsigned.writeTo(out);
            out.checkNoSpaceLeft();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wire));
        } catch (IOException | NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the player command cannot be encoded or hashed", impossible);
        }
    }

    private static byte[] bytes(String secret) {
        return secret.strip().getBytes(StandardCharsets.UTF_8);
    }
}
