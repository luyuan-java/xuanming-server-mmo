package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.match.CreateTournamentSquadResponse;
import com.game.proto.match.RespondTournamentInviteResponse;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentSquadView;
import com.game.robot.client.RobotClient;
import com.game.robot.client.RobotException;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.scenario.MatchSupport.Bot;
import com.google.protobuf.Message;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 群仙问道赛报名（对应 mmorpg robot 的 {@code mode: tournament-registration-smoke}）：一支队从建队到锁定报名，盯的是参赛等级——
 * 等级不足的号建队、接受邀请都被拒（16079），GM 升级、scene 存盘之后同样的请求才成功。
 * <ol>
 *   <li>队长登录读总览；不在报名期就用 GM 推到报名期；</li>
 *   <li>队员与一个 1 级号登录；1 级号建队 → 16079；</li>
 *   <li>GM 把队长与队员升到参赛等级（规则表 {@code min_level}），队长建队；</li>
 *   <li>1 级号被邀请、接受 → 16079；</li>
 *   <li>队员入队、全员首发、锁定报名；</li>
 *   <li>队长的总览里是这支已报名的战队，1 级号不在任何战队里。</li>
 * </ol>
 * 规则表的参赛等级是 1 时没有这道门槛，跳过两次拒绝。结果行 {@code TOURNAMENT_REGISTRATION_SMOKE_OK squad_id=… season=… members=… elapsed=…s}。
 */
public final class TournamentRegistrationScenario extends TournamentScenario {

    public TournamentRegistrationScenario(RobotClient client, PlayerFlow flow, MessageIdRegistry registry, String accountPrefix, String runTag,
                                          Duration requestTimeout) {
        super("TOURNAMENT_REGISTRATION_SMOKE", "tr", client, flow, registry, accountPrefix, runTag, requestTimeout);
    }

    @Override
    String play() throws RobotException {
        // ---- 第 1 步：队长登录，确认在报名期 ----
        step("t1-login");
        Bot captain = login("A1");
        step("t1-overview");
        TournamentSeasonView season = rollToRegistration(captain, false);
        boolean levelGate = season.getMinLevel() > 1;

        // ---- 第 2、3 步：队员与 1 级号登录，1 级号建队 ----
        step("t2-login");
        List<Bot> members = new ArrayList<>(List.of(captain));
        while (members.size() < season.getBattleTeamSize()) {
            members.add(login("A" + (members.size() + 1)));
        }
        Bot newcomer = login("L");
        String name = squadName("冒烟");
        if (levelGate) {
            step("t3-low-level-create");
            refusedByLevel("建队", call(newcomer, "CreateTournamentSquad", createRequest(name), CreateTournamentSquadResponse.parser()));
        }

        // ---- 第 4、5 步：升级，队长建队 ----
        step("t4-gm-level");
        raiseToLevel(members, season.getMinLevel());
        step("t5-create");
        long squadId = createSquad(name, captain);

        // ---- 第 6 步：1 级号接受邀请 ----
        if (levelGate) {
            step("t6-low-level-accept");
            invite(captain, newcomer);
            refusedByLevel("接受邀请", call(newcomer, "RespondTournamentInvite", acceptRequest(squadId), RespondTournamentInviteResponse.parser()));
        }

        // ---- 第 7–9 步：入队、首发、锁定报名 ----
        step("t7-register");
        fillAndRegister(squadId, members);

        // ---- 第 10 步：从总览读回 ----
        step("t10-overview");
        TournamentSquadView mine = overview(captain).getMySquad();
        must(mine.getSquadId() == squadId && mine.getState() == TournamentSquadState.TOURNAMENT_SQUAD_STATE_REGISTERED,
                "队长的总览里是这支已报名的战队", describe(mine));
        TournamentSquadView outsider = overview(newcomer).getMySquad();
        must(outsider.getSquadId() == 0, "没入队的号不在任何战队里", describe(outsider));
        return "squad_id=" + uid(squadId) + " season=" + season.getSeasonId() + " members=" + members.size();
    }

    private void refusedByLevel(String what, Message response) throws RobotException {
        must(GuildScenario.tipOf(response) == LEVEL_TOO_LOW, "1 级号" + what + "被拒：等级不足（" + LEVEL_TOO_LOW + "）", GuildScenario.describeTip(response));
    }
}
