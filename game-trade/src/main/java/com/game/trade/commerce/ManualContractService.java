package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.*;

import com.game.common.deadline.Deadline;
import com.game.proto.AssetSnapshot;
import com.game.proto.trade.ListManualContractsRequest;
import com.game.proto.trade.ListManualContractsResponse;
import com.game.proto.trade.ManualContractActionVerdict;
import com.game.proto.trade.ManualContractLeg;
import com.game.proto.trade.ManualContractMode;
import com.game.proto.trade.ManualContractParty;
import com.game.proto.trade.ManualContractVerdict;
import com.game.proto.trade.ResolveManualContractRequest;
import com.game.proto.trade.ResolveManualContractResponse;
import com.game.proto.trade.TradeAssetOpStatus;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceManualAction;
import com.game.proto.trade.TradeCommerceRecord;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 交易转人工合同的查询与处置服务（对齐 Go {@code manual.go} 与 {@code logic/manual_contract_ops.go}）：
 * <ul>
 *   <li>锁序与引擎严格一致：先按无符号 player_id 升序锁角色归属，再锁拍品 guard 与拍品行，最后锁合同与联动出价；</li>
 *   <li>核对 {@code expect_version}（与联动 {@code linked_version}）与 {@code approval_id} 幂等；</li>
 *   <li>支持 {@code SHOW} / {@code DRY_RUN} / {@code EXECUTE}，后两种每次都带一行 {@code [CommerceManual]} 审计。</li>
 * </ul>
 */
public final class ManualContractService {

    public static final int LIST_PAGE_MAX = 500;
    private static final Logger log = LoggerFactory.getLogger(ManualContractService.class);

    /** 读取参与方与改绑目标角色归属事实（锁内与锁外共用接口，便于单测注入）。 */
    public interface RoleFactReader {
        Map<Long, ManualContractPlanner.RoleFact> read(Connection txOrNull, Collection<Long> playerIds, boolean forUpdate)
                throws SQLException;
    }

    /** 默认 JDBC 实现：锁内经 {@code PlayerRouteAuthority.lock} 后按升序 {@code SELECT ... FOR UPDATE} 读 {@code player} 表。 */
    public static final class SqlRoleFactReader implements RoleFactReader {
        private final DataSource source;

        public SqlRoleFactReader(DataSource source) {
            this.source = Objects.requireNonNull(source, "source");
        }

        @Override
        public Map<Long, ManualContractPlanner.RoleFact> read(Connection txOrNull, Collection<Long> playerIds, boolean forUpdate)
                throws SQLException {
            TreeSet<Long> sorted = new TreeSet<>(Long::compareUnsigned);
            if (playerIds != null) {
                for (Long id : playerIds) {
                    if (id != null && id != 0L) {
                        sorted.add(id);
                    }
                }
            }
            if (sorted.isEmpty()) {
                return Map.of();
            }
            if (txOrNull != null) {
                return readOn(txOrNull, sorted, forUpdate);
            }
            try (Connection c = source.getConnection()) {
                return readOn(c, sorted, false);
            }
        }

        private static Map<Long, ManualContractPlanner.RoleFact> readOn(
                Connection c, TreeSet<Long> sorted, boolean forUpdate) throws SQLException {
            if (forUpdate) {
                com.game.common.player.PlayerRouteAuthority.lock(c, sorted, 2);
            }
            Map<Long, ManualContractPlanner.RoleFact> out = new HashMap<>(sorted.size() * 2);
            String sql = "SELECT account,owner_revision,trade_listing_id FROM player WHERE player_id=?"
                    + (forUpdate ? " FOR UPDATE" : "");
            for (long id : sorted) {
                try (var s = c.prepareStatement(sql)) {
                    s.setQueryTimeout(2);
                    s.setObject(1, id < 0 ? new java.math.BigInteger(Long.toUnsignedString(id)) : id);
                    try (var rs = s.executeQuery()) {
                        if (!rs.next()) {
                            out.put(id, ManualContractPlanner.RoleFact.deleted(id));
                        } else {
                            String acc = rs.getString(1);
                            long rev = Long.parseUnsignedLong(rs.getString(2));
                            boolean frozen = !"0".equals(rs.getString(3));
                            if (acc == null || acc.isEmpty() || rev == 0L) {
                                out.put(id, ManualContractPlanner.RoleFact.deleted(id));
                            } else {
                                out.put(id, ManualContractPlanner.RoleFact.present(id, acc, rev, frozen));
                            }
                        }
                    }
                }
            }
            return out;
        }
    }

    private final CommerceStore store;
    private final RoleFactReader roles;
    private final SellerCreditService credits;
    private final LongSupplier clock;
    private final String environment;

    /** @param credits 没启用卖家信用的部署传 null，三个改信用的动作一律拒绝 */
    public ManualContractService(CommerceStore store, RoleFactReader roles, SellerCreditService credits, LongSupplier clock,
            String environment) {
        this.store = Objects.requireNonNull(store, "store");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.credits = credits;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.environment = environment == null ? "" : environment.strip();
    }

    public String environment() {
        return environment;
    }

    /** 分页列所有处于人工隔离态的合同。 */
    public ListManualContractsResponse listManual(ListManualContractsRequest req) {
        int limit = req.getLimit() <= 0 ? 50 : Math.min(LIST_PAGE_MAX, req.getLimit());
        try {
            List<TradeCommerceRow> rows = store.listManual(req.getAfterUpdatedMs(), req.getAfterCommerceId(), limit);
            ListManualContractsResponse.Builder resp = ListManualContractsResponse.newBuilder()
                    .setTarget(environment);
            for (TradeCommerceRow row : rows) {
                resp.addContracts(toRecord(row));
            }
            if (rows.size() == limit) {
                TradeCommerceRow last = rows.getLast();
                resp.setNextAfterUpdatedMs(last.getUpdatedMs());
                resp.setNextAfterCommerceId(last.getCommerceId());
            }
            return resp.build();
        } catch (SQLException failure) {
            log.warn("list manual contracts failed", failure);
            return ListManualContractsResponse.newBuilder().setTarget(environment).setRetry(true).build();
        }
    }

    /**
     * 统一处理 SHOW / DRY_RUN / EXECUTE；后两种不论结局都带审计行（{@link #audited}）。
     *
     * @throws CommerceStore.CommitOutcomeUnknownException EXECUTE 的提交结果不明：既不能回成功，也不能回「没写」
     */
    public ResolveManualContractResponse resolve(ResolveManualContractRequest req, Deadline deadline)
            throws CommerceStore.CommitOutcomeUnknownException {
        if (req.getMode() == ManualContractMode.MANUAL_CONTRACT_MODE_SHOW) {
            return show(req.getCommerceId(), deadline);
        }
        boolean execute = req.getMode() == ManualContractMode.MANUAL_CONTRACT_MODE_EXECUTE;
        if (!execute && req.getMode() != ManualContractMode.MANUAL_CONTRACT_MODE_DRY_RUN) {
            return refused(req, "mode must be SHOW, DRY_RUN or EXECUTE");
        }
        if (environment.isEmpty() || !environment.equals(req.getExpectTarget())) {
            return refused(req, "target_mismatch");
        }
        Optional<ManualContractPlanner.Action> actionOpt = ManualContractPlanner.Action.parse(req.getAction());
        if (actionOpt.isEmpty()) {
            return refused(req, "unknown action " + quoted(req.getAction()));
        }
        List<ManualContractPlanner.PartialPart> parts = new ArrayList<>(req.getPartsCount());
        try {
            for (String p : req.getPartsList()) {
                parts.add(ManualContractPlanner.parsePartialPart(p));
            }
        } catch (ManualContractPlanner.NotAllowedException bad) {
            return refused(req, bad.getMessage());
        }
        ManualContractPlanner.Request parsed = new ManualContractPlanner.Request(
                req.getCommerceId(),
                req.getExpectVersion(),
                actionOpt.get(),
                req.getOperator(),
                req.getReason(),
                parts,
                req.getParty(),
                req.getToPlayerId(),
                req.getLinkedCommerceId(),
                req.getLinkedVersion(),
                req.getApproval().getApprovalId(),
                req.getApproval().getApprover());
        try {
            ManualContractPlanner.PlanResult res = run(parsed, clock.getAsLong(), execute, deadline);
            var out = answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK, "")
                    .setStage(res.stage)
                    .setStatus(res.status)
                    .setAlreadyExecuted(res.alreadyExecuted);
            if (res.audit != null) {
                out.setPlan(res.audit);
            }
            if (res.linked != null && res.linked.audit != null) {
                out.setLinkedPlan(res.linked.audit);
            }
            return audited(req, out);
        } catch (ManualContractPlanner.NotFoundException nf) {
            return audited(req, answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_NOT_FOUND, nf.getMessage()));
        } catch (ManualContractPlanner.VersionChangedException vc) {
            return audited(req, answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_VERSION_CHANGED, vc.getMessage()));
        } catch (ManualContractPlanner.NotAllowedException na) {
            return refused(req, na.getMessage());
        } catch (SQLException failure) {
            if (execute && failure instanceof CommerceStore.CommitOutcomeUnknownException unknown) {
                log.error("[CommerceManual] EXECUTE commit outcome unknown commerce_id={} operator={}, run show before anything else",
                        Long.toUnsignedString(req.getCommerceId()), quoted(req.getOperator()), failure);
                throw unknown;
            }
            // 读库失败，或写入在提交之前失败：事务已回滚，没有改动
            log.error("[CommerceManual] manual resolution failed, nothing was written commerce_id={}",
                    Long.toUnsignedString(req.getCommerceId()), failure);
            return audited(req, answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_RETRY, failure.getMessage()));
        }
    }

    /** 带内拒绝，没有改动；批准记录不合格由管理端口用它回。 */
    public ResolveManualContractResponse refused(ResolveManualContractRequest req, String reason) {
        return audited(req, answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_REFUSED, reason));
    }

    private ResolveManualContractResponse.Builder answer(ManualContractVerdict verdict, String refusal) {
        return ResolveManualContractResponse.newBuilder().setVerdict(verdict).setTarget(environment)
                .setRefusal(refusal == null ? "" : refusal);
    }

    /**
     * 把 {@code [CommerceManual]} 审计行放进回包，管理端口打进审计日志，工具原样贴进工单；字段与次序同 Go。
     * 操作人填的自由文本一律加引号转义，免得写成 {@code x executed=true} 在行里伪造出字段。
     */
    private static ResolveManualContractResponse audited(ResolveManualContractRequest req, ResolveManualContractResponse.Builder out) {
        var plan = out.getPlan();
        // 同一个批准号的重放没有写库，不算 executed
        boolean executed = req.getMode() == ManualContractMode.MANUAL_CONTRACT_MODE_EXECUTE
                && out.getVerdict() == ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK && !out.getAlreadyExecuted();
        return out.setAuditLine("[CommerceManual] operator=" + quoted(req.getOperator())
                + " commerce_id=" + Long.toUnsignedString(req.getCommerceId())
                + " action=" + quoted(req.getAction())
                + " mode=" + req.getMode()
                + " verdict=" + out.getVerdict()
                + " refusal=" + quoted(out.getRefusal())
                + " version_before=" + Long.toUnsignedString(plan.getVersionBefore())
                + " quarantine_stage=" + plan.getQuarantine().getStage()
                + " quarantine_reason=" + plan.getQuarantine().getReason()
                + " stage=" + out.getStage()
                + " status=" + out.getStatus()
                + " new_legs=" + plan.getNewLegsList()
                + " superseded=" + plan.getSupersededLegsList()
                + " retargeted=" + plan.getRetargetedLegsList()
                + " party=" + plan.getParty()
                + " from=" + Long.toUnsignedString(plan.getFromPlayerId())
                + " to=" + Long.toUnsignedString(plan.getToPlayerId())
                + " linked=" + Long.toUnsignedString(plan.getLinkedCommerceId())
                + " linked_version_before=" + Long.toUnsignedString(out.getLinkedPlan().getVersionBefore())
                + " parts=" + quoted(String.join(";", req.getPartsList()))
                + " credit_change=" + quoted(plan.getCreditChange())
                + " target=" + quoted(out.getTarget())
                + " reason=" + quoted(req.getReason())
                + " approval_id=" + quoted(req.getApproval().getApprovalId())
                + " approver=" + quoted(req.getApproval().getApprover())
                + " already_executed=" + out.getAlreadyExecuted()
                + " executed=" + executed).build();
    }

    private ResolveManualContractResponse show(long commerceId, Deadline deadline) {
        if (commerceId == 0L) {
            return answer(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_REFUSED, "missing commerce_id").build();
        }
        try {
            TradeCommerceRow row = store.get(commerceId);
            if (row == null) {
                return ResolveManualContractResponse.newBuilder()
                        .setVerdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_NOT_FOUND)
                        .setTarget(environment)
                        .setRefusal("合同不存在")
                        .build();
            }
            ResolveManualContractResponse.Builder out = ResolveManualContractResponse.newBuilder()
                    .setVerdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_OK)
                    .setTarget(environment)
                    .setRecord(toRecord(row));
            TradeCommerceWorkflow w;
            try {
                w = TradeCommerceWorkflow.parseFrom(row.getWorkflowProto());
            } catch (InvalidProtocolBufferException bad) {
                return out.setRefusal("workflow 解不开: " + bad.getMessage()).build();
            }
            for (TradeCommerceLeg leg : w.getLegsList()) {
                ManualContractLeg.Builder lb = ManualContractLeg.newBuilder().setLeg(leg);
                if (leg.getOpId() != 0L) {
                    try {
                        TradeAssetOpRow op = store.read(c -> store.op(c, new CommerceStore.OpKey(leg.getOpId(), leg.getPlayerId())));
                        if (op != null) {
                            lb.setOpStatus(TradeAssetOpStatus.forNumber(op.getStatus()) == null
                                    ? TradeAssetOpStatus.TRADE_ASSET_OP_STATUS_UNSPECIFIED
                                    : TradeAssetOpStatus.forNumber(op.getStatus()));
                            if (op.getStatus() != 1) {
                                lb.setFinalMs(op.getUpdatedMs());
                            }
                        } else {
                            lb.setReadFailed(true);
                        }
                    } catch (SQLException err) {
                        lb.setReadFailed(true);
                    }
                }
                out.addLegs(lb.build());
            }
            List<Long> partyIds = partyPlayers(row);
            Map<Long, ManualContractPlanner.RoleFact> facts = roles.read(null, partyIds, false);
            for (ManualContractPlanner.ContractParty p : ManualContractPlanner.contractParties(row, w)) {
                ManualContractPlanner.RoleFact f = facts.getOrDefault(p.playerId(), ManualContractPlanner.RoleFact.unknown(p.playerId()));
                boolean sameAcc = p.identity() != null && !f.deleted() && !f.unknown()
                        && p.identity().getAccount().equals(f.account());
                boolean changed = p.identity() != null && !f.unknown()
                        && (f.deleted() || !sameAcc || f.ownerRevision() != p.identity().getOwnerRevision());
                out.addParties(ManualContractParty.newBuilder()
                        .setParty(p.name())
                        .setPlayerId(p.playerId())
                        .setContractOwnerRevision(p.identity() == null ? 0L : p.identity().getOwnerRevision())
                        .setCurrentOwnerRevision(f.deleted() || f.unknown() ? 0L : f.ownerRevision())
                        .setSameAccount(sameAcc)
                        .setDeleted(f.deleted())
                        .setFrozen(f.frozen())
                        .setUnknown(f.unknown())
                        .setChanged(changed)
                        .build());
            }
            TradeCommerceRow linked = null;
            if (row.getKind() == BID_KIND && row.getParentId() != 0L) {
                linked = store.get(row.getParentId());
            } else if (row.getKind() == 5 && w.getWinningBidId() != 0L) {
                linked = store.get(w.getWinningBidId());
            }
            if (linked != null) {
                out.setLinked(toRecord(linked));
            }
            // 对无额外参数的动作给出试算结论，对 partial/redirect 提示候选
            long now = clock.getAsLong();
            for (ManualContractPlanner.Action a : ManualContractPlanner.Action.values()) {
                if (a == ManualContractPlanner.Action.PARTIAL) {
                    var legs = out.getLegsList().stream()
                            .filter(f -> f.getLeg().getSupersededBy().isEmpty() && (f.getLeg().getOutcome() == OUTCOME_PARTIAL
                                    || f.getLeg().getOutcome() == 0
                                        && f.getOpStatus() == TradeAssetOpStatus.TRADE_ASSET_OP_STATUS_APPLIED_PARTIAL))
                            .map(f -> f.getLeg().getRole()).toList();
                    out.addActions(ManualContractActionVerdict.newBuilder()
                            .setAction(a.wire())
                            .setAllowed(!legs.isEmpty())
                            .setDetail(legs.isEmpty() ? "没有部分发放的腿"
                                    : "部分发放的腿 " + String.join("、", legs) + "：对照 scene 日志与流水，用 parts 给出每条的缺口"));
                    continue;
                }
                if (a == ManualContractPlanner.Action.REDIRECT) {
                    var changed = out.getPartiesList().stream().filter(ManualContractParty::getChanged)
                            .map(p -> p.getParty() + " player=" + Long.toUnsignedString(p.getPlayerId())).toList();
                    out.addActions(ManualContractActionVerdict.newBuilder()
                            .setAction(a.wire())
                            .setAllowed(!changed.isEmpty())
                            .setDetail(changed.isEmpty() ? "双方角色都还归合同里的原身份"
                                    : "已不归原身份 " + String.join("、", changed) + "：用 party/to_player_id 给出原账号名下的目标角色"));
                    continue;
                }
                if (a == ManualContractPlanner.Action.VOID_AUCTION && (row.getKind() != 5 || linked == null)) {
                    out.addActions(ManualContractActionVerdict.newBuilder()
                            .setAction(a.wire())
                            .setAllowed(false)
                            .setDetail("非带出价拍品")
                            .build());
                    continue;
                }
                long linkedVersion = 0L;
                if (a == ManualContractPlanner.Action.VOID_AUCTION) {
                    linkedVersion = linked.getVersion();
                } else if (a == ManualContractPlanner.Action.SELLER_CREDIT_RESTORE) {
                    // 清 0 次数要操作人看过再带回来：先读出来试算，试算的说明里有它（describeCreditChange）。
                    linkedVersion = credits == null ? 0L : credits.envResetCount(row.getSellerPlayerId());
                    if (linkedVersion == 0L) {
                        out.addActions(ManualContractActionVerdict.newBuilder()
                                .setAction(a.wire())
                                .setAllowed(false)
                                .setDetail("卖家的信用没有被清过 0")
                                .build());
                        continue;
                    }
                }
                try {
                    ManualContractPlanner.Request probe = new ManualContractPlanner.Request(
                            row.getCommerceId(), row.getVersion(), a, "show-probe", "show-probe",
                            List.of(), "", 0L,
                            a == ManualContractPlanner.Action.VOID_AUCTION ? linked.getCommerceId() : 0L,
                            linkedVersion,
                            "", "");
                    ManualContractPlanner.PlanResult plan = run(probe, now, false, deadline);
                    out.addActions(ManualContractActionVerdict.newBuilder()
                            .setAction(a.wire())
                            .setAllowed(true)
                            .setDetail(a.changesSellerCredit()
                                    ? "seller=" + Long.toUnsignedString(plan.fromPlayer) + " " + plan.audit.getCreditChange()
                                    : "-> " + plan.stage + " new_legs=" + plan.newLegs)
                            .build());
                } catch (RuntimeException refused) {
                    out.addActions(ManualContractActionVerdict.newBuilder()
                            .setAction(a.wire())
                            .setAllowed(false)
                            .setDetail(refused.getMessage() == null ? "不允许" : refused.getMessage())
                            .build());
                }
            }
            return out.build();
        } catch (SQLException failure) {
            return ResolveManualContractResponse.newBuilder()
                    .setVerdict(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_RETRY)
                    .setTarget(environment)
                    .setRefusal(failure.getMessage() == null ? "读库失败" : failure.getMessage())
                    .build();
        }
    }

    private ManualContractPlanner.PlanResult run(
            ManualContractPlanner.Request req, long nowMs, boolean execute, Deadline deadline) throws SQLException {
        return req.action().changesSellerCredit()
                ? resolveSellerCredit(req, nowMs, execute, deadline) : executeOrDryRun(req, nowMs, execute, deadline);
    }

    /**
     * 改合同卖家店铺信用的三个动作（规则同 Go manual_seller_credit.go，docs/design/jubaozhai-market.md §15.13）。任何阶段的合同都收，只要它有卖家：
     * 这类事多半在结案之后才核实出来。合同行一个字段都不改：结案合同的 updated_ms 就是成交时刻，评价窗口从它起算，存一次就把窗口重新打开了；
     * 留痕写在被改的那一行上（违约凭证、信用档案）。合同不加锁读，版本对不上就不改；信用在锁住卖家角色行的事务里改，试算走同一笔事务、只是不写。
     */
    private ManualContractPlanner.PlanResult resolveSellerCredit(
            ManualContractPlanner.Request req, long nowMs, boolean execute, Deadline deadline) throws SQLException {
        req.validate();
        if (credits == null) {
            throw new ManualContractPlanner.NotAllowedException("本部署没有启用卖家信用");
        }
        TradeCommerceRow row = store.get(req.commerceId());
        if (row == null) {
            throw new ManualContractPlanner.NotFoundException("合同不存在: " + Long.toUnsignedString(req.commerceId()));
        }
        TradeCommerceWorkflow w;
        try {
            w = TradeCommerceWorkflow.parseFrom(row.getWorkflowProto());
        } catch (InvalidProtocolBufferException bad) {
            throw new ManualContractPlanner.NotAllowedException("workflow 解不开，认不出卖家: " + bad.getMessage());
        }
        SellerCreditService.Seller seller = contractSeller(row, w);
        // 版本变了照样先问一遍：同一个批准号的重放要认得出是自己做的，不能只回「版本已变」。
        boolean current = row.getVersion() == req.expectVersion();
        var ruling = new SellerCreditService.Ruling(nowMs, req.operator(), req.reason(), req.approver(), req.approvalId());
        SellerCreditService.Outcome outcome;
        try {
            outcome = switch (req.action()) {
                case SELLER_VIOLATION ->
                        credits.recordViolation(row.getCommerceId(), seller, ruling, execute && current, deadline);
                case SELLER_VIOLATION_REVOKE ->
                        credits.revokeViolation(row.getCommerceId(), seller, ruling, execute && current, deadline);
                default -> credits.restoreClearedCredit(seller, req.linkedVersion(), ruling, execute && current, deadline);
            };
        } catch (Refusal deleted) {
            throw new ManualContractPlanner.NotAllowedException(
                    "卖家角色 " + Long.toUnsignedString(seller.playerId()) + " 已删除");
        }
        var result = new ManualContractPlanner.PlanResult();
        result.versionBefore = row.getVersion();
        result.stage = w.getStage();
        result.status = row.getStatus();
        result.party = ManualContractPlanner.PARTY_SELLER;
        result.fromPlayer = seller.playerId();
        if (outcome.replayed() != null) {
            result.alreadyExecuted = true;
            result.audit = sellerCreditAudit(req.action(), seller, outcome.replayed()).build();
            return result;
        }
        if (!current) {
            throw new ManualContractPlanner.VersionChangedException("合同版本已变化(current=" + row.getVersion()
                    + " expect=" + req.expectVersion() + ")");
        }
        result.audit = sellerCreditAudit(req.action(), seller, ruling)
                .setVersionBefore(row.getVersion())
                .setCreditChange(describeCreditChange(outcome.before(), outcome.after()))
                .build();
        return result;
    }

    /**
     * 只收认得出卖家的合同：官方订单没有卖家；当面交易的发起人不一定是有责的那一方；出价合同与集市买单的 seller 列放的是出价人和下单人；
     * 求书单还没人揭榜时没有卖家。
     */
    private static SellerCreditService.Seller contractSeller(TradeCommerceRow r, TradeCommerceWorkflow w) {
        boolean hasSeller = switch (r.getKind()) {
            case 3, 5, 6, WantedSkillBook.KIND -> true;
            case 4 -> r.getSide() != 1;
            default -> false;
        };
        var seller = SellerCreditService.sellerOf(r, w);
        if (!hasSeller || !seller.complete()) {
            throw new ManualContractPlanner.NotAllowedException(
                    "这张合同没有可以改信用的卖家(kind=" + r.getKind() + " side=" + r.getSide() + ")");
        }
        return seller;
    }

    /** 回包与审计行用的那一条，不带账号。 */
    private static TradeCommerceManualAction.Builder sellerCreditAudit(ManualContractPlanner.Action action,
            SellerCreditService.Seller seller, SellerCreditService.Ruling ruling) {
        return TradeCommerceManualAction.newBuilder()
                .setAction(action.wire())
                .setOperator(ruling.operator())
                .setReason(ruling.reason())
                .setAtMs(ruling.atMs())
                .setParty(ManualContractPlanner.PARTY_SELLER)
                .setFromPlayerId(seller.playerId())
                .setApprovalId(ruling.approvalId())
                .setApprover(ruling.approver());
    }

    /** 店铺信用改之前与改之后的一行，给发起人与批准人核对。什么都没变只有一种情况：违约不在现任头上。 */
    private static String describeCreditChange(TradeSellerCreditRow before, TradeSellerCreditRow after) {
        if (before.getViolationCount() == after.getViolationCount()
                && before.getEnvCreditCleared() == after.getEnvCreditCleared()) {
            return "none, this violation does not count against the current owner of the role";
        }
        return "score=" + before.getCreditScore() + "->" + after.getCreditScore()
                + " tier=" + before.getRiskTier() + "->" + after.getRiskTier()
                + " violations=" + before.getViolationCount() + "->" + after.getViolationCount()
                + " completed=" + before.getCompletedOrders() + "->" + after.getCompletedOrders()
                + " positive=" + before.getPositiveReviews() + "->" + after.getPositiveReviews()
                + " neutral=" + before.getNeutralReviews() + "->" + after.getNeutralReviews()
                + " negative=" + after.getNegativeReviews()
                + " env_reset_count=" + after.getEnvResetCount();
    }

    /** 锁下执行（或 dry-run 试算）人工处置。 */
    public ManualContractPlanner.PlanResult executeOrDryRun(
            ManualContractPlanner.Request req, long nowMs, boolean execute, Deadline deadline) throws SQLException {
        req.validate();
        TradeCommerceRow pre = store.get(req.commerceId());
        if (pre == null) {
            throw new ManualContractPlanner.NotFoundException("合同不存在: " + Long.toUnsignedString(req.commerceId()));
        }
        Optional<ManualContractPlanner.PlanResult> priorDone = findAlreadyExecuted(pre, req.approvalId());
        if (priorDone.isPresent()) {
            return priorDone.get();
        }
        if (pre.getVersion() != req.expectVersion()) {
            throw new ManualContractPlanner.VersionChangedException("合同版本已变化(current=" + pre.getVersion()
                    + " expect=" + req.expectVersion() + ")");
        }
        List<Long> playersToLock = new ArrayList<>(partyPlayers(pre));
        long lotIdToLock = 0L;
        if (pre.getKind() == BID_KIND) {
            lotIdToLock = pre.getParentId();
        } else if (req.action() == ManualContractPlanner.Action.VOID_AUCTION && pre.getKind() == 5) {
            lotIdToLock = pre.getCommerceId();
            TradeCommerceRow bidPre = store.get(req.linkedId());
            if (bidPre == null) {
                throw new ManualContractPlanner.NotAllowedException("出价不存在: " + Long.toUnsignedString(req.linkedId()));
            }
            if (bidPre.getVersion() != req.linkedVersion()) {
                throw new ManualContractPlanner.VersionChangedException("出价版本已变化(current=" + bidPre.getVersion()
                        + " expect=" + req.linkedVersion() + ")");
            }
            playersToLock.addAll(partyPlayers(bidPre));
        }
        if (req.action() == ManualContractPlanner.Action.REDIRECT) {
            playersToLock.add(req.toPlayerId());
        }
        final long finalLotId = lotIdToLock;
        return store.transaction(deadline, c -> {
            // 1. 按无符号 player_id 升序锁角色归属
            Map<Long, ManualContractPlanner.RoleFact> facts = roles.read(c, playersToLock, true);
            ManualContractPlanner.RoleFact target = req.action() == ManualContractPlanner.Action.REDIRECT
                    ? facts.get(req.toPlayerId()) : null;
            // 2. 拍品 guard + 拍品行
            TradeCommerceRow lot = null;
            if (finalLotId != 0L) {
                CommerceStore.lockAuctionGuard(c, finalLotId);
                lot = store.lock(c, finalLotId);
            }
            // 3. 目标合同行
            TradeCommerceRow locked = (finalLotId == req.commerceId()) ? lot : store.lock(c, req.commerceId());
            if (locked == null) {
                throw new ManualContractPlanner.NotFoundException("合同不存在: " + Long.toUnsignedString(req.commerceId()));
            }
            Optional<ManualContractPlanner.PlanResult> lockedPrior = findAlreadyExecuted(locked, req.approvalId());
            if (lockedPrior.isPresent()) {
                return lockedPrior.get();
            }
            if (locked.getVersion() != req.expectVersion()) {
                throw new ManualContractPlanner.VersionChangedException("合同版本已变化(current=" + locked.getVersion()
                        + " expect=" + req.expectVersion() + ")");
            }
            TradeCommerceWorkflow.Builder w;
            try {
                w = TradeCommerceWorkflow.parseFrom(locked.getWorkflowProto()).toBuilder();
            } catch (InvalidProtocolBufferException bad) {
                throw new ManualContractPlanner.NotAllowedException("workflow 解不开，只能取证后手工修数据: " + bad.getMessage());
            }
            TradeCommerceWorkflow lotWorkflow = null;
            if (locked.getKind() == BID_KIND && lot != null) {
                try {
                    lotWorkflow = TradeCommerceWorkflow.parseFrom(lot.getWorkflowProto());
                } catch (InvalidProtocolBufferException ignored) {
                }
            }
            // 4. void-auction 联动出价锁在拍品之后
            TradeCommerceRow.Builder bidBuilder = null;
            TradeCommerceWorkflow.Builder bidWorkflow = null;
            List<ManualContractPlanner.PartyRoleChange> bidChanges = List.of();
            if (req.action() == ManualContractPlanner.Action.VOID_AUCTION && locked.getKind() == 5) {
                TradeCommerceRow bid = store.lock(c, req.linkedId());
                if (bid == null) {
                    throw new ManualContractPlanner.NotAllowedException("出价不存在: " + Long.toUnsignedString(req.linkedId()));
                }
                if (bid.getVersion() != req.linkedVersion()) {
                    throw new ManualContractPlanner.VersionChangedException("出价版本已变化(current=" + bid.getVersion()
                            + " expect=" + req.linkedVersion() + ")");
                }
                try {
                    bidWorkflow = TradeCommerceWorkflow.parseFrom(bid.getWorkflowProto()).toBuilder();
                } catch (InvalidProtocolBufferException bad) {
                    throw new ManualContractPlanner.NotAllowedException("出价 workflow 解不开: " + bad.getMessage());
                }
                settleLegOutcomes(c, bidWorkflow, Set.of(), false);
                bidBuilder = bid.toBuilder();
                bidChanges = ManualContractPlanner.detectRoleChanges(bid, bidWorkflow, facts);
            }
            // 5. 补记已终局腿并规划
            Set<String> partialNamed = new HashSet<>();
            if (req.action() == ManualContractPlanner.Action.PARTIAL && req.parts() != null) {
                for (var p : req.parts()) {
                    partialNamed.add(p.leg());
                }
            }
            // 还没发出的腿：redirect 把它原地改投，close-as-is 把它标成被取代。
            settleLegOutcomes(c, w, partialNamed, req.action() == ManualContractPlanner.Action.REDIRECT
                    || req.action() == ManualContractPlanner.Action.CLOSE_AS_IS);
            List<ManualContractPlanner.PartyRoleChange> changes = ManualContractPlanner.detectRoleChanges(locked, w, facts);
            TradeCommerceRow.Builder rBuilder = locked.toBuilder();
            ManualContractPlanner.Context ctx = new ManualContractPlanner.Context(
                    req, changes, target, lot, lotWorkflow, bidBuilder, bidWorkflow, bidChanges);
            ManualContractPlanner.PlanResult res = ManualContractPlanner.planManualAction(rBuilder, w, ctx);
            res.versionBefore = locked.getVersion();
            res.audit = ManualContractPlanner.buildAudit(req, res, nowMs);
            if (bidBuilder != null && res.linked != null) {
                res.linked.versionBefore = req.linkedVersion();
                TradeCommerceManualAction.Builder bidAudit = TradeCommerceManualAction.newBuilder()
                        .setAction(req.action().wire())
                        .setOperator(req.operator())
                        .setReason(req.reason())
                        .setAtMs(nowMs)
                        .setVersionBefore(req.linkedVersion())
                        .setLinkedCommerceId(locked.getCommerceId())
                        .setApprovalId(req.approvalId() == null ? "" : req.approvalId())
                        .setApprover(req.approver() == null ? "" : req.approver());
                if (res.linked.quarantine != null) {
                    bidAudit.setQuarantine(res.linked.quarantine);
                }
                res.linked.audit = bidAudit.build();
            }
            if (!execute) {
                return res;
            }
            w.addManualActions(res.audit);
            if (opsConsumedStage(w.getStage())) {
                // 人工动作把合同直接带到终局：此后没有 advance 替它标，名下的指令行在这里标成业务已消费，否则永远不进清理。
                store.markConsumed(c, locked.getCommerceId());
            }
            rBuilder.setWorkflowProto(w.build().toByteString()).setUpdatedMs(nowMs);
            store.save(c, rBuilder);
            if (bidBuilder != null && bidWorkflow != null && res.linked != null) {
                bidWorkflow.addManualActions(res.linked.audit);
                bidBuilder.setWorkflowProto(bidWorkflow.build().toByteString()).setUpdatedMs(nowMs);
                store.save(c, bidBuilder);
            }
            return res;
        });
    }

    private void settleLegOutcomes(Connection c, TradeCommerceWorkflow.Builder w,
            Set<String> partialLegs, boolean unissuedOk) throws SQLException {
        for (var l : w.getLegsBuilderList()) {
            if (!l.getSupersededBy().isEmpty() || l.getOutcome() != 0) {
                continue;
            }
            if (l.getOpId() == 0L) {
                if (unissuedOk || isSellerProceeds(l)) {
                    continue;
                }
                throw new ManualContractPlanner.NotAllowedException("腿 " + l.getRole() + " 尚未发出");
            }
            TradeAssetOpRow op = store.op(c, new CommerceStore.OpKey(l.getOpId(), l.getPlayerId()));
            if (op == null) {
                throw new ManualContractPlanner.NotAllowedException("腿 " + l.getRole() + " op_id="
                        + Long.toUnsignedString(l.getOpId()) + " 的资产待办行不存在");
            }
            if (op.getStatus() == 1) {
                throw new ManualContractPlanner.NotAllowedException("腿 " + l.getRole() + " op_id="
                        + Long.toUnsignedString(l.getOpId()) + " 仍在途，请等终局");
            }
            if (op.getStatus() < 2 || op.getStatus() > 6) {
                throw new ManualContractPlanner.NotAllowedException("腿 " + l.getRole() + " 资产待办状态非法: " + op.getStatus());
            }
            if (op.getStatus() == OUTCOME_PARTIAL && !partialLegs.contains(l.getRole())) {
                throw new ManualContractPlanner.NotAllowedException("腿 " + l.getRole() + " 部分发放，请用 partial 给出缺口");
            }
            l.setOutcome(op.getStatus());
            if (!op.getEscrowSnapshot().isEmpty()) {
                try {
                    l.setSnapshot(AssetSnapshot.parseFrom(op.getEscrowSnapshot()));
                } catch (InvalidProtocolBufferException bad) {
                    throw new ManualContractPlanner.NotAllowedException("托管快照损坏: " + bad.getMessage());
                }
            }
        }
    }

    private static Optional<ManualContractPlanner.PlanResult> findAlreadyExecuted(TradeCommerceRow row, String approvalId) {
        if (approvalId == null || approvalId.isEmpty()) {
            return Optional.empty();
        }
        try {
            TradeCommerceWorkflow w = TradeCommerceWorkflow.parseFrom(row.getWorkflowProto());
            for (TradeCommerceManualAction act : w.getManualActionsList()) {
                if (approvalId.equals(act.getApprovalId())) {
                    ManualContractPlanner.PlanResult done = new ManualContractPlanner.PlanResult();
                    done.alreadyExecuted = true;
                    done.versionBefore = act.getVersionBefore();
                    done.quarantine = act.hasQuarantine() ? act.getQuarantine() : null;
                    done.stage = w.getStage();
                    done.status = row.getStatus();
                    done.audit = act;
                    return Optional.of(done);
                }
            }
        } catch (InvalidProtocolBufferException ignored) {
        }
        return Optional.empty();
    }

    private static List<Long> partyPlayers(TradeCommerceRow r) {
        List<Long> ids = new ArrayList<>(2);
        if (r.getSellerPlayerId() != 0L) {
            ids.add(r.getSellerPlayerId());
        }
        if (r.getBuyerPlayerId() != 0L) {
            ids.add(r.getBuyerPlayerId());
        }
        return ids;
    }

    private static TradeCommerceRecord toRecord(TradeCommerceRow r) {
        return TradeCommerceRecord.newBuilder()
                .setCommerceId(r.getCommerceId())
                .setKind(r.getKind())
                .setStatus(r.getStatus())
                .setVersion(r.getVersion())
                .setSellerPlayerId(r.getSellerPlayerId())
                .setBuyerPlayerId(r.getBuyerPlayerId())
                .setParentId(r.getParentId())
                .setCounterpartyId(r.getCounterpartyId())
                .setMarketId(r.getMarketId())
                .setItemConfigId(r.getItemConfigId())
                .setSide(r.getSide())
                .setUnitPrice(r.getUnitPrice())
                .setCurrencyType(r.getCurrencyType())
                .setQuantity(r.getQuantity())
                .setFilledQuantity(r.getFilledQuantity())
                .setWorkflowProto(r.getWorkflowProto())
                .setRequestKey(r.getRequestKey())
                .setRequestDigest(r.getRequestDigest())
                .setCreatedMs(r.getCreatedMs())
                .setUpdatedMs(r.getUpdatedMs())
                .setExpiresMs(r.getExpiresMs())
                .build();
    }

    /** 操作人填的自由文本加双引号、转义引号与控制字符，进日志行伪造不出字段。 */
    static String quoted(String s) {
        return '"' + s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replaceAll("\\p{Cntrl}", "?") + '"';
    }
}
