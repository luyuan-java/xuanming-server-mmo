package com.game.match.global;

/** 点名成局意图 {@code match_global_direct_intent.kind} 的全部取值（落库字段，号不复用；与 Go {@code authority/direct_admission.go} 同号同义）。 */
public final class DirectIntentKinds {
    /** 整队开战（玩家点「开始」）。 */
    public static final int PLAYER_LAUNCH=1;
    /** 帮会历练，业务键 = 帮会号 + 原启动请求号。 */
    public static final int GUILD_ACTIVITY=2;
    /** 切磋，业务键 = 应战人 + 挑战号。 */
    public static final int CHALLENGE=3;
    /** 群仙问道赛对阵。 */
    public static final int TOURNAMENT=4;
    /** 瑞兽迎春。 */
    public static final int FESTIVAL_BEAST=5;
    /** 帮战（攻城与守旗阵踢馆），业务键 = 进攻方帮会号 + 原请求号。 */
    public static final int GUILD_WAR=6;
    /** 江湖生死状，业务键 = 发起方队长 + 战书号。 */
    public static final int JIANGHU_DUEL=7;
    /** 万象残局坊，业务键 = 玩家 + 客户端请求号。 */
    public static final int TACTICAL_PUZZLE=8;

    private DirectIntentKinds(){}
    public static boolean valid(int kind){return kind>=PLAYER_LAUNCH&&kind<=TACTICAL_PUZZLE;}
    /**
     * 发起者就是名单里的本人、意图行带他的归属：建意图与重放都核会话归属。其余由服务端按业务键发起，归属两列恒空，归属只在名单逐张票上核——
     * 业务键里的 owner_id 可能是帮会号，拿去锁玩家行必然失败。
     */
    public static boolean ownedBySession(int kind){return kind==PLAYER_LAUNCH||kind==CHALLENGE||kind==TACTICAL_PUZZLE;}
}
