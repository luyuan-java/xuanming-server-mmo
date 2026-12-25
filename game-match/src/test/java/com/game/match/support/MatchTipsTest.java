package com.game.match.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.RequestBattleTicketResponse;
import com.game.proto.TipInfoMessage;
import com.game.proto.match.ChallengePlayerResponse;
import com.game.proto.match.JoinQueueResponse;
import com.game.proto.match.RespondChallengeResponse;
import com.game.proto.match.WatchBattleResponse;
import com.game.table.MatchErrorTip;
import java.io.ByteArrayOutputStream;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 匹配回给客户端的 tip：每个发生点的码照规格的表另抄一份（match-spec §2.2、§4.1、§6.1、§8.2；与基线 {@code go/match/internal/logic/*.go} 的
 * {@code tipErr(...)} 逐条对过），并钉住只发码、不带文字。
 */
class MatchTipsTest {

    /** 规格表：发生点 → 码。 */
    private static final Map<MatchTip, Integer> EXPECTED = new LinkedHashMap<>();

    static {
        EXPECTED.put(MatchTip.NO_IDENTITY, 16004);
        EXPECTED.put(MatchTip.BUSY, 16004);
        EXPECTED.put(MatchTip.CHALLENGE_INVITE_PUSH_FAILED, 16004);
        EXPECTED.put(MatchTip.JOIN_IN_BATTLE, 16000);
        EXPECTED.put(MatchTip.JOIN_ALREADY_QUEUED, 16001);
        EXPECTED.put(MatchTip.JOIN_MODE_NOT_OPEN, 16002);
        EXPECTED.put(MatchTip.JOIN_TEAM_SIZE_NOT_CONFIGURED, 16003);
        EXPECTED.put(MatchTip.JOIN_TEAM_SIZE_OVER_LIMIT, 16002);
        EXPECTED.put(MatchTip.JOIN_TEAM_SIZE_REQUIRES_GLOBAL, 16002);
        EXPECTED.put(MatchTip.JOIN_NOT_IN_SCENE, 16020);
        EXPECTED.put(MatchTip.CHALLENGE_SELF, 16007);
        EXPECTED.put(MatchTip.CHALLENGE_SELF_BUSY, 16010);
        EXPECTED.put(MatchTip.CHALLENGE_TARGET_BUSY, 16009);
        EXPECTED.put(MatchTip.CHALLENGE_TARGET_OFFLINE, 16008);
        EXPECTED.put(MatchTip.CHALLENGE_PENDING, 16011);
        EXPECTED.put(MatchTip.CHALLENGE_EXPIRED, 16012);
        EXPECTED.put(MatchTip.CHALLENGE_NOT_TARGET, 16013);
        EXPECTED.put(MatchTip.CHALLENGE_CHALLENGER_BUSY, 16012);
        EXPECTED.put(MatchTip.CHALLENGE_RESPONDER_BUSY, 16010);
        EXPECTED.put(MatchTip.REISSUE_BATTLE_GONE, 1005);
        EXPECTED.put(MatchTip.REISSUE_BATTLE_UNAVAILABLE, 1003);
        EXPECTED.put(MatchTip.CHALLENGE_INVALID_RULES, 1005);
        EXPECTED.put(MatchTip.CHALLENGE_PRESET_INVALID, MatchErrorTip.match_error.kMatchRankedPresetInvalid_VALUE);
        // 163 观战（spectate-spec §3.2）
        EXPECTED.put(MatchTip.WATCH_QUEUED, 16014);
        EXPECTED.put(MatchTip.WATCH_IN_BATTLE, 16015);
        EXPECTED.put(MatchTip.WATCH_ALREADY, 16016);
        EXPECTED.put(MatchTip.WATCH_NO_BATTLE, 16017);
        EXPECTED.put(MatchTip.WATCH_NOT_FOUND, 16018);
        EXPECTED.put(MatchTip.WATCH_NOT_WATCHABLE, 16018);
        EXPECTED.put(MatchTip.WATCH_OFFLINE, 16019);
        // 满员码由导表器在 match_error 段发号，这里不手抄数字（数值落点由下面「码取自导表生成的枚举」一条守住）
        EXPECTED.put(MatchTip.WATCH_FULL, MatchErrorTip.match_error.kMatchSpectateFull_VALUE);
    }

    @Test
    void 规格表覆盖全部发生点_不多不少() {
        assertThat(EXPECTED.keySet()).containsExactlyInAnyOrderElementsOf(EnumSet.allOf(MatchTip.class));
    }

    @Test
    void 每个发生点的码与规格表相同_线上只有id这一个字段() {
        EXPECTED.forEach((tip, code) -> {
            assertThat(tip.code()).as(tip + " 的码").isEqualTo(code);
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            wire.write(0x08);
            writeVarint(wire, code);
            assertThat(tip.proto().toByteArray()).as(tip + " 的线上字节").isEqualTo(wire.toByteArray());
        });
    }

    @Test
    void 码取自导表生成的枚举_数值与契约一致() {
        assertThat(MatchTips.IN_BATTLE).isEqualTo(16000);
        assertThat(MatchTips.ALREADY_QUEUED).isEqualTo(16001);
        assertThat(MatchTips.MODE_NOT_OPEN).isEqualTo(16002);
        assertThat(MatchTips.TEAM_SIZE_NOT_CONFIGURED).isEqualTo(16003);
        assertThat(MatchTips.INTERNAL).isEqualTo(16004);
        assertThat(MatchTips.CHALLENGE_SELF).isEqualTo(16007);
        assertThat(MatchTips.CHALLENGE_TARGET_OFFLINE).isEqualTo(16008);
        assertThat(MatchTips.CHALLENGE_TARGET_BUSY).isEqualTo(16009);
        assertThat(MatchTips.CHALLENGE_SELF_BUSY).isEqualTo(16010);
        assertThat(MatchTips.CHALLENGE_PENDING).isEqualTo(16011);
        assertThat(MatchTips.CHALLENGE_EXPIRED).isEqualTo(16012);
        assertThat(MatchTips.CHALLENGE_NOT_TARGET).isEqualTo(16013);
        assertThat(MatchTips.NOT_IN_SCENE).isEqualTo(16020);
        assertThat(MatchTips.SERVICE_UNAVAILABLE).isEqualTo(1003);
        assertThat(MatchTips.INVALID_PARAMETER).isEqualTo(1005);
        assertThat(MatchTips.SPECTATE_WHILE_QUEUED).isEqualTo(16014);
        assertThat(MatchTips.SPECTATE_WHILE_IN_BATTLE).isEqualTo(16015);
        assertThat(MatchTips.ALREADY_WATCHING).isEqualTo(16016);
        assertThat(MatchTips.NO_WATCHABLE_BATTLE).isEqualTo(16017);
        assertThat(MatchTips.BATTLE_NOT_WATCHABLE).isEqualTo(16018);
        assertThat(MatchTips.SPECTATE_OFFLINE).isEqualTo(16019);
        assertThat(MatchTips.BATTLE_ROOM_NOT_FOUND).as("battle 回的「房间不存在」：只用来解读 addObserver 的应答").isEqualTo(1004);
        assertThat(MatchTips.SPECTATE_FULL).as("满员码取自导表生成的枚举").isEqualTo(MatchErrorTip.match_error.kMatchSpectateFull_VALUE);
        assertThat(MatchTips.SPECTATE_FULL).as("满员码落在 match_error 段（base=16000 width=1000）").isBetween(MatchTips.IN_BATTLE, MatchTips.IN_BATTLE + 999)
                .as("不与已有的匹配码撞号").isNotIn(MatchTips.IN_BATTLE, MatchTips.ALREADY_QUEUED, MatchTips.MODE_NOT_OPEN, MatchTips.TEAM_SIZE_NOT_CONFIGURED,
                        MatchTips.INTERNAL, MatchTips.CHALLENGE_SELF, MatchTips.CHALLENGE_TARGET_OFFLINE, MatchTips.CHALLENGE_TARGET_BUSY,
                        MatchTips.CHALLENGE_SELF_BUSY, MatchTips.CHALLENGE_PENDING, MatchTips.CHALLENGE_EXPIRED, MatchTips.CHALLENGE_NOT_TARGET,
                        MatchTips.NOT_IN_SCENE, MatchTips.SPECTATE_WHILE_QUEUED, MatchTips.SPECTATE_WHILE_IN_BATTLE, MatchTips.ALREADY_WATCHING,
                        MatchTips.NO_WATCHABLE_BATTLE, MatchTips.BATTLE_NOT_WATCHABLE, MatchTips.SPECTATE_OFFLINE);
    }

    @Test
    void 永不发出的两个码不在发生点里_1004与1006也不会由match发给客户端() {
        for (MatchTip tip : MatchTip.values()) {
            assertThat(tip.code()).as(tip.name()).isNotIn(16005, 16006, 1004, 1006);
        }
    }

    @Test
    void 排队被拒_error_code与error_message同值_票号为空() {
        JoinQueueResponse response = MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);

        assertThat(response.getErrorCode()).isEqualTo(16002).isEqualTo(response.getErrorMessage().getId());
        assertThat(response.getErrorMessage().getParametersList()).isEmpty();
        assertThat(response.getQueueTicket()).isEmpty();
    }

    @Test
    void 已在队列中_带现有票号_读不到时留空() {
        JoinQueueResponse withTicket = MatchTips.joinAlreadyQueued("6f1c2d3e-0000-4000-8000-000000000001");
        JoinQueueResponse unknown = MatchTips.joinAlreadyQueued(null);

        assertThat(withTicket.getErrorCode()).isEqualTo(16001).isEqualTo(withTicket.getErrorMessage().getId());
        assertThat(withTicket.getErrorMessage().getParametersList()).isEmpty();
        assertThat(withTicket.getQueueTicket()).isEqualTo("6f1c2d3e-0000-4000-8000-000000000001");
        assertThat(unknown.getErrorCode()).isEqualTo(16001);
        assertThat(unknown.getQueueTicket()).isEmpty();
        assertThat(MatchTips.joinAlreadyQueued("").getQueueTicket()).isEmpty();
    }

    @Test
    void 排队受理_error_code为0_不带error_message_只有票号() throws Exception {
        JoinQueueResponse response = MatchTips.joinAccepted("t-1");

        assertThat(response.getErrorCode()).isZero();
        assertThat(response.hasErrorMessage()).as("成功应答体里绝不能出现 error_message").isFalse();
        assertThat(response.getQueueTicket()).isEqualTo("t-1");
        // 线上只有字段 2
        assertThat(response.toByteArray()).isEqualTo(new byte[] {0x12, 0x03, 't', '-', '1'});
        assertThatThrownBy(() -> MatchTips.joinAccepted("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MatchTips.joinAccepted(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 切磋的应答体() {
        ChallengePlayerResponse rejected = MatchTips.challengeRejected(MatchTip.CHALLENGE_PENDING);
        ChallengePlayerResponse sent = MatchTips.challengeSent(Long.MIN_VALUE + 9);
        RespondChallengeResponse expired = MatchTips.respondRejected(MatchTip.CHALLENGE_CHALLENGER_BUSY);

        assertThat(rejected.getChallengeId()).isZero();
        assertThat(rejected.getErrorMessage()).isEqualTo(tip(16011));
        assertThat(sent.getChallengeId()).isEqualTo(Long.MIN_VALUE + 9);
        assertThat(sent.hasErrorMessage()).isFalse();
        assertThat(expired.getErrorMessage()).as("与「已过期」同码").isEqualTo(tip(16012));
        assertThatThrownBy(() -> MatchTips.challengeSent(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 补签被match拒绝_只有error_message_没有assignment() {
        RequestBattleTicketResponse gone = MatchTips.reissueRejected(MatchTip.REISSUE_BATTLE_GONE);
        RequestBattleTicketResponse unavailable = MatchTips.reissueRejected(MatchTip.REISSUE_BATTLE_UNAVAILABLE);

        assertThat(gone.getErrorMessage()).isEqualTo(tip(1005));
        assertThat(gone.hasAssignment()).isFalse();
        assertThat(unavailable.getErrorMessage()).isEqualTo(tip(1003));
        assertThat(MatchTips.reissueRejected(MatchTip.NO_IDENTITY).getErrorMessage()).isEqualTo(tip(16004));
    }

    @Test
    void 观战被拒_只有error_message_battle_id为0() throws Exception {
        WatchBattleResponse queued = MatchTips.watchRejected(MatchTip.WATCH_QUEUED);
        WatchBattleResponse busy = MatchTips.watchRejected(MatchTip.BUSY);

        assertThat(queued.getErrorMessage()).isEqualTo(tip(16014));
        assertThat(queued.getBattleId()).isZero();
        assertThat(busy.getErrorMessage()).isEqualTo(tip(16004));
        for (MatchTip tip : new MatchTip[] {MatchTip.WATCH_IN_BATTLE, MatchTip.WATCH_ALREADY, MatchTip.WATCH_NO_BATTLE, MatchTip.WATCH_NOT_FOUND,
                MatchTip.WATCH_NOT_WATCHABLE, MatchTip.WATCH_OFFLINE, MatchTip.WATCH_FULL, MatchTip.NO_IDENTITY}) {
            WatchBattleResponse rejected = MatchTips.watchRejected(tip);
            assertThat(rejected.getErrorMessage()).as(tip.name()).isEqualTo(tip.proto());
            assertThat(rejected.getBattleId()).as(tip.name()).isZero();
        }
    }

    @Test
    void 观战成功_只有battle_id与delivery_不带error_message_无符号大号原样() {
        WatchBattleResponse accepted = MatchTips.watchAccepted(77);
        WatchBattleResponse big = MatchTips.watchAccepted(Long.MIN_VALUE + 5);

        assertThat(accepted.getBattleId()).isEqualTo(77);
        assertThat(accepted.hasErrorMessage()).as("成功应答里绝不能有 error_message").isFalse();
        assertThat(accepted.toByteArray()).as("字段 1（varint）= 77，字段 4（varint）= DIRECT").isEqualTo(new byte[] {0x08, 77, 0x20, 1});
        assertThat(Long.toUnsignedString(big.getBattleId())).isEqualTo("9223372036854775813");
        assertThatThrownBy(() -> MatchTips.watchAccepted(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 观战转大厅档_delivery是LOBBY_带凭证_不带error_message() {
        WatchBattleResponse lobby = MatchTips.watchLobby(77, com.google.protobuf.ByteString.copyFromUtf8("ticket"));

        assertThat(lobby.getBattleId()).isEqualTo(77);
        assertThat(lobby.getDelivery()).isEqualTo(com.game.proto.match.eSpectateDelivery.SPECTATE_DELIVERY_LOBBY);
        assertThat(lobby.getSpectateTicket().toStringUtf8()).isEqualTo("ticket");
        assertThat(lobby.hasErrorMessage()).isFalse();
        assertThatThrownBy(() -> MatchTips.watchLobby(0, com.google.protobuf.ByteString.EMPTY)).isInstanceOf(IllegalArgumentException.class);
    }

    private static TipInfoMessage tip(int id) {
        return TipInfoMessage.newBuilder().setId(id).build();
    }

    private static void writeVarint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }
}
