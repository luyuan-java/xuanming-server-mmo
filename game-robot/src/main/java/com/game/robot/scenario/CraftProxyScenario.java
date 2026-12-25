package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.CraftProxyStallInfo;
import com.game.proto.CraftSkillBookRequest;
import com.game.proto.CraftSkillBookResponse;
import com.game.proto.CraftedSkillBookEntry;
import com.game.proto.GetSkillCraftingStateRequest;
import com.game.proto.GetSkillCraftingStateResponse;
import com.game.proto.GmAddCurrencyRequest;
import com.game.proto.GmAddCurrencyResponse;
import com.game.proto.GmGrantItemRequest;
import com.game.proto.GmGrantItemResponse;
import com.game.proto.ListCraftProxyStallsRequest;
import com.game.proto.ListCraftProxyStallsResponse;
import com.game.proto.SetCraftProxyStallRequest;
import com.game.proto.SetCraftProxyStallResponse;
import com.game.proto.SkillCraftingStateSnapshot;
import com.game.proto.SkillScrollCatalogInfo;
import com.game.proto.login.LeaveGameRequest;
import com.game.proto.login.LoginEmptyResponse;
import com.game.robot.client.GameConnection;
import com.game.robot.client.RobotException;
import com.game.robot.flow.EnteredPlayer;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.flow.Timings;
import com.game.table.EquipErrorTip.equip_error;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 「宗师开摊 → 别人找他代制技能书」端到端（对应 mmorpg robot 的 craft-proxy-smoke，步骤名与结果行相同；流程见
 * {@code docs/design/craft-proxy-orders.md}）。盯的是下单那一刻服务端拿谁的摊位条款成交：宗师在本节点认他的实体，不在就只认这条请求
 * 现读到的目录条目。两个新号，步骤：
 * <ol>
 *   <li>宗师号 M、买家号 B 登录，各读一次制书状态；</li>
 *   <li>找还没开摊的 M、找一个不存在的玩家号代制 → 都是 28030；</li>
 *   <li>M 用 GM 发的残页与银两亲自制书到宗师档（每制一本制卷熟练度正好 +1）；</li>
 *   <li>M 开摊，制书代工费 {@value #SCROLL_FEE}；</li>
 *   <li>B 的摊位列表里有 M，费率与档位对得上；</li>
 *   <li>M 在线，B 最多只肯付「费率 − 1」→ 28039（条款取自 M 的实体）；</li>
 *   <li>M 正式下线（等到 LeaveGame 的回包再断开），B 重发上一步直到 28039：M 已不在本节点，这个答复只能来自现读到的目录条目
 *       （M 的实体还在退出途中时答 28030，继续等）；</li>
 *   <li>B 备好一本的料，肯付「费率」→ 成交：书上署的是 M，B 的银两正好少「制书价 + 费率」；</li>
 *   <li>同一条请求原样重发 → replayed，银两不再变；</li>
 *   <li>M 重登（还是原来那个角色）、收摊，B 再下单 → 28030。</li>
 * </ol>
 * M 的下线必须等到 LeaveGame 的回包：直接断开会走断线保留，实体留在原地照常可写，第 7 步走的就是实体那一支，场景照样通过却什么也没测到。
 * 一本要多少残页与银两读服务端回的卷宗目录，写死的只有本场景自己选的代工费与宗师档位号。需要 dev 运行模式（GM 方法放行）。
 *
 * <p>任一项不符就停（后面的步骤都依赖前面的）；结果行 {@code CRAFT_PROXY_SMOKE_OK master=…} / {@code CRAFT_PROXY_SMOKE_FAIL step=… reason=…}。
 */
public final class CraftProxyScenario {

    static final String REF = "docs/design/craft-proxy-orders.md";
    static final String MARKER = "CRAFT_PROXY_SMOKE";
    private static final String SERVICE = "SceneSkillClientPlayer";
    /** 本场景给宗师定的制书代工费（银两；合法区间见 scene 的 {@code EquipCraftQualityRules.PROXY_FEE_MIN_GOLD / MAX}，现为 50–100）。 */
    static final long SCROLL_FEE = 60L;
    /** {@code SkillCraftMasterySnapshot.tier}：1 学徒、2 巧匠、3 宗师；只有宗师能开摊。 */
    private static final int MASTER_TIER = 3;
    private static final int GOLD = 0;
    /** 247 单次最多发 99 件（scene {@code EquipmentService.grant}）。 */
    private static final int GRANT_MAX = 99;
    /** 给宗师号补银两，一次够制这么多本。 */
    private static final long GOLD_BATCH_CRAFTS = 20L;
    /** 同一个消息号连发的间隔：制书与 GM 发物在 gate 上限 5 条 / 秒（MessageLimiter 的 460、247）。 */
    private static final Duration SAME_ID_GAP = Duration.ofMillis(300);
    /** LeaveGame 回包到手后再等这么久才问：买家与宗师可能不在同一个 gate 上，离场帧要先到 scene。 */
    private static final Duration LEAVE_SETTLE = Duration.ofSeconds(1);
    /** 摊位列表（别的 scene 节点靠每 5 秒一次的目录刷新看到）与宗师实体离场（要先存盘）各自的等待上限。 */
    private static final Duration LISTED_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration MASTER_GONE_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration POLL = Duration.ofMillis(500);

    private final PlayerFlow flow;
    private final String masterAccount;
    private final String buyerAccount;
    private final Duration requestTimeout;
    private final int getState;
    private final int craft;
    private final int setStall;
    private final int listStalls;
    private final int gmGrantItem;
    private final int gmAddCurrency;
    private final int leaveGame;
    private final CheckReport report = new CheckReport();
    private final StepTrack steps = new StepTrack(MARKER);

    /** 第 7 步到第 10 步之间为 null（下线了）。 */
    private EnteredPlayer master;
    private EnteredPlayer buyer;
    private boolean stallOpen;
    private String okFields = "";

    public CraftProxyScenario(PlayerFlow flow, MessageIdRegistry registry, String accountPrefix, String runTag, Duration requestTimeout) {
        this.flow = flow;
        this.masterAccount = accountName(accountPrefix, runTag, "m");
        this.buyerAccount = accountName(accountPrefix, runTag, "b");
        this.requestTimeout = requestTimeout;
        this.getState = registry.requireId(SERVICE, "GetSkillCraftingState");
        this.craft = registry.requireId(SERVICE, "CraftSkillBook");
        this.setStall = registry.requireId(SERVICE, "SetCraftProxyStall");
        this.listStalls = registry.requireId(SERVICE, "ListCraftProxyStalls");
        this.gmGrantItem = registry.requireId("SceneBagClientPlayer", "GmGrantItem");
        this.gmAddCurrency = registry.requireId("SceneCurrencyClientPlayer", "GmAddCurrency");
        this.leaveGame = registry.requireId("ClientPlayerLogin", "LeaveGame");
    }

    public static String accountName(String prefix, String runTag, String suffix) {
        return prefix + "cp" + runTag + "_" + suffix;
    }

    public String masterAccount() {
        return masterAccount;
    }

    public CheckReport run() {
        try {
            runChecks();
        } catch (RobotException | RuntimeException e) {
            report.fail("流程中断", e.getMessage() == null ? e.toString() : e.getMessage(), REF);
        } finally {
            cleanUp();
        }
        return report;
    }

    /** 结果行（跑完 {@link #run} 之后取）。 */
    public String resultLine() {
        return steps.line(report, okFields);
    }

    private void runChecks() throws RobotException {
        // ---- 步骤 1：登录，读状态 ----
        steps.step("1-login", report);
        master = flow.enter(masterAccount, new Timings());
        buyer = flow.enter(buyerAccount, new Timings());
        long masterId = master.playerId();
        SkillCraftingStateSnapshot masterState = craftingState(master.connection());
        SkillScrollCatalogInfo scroll = regularScroll(masterState);
        must(scroll != null, "第 1 步 卷宗目录里有能随机拓印的常规卷宗", "目录 " + masterState.getScrollsCount() + " 卷");
        SkillCraftingStateSnapshot buyerState = craftingState(buyer.connection());
        long craftCost = scroll.getRandomGoldCost();

        // ---- 步骤 2：没有摊位的宗师、不存在的宗师 ----
        steps.step("2-no-stall", report);
        expectOrderRejected("第 2 步 找还没开摊的 M 代制", order(scroll, buyerState, masterId, SCROLL_FEE), equip_error.kEquipProxyMasterUnavailable_VALUE);
        steps.step("2-unknown-master", report);
        long unknownId = masterId + 1 == buyer.playerId() ? masterId + 2 : masterId + 1;
        BattleSupport.sleep(SAME_ID_GAP);
        expectOrderRejected("第 2 步 找不存在的玩家号代制", order(scroll, buyerState, unknownId, SCROLL_FEE),
                equip_error.kEquipProxyMasterUnavailable_VALUE);

        // ---- 步骤 3：M 制书到宗师 ----
        steps.step("3-master", report);
        int selfCrafts = becomeScrollMaster(scroll, masterState);

        // ---- 步骤 4：开摊 ----
        steps.step("4-open", report);
        SetCraftProxyStallResponse opened = setStall(SetCraftProxyStallRequest.newBuilder().setOpen(true).setProxyScrollFeeGold(SCROLL_FEE).build());
        stallOpen = opened.getErrorMessage().getId() == 0;
        must(stallOpen && opened.getState().getProxyStallOpen() && opened.getState().getProxyScrollFeeGold() == SCROLL_FEE,
                "第 4 步 M 开摊：回包里摊位已开、制书费 " + SCROLL_FEE, "tip=" + opened.getErrorMessage().getId() + " open="
                        + opened.getState().getProxyStallOpen() + " fee=" + uid(opened.getState().getProxyScrollFeeGold()));

        // ---- 步骤 5：买家看得到这个摊位 ----
        steps.step("5-list", report);
        CraftProxyStallInfo listed = awaitListed(masterId);
        must(listed != null && listed.getProxyScrollFeeGold() == SCROLL_FEE && listed.getScrollMasteryTier() >= MASTER_TIER,
                "第 5 步 B 的摊位列表里有 M，费率与宗师档对得上", listed == null ? LISTED_TIMEOUT.toSeconds() + " 秒内列表里没有 M"
                        : "fee=" + uid(listed.getProxyScrollFeeGold()) + " scroll_tier=" + listed.getScrollMasteryTier());

        // ---- 步骤 6：宗师在线，愿付上限低于报价 ----
        steps.step("6-online-fee-cap", report);
        expectOrderRejected("第 6 步 M 在线，B 最多付 " + (SCROLL_FEE - 1), order(scroll, buyerState, masterId, SCROLL_FEE - 1),
                equip_error.kEquipProxyFeeChanged_VALUE);

        // ---- 步骤 7：宗师下线，条款只能来自现读的目录条目 ----
        steps.step("7-master-leave", report);
        EnteredPlayer leaving = master;
        // 不论成败连接都会关掉：先置空，收尾时才不会拿这条死连接再下线一次
        master = null;
        leave(leaving);
        BattleSupport.sleep(LEAVE_SETTLE);
        steps.step("7-offline-fee-cap", report);
        int offlineTip = awaitDirectoryTerms(scroll, buyerState, masterId);
        must(offlineTip == equip_error.kEquipProxyFeeChanged_VALUE, "第 7 步 M 已下线，B 最多付 " + (SCROLL_FEE - 1)
                        + " → " + equip_error.kEquipProxyFeeChanged_VALUE + "（条款出自现读的目录条目）",
                "tip=" + offlineTip + (offlineTip == equip_error.kEquipProxyMasterUnavailable_VALUE ? "，等了 " + MASTER_GONE_TIMEOUT.toSeconds()
                        + " 秒：M 的实体没有离场完，或目录里没有他的可用条目（看 scene 日志里的 craft_proxy_stall_publish_unconfirmed）" : ""));

        // ---- 步骤 8：成交 ----
        steps.step("8-prepare", report);
        grantItems(buyer.connection(), scroll.getFragmentItemId(), scroll.getRandomFragmentCount());
        addGold(buyer.connection(), craftCost + SCROLL_FEE);
        buyerState = craftingState(buyer.connection());
        long goldBefore = buyerState.getGoldBalance();
        must(goldBefore >= craftCost + SCROLL_FEE, "第 8 步 B 的银两够付制书价与代工费", "余额 " + goldBefore + "，要 " + (craftCost + SCROLL_FEE));
        long wantGold = goldBefore - craftCost - SCROLL_FEE;
        steps.step("8-trade", report);
        CraftSkillBookRequest order = order(scroll, buyerState, masterId, SCROLL_FEE);
        CraftSkillBookResponse traded = craft(buyer.connection(), order);
        CraftedSkillBookEntry book = traded.getCraftedBook();
        must(traded.getErrorMessage().getId() == 0 && !traded.getReplayed() && book.getBookId() != 0 && book.getCrafterPlayerId() == masterId
                        && traded.getState().getGoldBalance() == wantGold,
                "第 8 步 B 肯付 " + SCROLL_FEE + " → 成交：署名是 M，银两正好少「制书价 " + craftCost + " + 代工费 " + SCROLL_FEE + "」",
                describe(traded) + "，期望 crafter=" + uid(masterId) + " gold=" + wantGold);

        // ---- 步骤 9：原样重发，按重放作答 ----
        steps.step("9-replay", report);
        BattleSupport.sleep(SAME_ID_GAP);
        CraftSkillBookResponse replay = craft(buyer.connection(), order);
        must(replay.getErrorMessage().getId() == 0 && replay.getReplayed() && replay.getCraftedBook().getBookId() == book.getBookId()
                        && replay.getState().getGoldBalance() == wantGold,
                "第 9 步 同一条请求原样重发 → 重放同一本书，银两不再变", describe(replay));

        // ---- 步骤 10：宗师回来收摊 ----
        steps.step("10-relogin", report);
        master = flow.enter(masterAccount, new Timings());
        must(master.playerId() == masterId, "第 10 步 M 重登还是原来那个角色", "player_id=" + uid(master.playerId()) + "，原 " + uid(masterId));
        steps.step("10-close", report);
        SetCraftProxyStallResponse closed = setStall(SetCraftProxyStallRequest.getDefaultInstance());
        stallOpen = closed.getErrorMessage().getId() != 0 || closed.getState().getProxyStallOpen();
        must(!stallOpen, "第 10 步 M 收摊", "tip=" + closed.getErrorMessage().getId() + " open=" + closed.getState().getProxyStallOpen());
        steps.step("10-closed-stall", report);
        expectOrderRejected("第 10 步 M 收摊之后再找他代制", order(scroll, replay.getState(), masterId, SCROLL_FEE),
                equip_error.kEquipProxyMasterUnavailable_VALUE);
        okFields = "master=" + uid(masterId) + " buyer=" + uid(buyer.playerId()) + " master_self_crafts=" + selfCrafts + " fee=" + SCROLL_FEE
                + " craft_cost=" + craftCost + " book=" + uid(book.getBookId()) + " buyer_gold=" + wantGold;
    }

    /**
     * M 亲自制书到宗师档，返回制了多少本。料不够就按这本卷宗的价钱现发，发完重读一次（够不够只认服务端报的持有量）。
     * 每制一本熟练度必须正好 +1，不加或被拒就停，所以循环一定会结束（书架也只放得下有限本）。
     */
    private int becomeScrollMaster(SkillScrollCatalogInfo scroll, SkillCraftingStateSnapshot initial) throws RobotException {
        GameConnection c = master.connection();
        SkillCraftingStateSnapshot state = initial;
        int crafted = 0;
        while (state.getScrollMastery().getTier() < MASTER_TIER) {
            boolean fragmentsShort = state.getFragmentOwned() < scroll.getRandomFragmentCount();
            boolean goldShort = state.getGoldBalance() < scroll.getRandomGoldCost();
            if (fragmentsShort) {
                grantItems(c, scroll.getFragmentItemId(), GRANT_MAX);
            }
            if (goldShort) {
                addGold(c, scroll.getRandomGoldCost() * GOLD_BATCH_CRAFTS);
            }
            if (fragmentsShort || goldShort) {
                state = craftingState(c);
                if (state.getFragmentOwned() < scroll.getRandomFragmentCount() || state.getGoldBalance() < scroll.getRandomGoldCost()) {
                    throw new RobotException("GM 发完料 M 仍然制不起一本：残页 " + state.getFragmentOwned() + "（要 " + scroll.getRandomFragmentCount()
                            + "）银两 " + state.getGoldBalance() + "（要 " + scroll.getRandomGoldCost() + "）");
                }
            }
            int expBefore = state.getScrollMastery().getExp();
            CraftSkillBookResponse response = craft(c, order(scroll, state, 0L, 0L));
            state = response.getState();
            if (response.getErrorMessage().getId() != 0 || state.getScrollMastery().getExp() != expBefore + 1) {
                throw new RobotException("M 亲自制第 " + (crafted + 1) + " 本：" + describe(response) + "，制卷熟练度 " + state.getScrollMastery().getExp()
                        + "，期望 " + (expBefore + 1));
            }
            crafted++;
            BattleSupport.sleep(SAME_ID_GAP);
        }
        report.pass("第 3 步 M 亲自制书到宗师档，每本熟练度 +1", crafted + " 本，熟练度 " + state.getScrollMastery().getExp(), REF);
        return crafted;
    }

    /** 等 B 的摊位列表里出现 M；到点仍没有为 null。 */
    private CraftProxyStallInfo awaitListed(long masterId) throws RobotException {
        long deadline = System.nanoTime() + LISTED_TIMEOUT.toNanos();
        while (true) {
            ListCraftProxyStallsResponse stalls = buyer.connection().call(listStalls, ListCraftProxyStallsRequest.getDefaultInstance(),
                    ListCraftProxyStallsResponse.parser(), requestTimeout);
            requireOk("摊位列表（" + listStalls + "）", stalls.getErrorMessage().getId());
            for (CraftProxyStallInfo stall : stalls.getStallsList()) {
                if (stall.getMasterPlayerId() == masterId) {
                    return stall;
                }
            }
            if (System.nanoTime() - deadline >= 0) {
                return null;
            }
            BattleSupport.sleep(POLL);
        }
    }

    /** M 下线之后反复下「上限低于报价」的单，直到答复不再是「宗师不可用」（M 的实体离场完了）或等满。返回最后一次的码。 */
    private int awaitDirectoryTerms(SkillScrollCatalogInfo scroll, SkillCraftingStateSnapshot buyerState, long masterId) throws RobotException {
        long deadline = System.nanoTime() + MASTER_GONE_TIMEOUT.toNanos();
        while (true) {
            int tip = craft(buyer.connection(), order(scroll, buyerState, masterId, SCROLL_FEE - 1)).getErrorMessage().getId();
            if (tip != equip_error.kEquipProxyMasterUnavailable_VALUE || System.nanoTime() - deadline >= 0) {
                return tip;
            }
            BattleSupport.sleep(POLL);
        }
    }

    /** 第一本能随机拓印的常规卷宗（目录只列启用的）；没有为 null。 */
    static SkillScrollCatalogInfo regularScroll(SkillCraftingStateSnapshot state) {
        for (SkillScrollCatalogInfo scroll : state.getScrollsList()) {
            if (scroll.getRarityTier() == 0 && scroll.getRandomFragmentCount() > 0) {
                return scroll;
            }
        }
        return null;
    }

    /** 随机拓印一本的请求，每次换一个新的请求键。{@code masterId} 为 0 = 亲自制书。 */
    static CraftSkillBookRequest order(SkillScrollCatalogInfo scroll, SkillCraftingStateSnapshot state, long masterId, long maxFee) {
        return CraftSkillBookRequest.newBuilder()
                .setMode(CraftSkillBookRequest.CraftMode.RANDOM_REGULAR)
                .setScrollId(scroll.getScrollId())
                .setExpectedRevision(state.getScrollCraftRevision())
                .setClientRequestId(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE))
                .setProxyMasterPlayerId(masterId)
                .setMaxProxyFeeGold(maxFee)
                .build();
    }

    private void expectOrderRejected(String name, CraftSkillBookRequest order, int wantTip) throws RobotException {
        int tip = craft(buyer.connection(), order).getErrorMessage().getId();
        must(tip == wantTip, name + " → " + wantTip, "tip=" + tip);
    }

    private CraftSkillBookResponse craft(GameConnection c, CraftSkillBookRequest request) throws RobotException {
        return c.call(craft, request, CraftSkillBookResponse.parser(), requestTimeout);
    }

    private SetCraftProxyStallResponse setStall(SetCraftProxyStallRequest request) throws RobotException {
        return master.connection().call(setStall, request, SetCraftProxyStallResponse.parser(), requestTimeout);
    }

    private SkillCraftingStateSnapshot craftingState(GameConnection c) throws RobotException {
        GetSkillCraftingStateResponse response = c.call(getState, GetSkillCraftingStateRequest.getDefaultInstance(),
                GetSkillCraftingStateResponse.parser(), requestTimeout);
        requireOk("制书状态（" + getState + "）", response.getErrorMessage().getId());
        return response.getState();
    }

    /** GM 往背包发 {@code count} 件，超过单次上限就分几次。 */
    private void grantItems(GameConnection c, int configId, int count) throws RobotException {
        for (int left = count; left > 0; left -= GRANT_MAX) {
            GmGrantItemResponse response = c.call(gmGrantItem, GmGrantItemRequest.newBuilder().setConfigId(configId)
                    .setCount(Math.min(left, GRANT_MAX)).build(), GmGrantItemResponse.parser(), requestTimeout);
            requireOk("GM 发物（" + gmGrantItem + "，config_id=" + configId + "，需要 dev 运行模式）", response.getErrorMessage().getId());
            BattleSupport.sleep(SAME_ID_GAP);
        }
    }

    private void addGold(GameConnection c, long amount) throws RobotException {
        GmAddCurrencyResponse response = c.call(gmAddCurrency, GmAddCurrencyRequest.newBuilder().setCurrencyType(GOLD).setAmount(amount).build(),
                GmAddCurrencyResponse.parser(), requestTimeout);
        requireOk("GM 加银两（" + gmAddCurrency + "，需要 dev 运行模式）", response.getErrorMessage().getId());
    }

    /** 正式下线：等到 LeaveGame 的回包再断开（回包到手 = gate 已受理主动离开，scene 不留断线保留）。 */
    private void leave(EnteredPlayer player) throws RobotException {
        try {
            player.connection().call(leaveGame, LeaveGameRequest.getDefaultInstance(), LoginEmptyResponse.parser(), requestTimeout);
        } finally {
            player.connection().close();
        }
    }

    /** 中途失败时尽量把摊位收掉：宗师号每次新建，留着的条目没有人会再去收，会一直挂在开发区的摊位列表里。失败不影响结论。 */
    private void cleanUp() {
        if (stallOpen) {
            try {
                if (master == null) {
                    master = flow.enter(masterAccount, new Timings());
                }
                setStall(SetCraftProxyStallRequest.getDefaultInstance());
            } catch (RobotException | RuntimeException e) {
                report.note("收尾时没收掉 M 的摊位：" + e.getMessage());
            }
        }
        for (EnteredPlayer player : new EnteredPlayer[] {master, buyer}) {
            if (player != null) {
                try {
                    leave(player);
                } catch (RobotException | RuntimeException ignored) {
                    // 连接已关，结论不受影响
                }
            }
        }
    }

    /** 记一项检查；没过就停（后面的步骤都依赖它）。 */
    private void must(boolean passed, String name, String detail) throws RobotException {
        report.check(passed, name, detail, REF);
        if (!passed) {
            throw new RobotException("「" + name + "」没过，后面的步骤依赖它，停在这里");
        }
    }

    private static void requireOk(String step, int tip) throws RobotException {
        if (tip != 0) {
            throw new RobotException(step + " 被拒：tip=" + tip);
        }
    }

    private static String describe(CraftSkillBookResponse response) {
        return "tip=" + response.getErrorMessage().getId() + " replayed=" + response.getReplayed() + " book="
                + uid(response.getCraftedBook().getBookId()) + " crafter=" + uid(response.getCraftedBook().getCrafterPlayerId())
                + " gold=" + uid(response.getState().getGoldBalance());
    }

    private static String uid(long id) {
        return Long.toUnsignedString(id);
    }
}
