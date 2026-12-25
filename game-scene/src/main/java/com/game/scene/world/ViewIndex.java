package com.game.scene.world;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 一个场景实例的视野（AOI）：格子索引 + 有向两张索引（观察者→目标、目标→观察者）。只在场景逻辑线程上使用，不加锁。
 *
 * <p><b>模型</b>（契约文档 {@code docs/reference/mmorpg-client-contract-aoi.md} §2 / §9 与 PARITY 2026-11-06 AOI 单向关注）：
 * <ul>
 *   <li>兴趣是<b>单向</b>的：{@code watching(W)} 是 W 客户端正在显示的实体，{@code watchers(T)} 是正在显示 T 的观察者
 *       （反向索引，移动/属性/技能广播的收件人）。两张表永远互为镜像；</li>
 *   <li>一条观察关系区分<b>空间来源</b>（网格邻近且非隐身）与<b>显式来源</b>（玩法登记，身份 = {@code kind + instanceId}，
 *       可并存多份，可赋予高于普通空间关注的权重及侦测隐身授权 {@code detectsStealth}），客户端永远只有一份可见状态；</li>
 *   <li>网格外的显式关注者同样在 {@code watchers(T)} 中收到广播，且目标不因此看到关注者；</li>
 *   <li>离场 / 换场景 / 销毁按两张索引与显式反向索引 O(度) 清理，不扫全节点；</li>
 *   <li>隐身开始与结束立即重判：无侦测授权的观察者收一次移除，解除时按最新位置重新加入；侦测授权只由显式来源给出；</li>
 *   <li>容量满时按有效权重淘汰最低权重项并通知观察者本人。被拒、被挤掉的附近的人不留登记，显式来源的登记留着（暂隐）；
 *       名额空出后先补暂隐的显式关注，再按权重、远近补附近的人（因别人离场空出的，在下一次 {@link #refresh} 补）；</li>
 *   <li>容量随服务器压力收缩、回升（{@link #setEffectiveCapacity}）。</li>
 * </ul>
 */
final class ViewIndex {

    /** 视野半径（2026-11-19 对齐主仓 {@code view.h}：50 m，三维距离，含等号）。 */
    static final double VIEW_RADIUS = 50.0;
    /** 离开半径：距离超过它才出空间视野（滞回带 = 视野半径 × 2，100 m）。 */
    static final double LEAVE_RADIUS = 2 * VIEW_RADIUS;
    /** 格子边长（50 m）：不小于 {@link #VIEW_RADIUS}，3×3 邻域覆盖任意三维距离 ≤ 50 m 的点。 */
    static final double CELL_SIZE = VIEW_RADIUS;
    /** 兴趣列表容量（基线 {@code kAoiListCapacityDefault} = 100）。 */
    static final int DEFAULT_CAPACITY = 100;
    /** 移动中的人相对上次重判的位置累计位移（米，三维）达到它才重判。 */
    static final double REFRESH_DISTANCE = 1.0;
    private static final double REFRESH_DISTANCE_SQUARED = REFRESH_DISTANCE * REFRESH_DISTANCE;

    /** 空间普通实体默认权重。 */
    static final int WEIGHT_SPATIAL_NORMAL = 10;
    /** 空间队友优先权重。 */
    static final int WEIGHT_TEAMMATE = 50;
    /** 战斗交手显式关注权重（除钉住外最高，L625）。 */
    static final int WEIGHT_COMBAT = 100;
    /** 钉住最高权重（L625）。 */
    static final int WEIGHT_PINNED = 1000;
    /** 战斗交手显式关注来源 kind。 */
    static final int KIND_COMBAT = 100;

    /** 显式关注来源身份键：{@code kind + instanceId} 唯一确定一份显式来源。 */
    record ExplicitKey(int kind, long instanceId) {
    }

    /** 一份显式关注来源：允许同一对 (observer, target) 并存多份来源，客户端仅见一份可见状态。 */
    record ExplicitSource(int kind, long instanceId, int weight, boolean detectsStealth) {
        ExplicitKey key() {
            return new ExplicitKey(kind, instanceId);
        }
    }

    record Entered(List<ScenePlayer> seen, List<ScenePlayer> seers, ViewChanges displaced) {
    }

    record Reentered(List<ScenePlayer> lostWatching, List<ScenePlayer> lostWatchers,
                     List<ScenePlayer> seen, List<ScenePlayer> seers, ViewChanges displaced) {
    }

    Reentered reenter(ScenePlayer player) {
        List<ScenePlayer> lostWatching = List.copyOf(watching(player));
        List<ScenePlayer> lostWatchers = leave(player);
        Entered entered = enter(player);
        return new Reentered(lostWatching, lostWatchers, entered.seen(), entered.seers(), entered.displaced());
    }

    private final int capacity;
    private int effectiveCapacity;
    private final GridIndex<Interest> grid = new GridIndex<>(CELL_SIZE);
    private final Map<ScenePlayer, Interest> interests = new HashMap<>();
    private final List<Interest> pendingRefresh = new ArrayList<>();
    /** 满着的时候有人离场、空出了名额的观察者，下一次 {@link #refresh} 补回。 */
    private final Set<Interest> freed = new LinkedHashSet<>();
    private final List<Interest> candidates = new ArrayList<>();

    ViewIndex() {
        this(DEFAULT_CAPACITY);
    }

    ViewIndex(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("兴趣列表容量必须为正数: " + capacity);
        }
        this.capacity = capacity;
        this.effectiveCapacity = capacity;
    }

    int capacity() {
        return capacity;
    }

    int effectiveCapacity() {
        return effectiveCapacity;
    }

    /**
     * 服务器压力改了每个观察者最多显示多少人（{@link AoiLoadMonitor}；不会超过本索引的容量）：收缩时留下权重高的、同权重离得近的，
     * 其余裁掉；回升时原来满着的观察者补回。返回裁掉的条数。
     */
    int setEffectiveCapacity(int nextCapacity, ViewChanges out) {
        int previous = effectiveCapacity;
        effectiveCapacity = Math.max(1, Math.min(capacity, nextCapacity));
        int trimmed = 0;
        if (effectiveCapacity < previous) {
            for (Interest watcher : interests.values()) {
                trimmed += trim(watcher, out);
            }
        } else if (effectiveCapacity > previous) {
            for (Interest watcher : interests.values()) {
                if (watcher.watching.size() >= previous) {
                    refill(watcher, out);
                }
            }
        }
        return trimmed;
    }

    /** 一条候选在名额里的先后：权重高的在前，同权重近的在前。 */
    private record Ranked(Interest target, int weight, double distanceSquared) {
        static final Comparator<Ranked> KEEP_FIRST = Comparator.comparingInt(Ranked::weight).reversed()
                .thenComparingDouble(Ranked::distanceSquared);
    }

    private int trim(Interest watcher, ViewChanges out) {
        if (watcher.watching.size() <= effectiveCapacity) {
            return 0;
        }
        Vec3 at = watcher.player.position();
        List<Ranked> shown = new ArrayList<>(watcher.watching.size());
        for (ScenePlayer target : watcher.watching) {
            shown.add(new Ranked(interests.get(target), effectiveWeight(watcher, target),
                    target.position().distanceSquared(at)));
        }
        shown.sort(Ranked.KEEP_FIRST);
        List<Ranked> excess = shown.subList(effectiveCapacity, shown.size());
        for (Ranked victim : excess) {
            hide(watcher, victim.target(), out);
        }
        return excess.size();
    }

    /** 玩家按当前位置进入本场景。返回双方各自新看见了谁。 */
    Entered enter(ScenePlayer entrant) {
        return enter(entrant, List.of());
    }

    /**
     * 他刚从这里让出归属、又回到原处，{@code stillShowing} 是客户端还显示着他的人：离他不到出视野的距离就接着互相看得见，
     * 同没离开过一样。其余的人照常按进视野的距离判。
     */
    Entered enter(ScenePlayer entrant, Collection<ScenePlayer> stillShowing) {
        if (interests.containsKey(entrant)) {
            throw new IllegalStateException("玩家已在本场景的视野索引里: " + entrant.playerId());
        }
        Interest mine = new Interest(entrant);
        interests.put(entrant, mine);
        Vec3 at = entrant.position();
        mine.evaluatedAt = at;
        grid.insert(mine, at.x(), at.y());

        List<ScenePlayer> seers = new ArrayList<>();
        ViewChanges displaced = new ViewChanges();
        ViewChanges mineEvicted = new ViewChanges(); // 不下发：进场者还什么都没收到，它的列表整份由 seen 带
        candidates.clear();
        for (ScenePlayer watcher : stillShowing) {
            Interest theirs = interests.get(watcher);
            if (theirs != null && watcher.position().within(at, LEAVE_RADIUS)) {
                candidates.add(theirs);
            }
        }
        int resumed = candidates.size();
        grid.collectAround(mine, candidates);
        for (int c = 0; c < candidates.size(); c++) {
            Interest theirs = candidates.get(c);
            if (theirs == mine || c >= resumed && !theirs.player.position().within(at, VIEW_RADIUS)) {
                continue;
            }
            if (!theirs.stealthed) {
                showNearby(mine, theirs, mineEvicted);
            }
            if (!mine.stealthed && showNearby(theirs, mine, displaced)) {
                seers.add(theirs.player);
            }
        }
        candidates.clear();
        return new Entered(new ArrayList<>(mine.watching), seers, displaced);
    }

    /**
     * 玩家离开本场景：按正反向两张索引与显式关注反向索引彻底清理，不扫全节点。返回离开前看得见它的人；
     * 其中原来满着的，空出的名额在下一次 {@link #refresh} 补回。
     */
    List<ScenePlayer> leave(ScenePlayer leaver) {
        Interest mine = interests.remove(leaver);
        if (mine == null) {
            return List.of();
        }
        grid.remove(mine);
        if (mine.pendingRefresh) {
            pendingRefresh.remove(mine);
            mine.pendingRefresh = false;
        }
        freed.remove(mine);
        for (ScenePlayer target : mine.watching) {
            Interest targetState = interests.get(target);
            if (targetState != null) {
                targetState.watchedBy.remove(leaver);
            }
        }
        for (ScenePlayer target : new ArrayList<>(mine.explicitTargets.keySet())) {
            Interest targetState = interests.get(target);
            if (targetState != null) {
                targetState.explicitObservers.remove(leaver);
            }
        }
        mine.explicitTargets.clear();
        mine.spatialTargets.clear();

        List<ScenePlayer> watchers = new ArrayList<>(mine.watchedBy);
        for (ScenePlayer watcher : watchers) {
            Interest watcherState = interests.get(watcher);
            if (watcherState != null) {
                if (isFull(watcherState)) {
                    freed.add(watcherState);
                }
                watcherState.watching.remove(leaver);
                watcherState.spatialTargets.remove(leaver);
            }
        }
        for (ScenePlayer observer : new ArrayList<>(mine.explicitObservers)) {
            Interest obsState = interests.get(observer);
            if (obsState != null) {
                obsState.explicitTargets.remove(leaver);
            }
        }
        mine.explicitObservers.clear();
        return watchers;
    }

    /** 登记一条单向显式关注（不反向建立 target→observer）；可跨网格、可多来源并存、可携带侦测隐身授权与权重。 */
    boolean addExplicitInterest(ScenePlayer observer, ScenePlayer target, ExplicitSource source, ViewChanges out) {
        Objects.requireNonNull(source, "source");
        if (observer == null || target == null || observer == target) {
            return false;
        }
        Interest obs = interests.get(observer);
        Interest tgt = interests.get(target);
        if (obs == null || tgt == null) {
            return false;
        }
        obs.explicitTargets.computeIfAbsent(target, k -> new LinkedHashMap<>()).put(source.key(), source);
        tgt.explicitObservers.add(observer);
        if (!canSee(obs, tgt)) {
            return false;
        }
        return showExplicit(obs, tgt, out);
    }

    /** 撤除一条显式关注来源；仍存在其他有效来源（另一显式来源或未隐身空间来源）时保持可见不断链，否则移除并回补暂隐显式关注。 */
    boolean removeExplicitInterest(ScenePlayer observer, ScenePlayer target, int kind, long instanceId, ViewChanges out) {
        if (observer == null || target == null) {
            return false;
        }
        Interest obs = interests.get(observer);
        Interest tgt = interests.get(target);
        if (obs == null || tgt == null) {
            return false;
        }
        Map<ExplicitKey, ExplicitSource> map = obs.explicitTargets.get(target);
        if (map == null || map.remove(new ExplicitKey(kind, instanceId)) == null) {
            return false;
        }
        if (map.isEmpty()) {
            obs.explicitTargets.remove(target);
            tgt.explicitObservers.remove(observer);
        }
        if (obs.watching.contains(target) && !canSee(obs, tgt)) {
            hideAndRefill(obs, tgt, out);
        }
        return true;
    }

    /**
     * 切换目标隐身态并立即重判视野：
     * <ul>
     *   <li>进入隐身：无侦测授权的观察者收一次移除，保留非侦测显式登记为暂隐，并为空出名额的观察者回补其他显式关注；</li>
     *   <li>解除隐身：按目标最新位置对显式关注者与 3×3 空间邻域重判并重新创建可见边。</li>
     * </ul>
     * 眼下只有用例在调：大世界实时 buff 没有命中来源，Buff 表里也没有隐身（33 型）的行；接入条件见 {@code docs/design/architecture.md} §4.9。
     */
    void setStealth(ScenePlayer target, boolean stealthed, ViewChanges out) {
        Interest tgt = interests.get(target);
        if (tgt == null || tgt.stealthed == stealthed) {
            return;
        }
        tgt.stealthed = stealthed;
        if (stealthed) {
            List<ScenePlayer> currentWatchers = new ArrayList<>(tgt.watchedBy);
            for (ScenePlayer watcher : currentWatchers) {
                Interest obs = interests.get(watcher);
                if (obs != null && !hasStealthDetection(obs, target)) {
                    hideAndRefill(obs, tgt, out);
                }
            }
            return;
        }
        // 隐身结束：按最新位置重判显式关注者与空间邻域
        Vec3 at = target.position();
        for (ScenePlayer observer : new ArrayList<>(tgt.explicitObservers)) {
            Interest obs = interests.get(observer);
            if (obs != null) {
                showExplicit(obs, tgt, out);
            }
        }
        candidates.clear();
        grid.collectAround(tgt, candidates);
        for (int c = 0; c < candidates.size(); c++) {
            Interest obs = candidates.get(c);
            if (obs != tgt && obs.player.position().within(at, VIEW_RADIUS) && showNearby(obs, tgt, out)) {
                out.added(obs.player, target);
            }
        }
        candidates.clear();
    }

    void moved(ScenePlayer player) {
        Interest interest = interests.get(player);
        if (interest == null) {
            throw new IllegalStateException("玩家不在本场景的视野索引里: " + player.playerId());
        }
        Vec3 at = player.position();
        grid.move(interest, at.x(), at.y());
        if (!interest.pendingRefresh) {
            interest.pendingRefresh = true;
            pendingRefresh.add(interest);
        }
    }

    void refresh(ViewChanges out) {
        if (!freed.isEmpty()) {
            for (Interest watcher : freed) {
                refill(watcher, out);
            }
            freed.clear();
        }
        if (pendingRefresh.isEmpty()) {
            return;
        }
        int kept = 0;
        for (int i = 0; i < pendingRefresh.size(); i++) {
            Interest mine = pendingRefresh.get(i);
            Vec3 at = mine.player.position();
            if (!mine.player.velocity().isOrigin()
                    && at.distanceSquared(mine.evaluatedAt) < REFRESH_DISTANCE_SQUARED) {
                pendingRefresh.set(kept++, mine);
                continue;
            }
            mine.pendingRefresh = false;
            mine.evaluatedAt = at;
            reevaluate(mine, at, out);
        }
        candidates.clear();
        for (int last = pendingRefresh.size() - 1; last >= kept; last--) {
            pendingRefresh.remove(last);
        }
    }

    void refreshTeam(ScenePlayer player, ViewChanges out) {
        Interest mine = interests.get(player);
        if (mine == null) return;
        reevaluate(mine, player.position(), out);
        candidates.clear();
    }

    private void reevaluate(Interest mine, Vec3 at, ViewChanges out) {
        ScenePlayer mover = mine.player;
        boolean mineWasFull = isFull(mine);
        for (Iterator<ScenePlayer> it = mine.watching.iterator(); it.hasNext(); ) {
            ScenePlayer target = it.next();
            if (!target.position().within(at, LEAVE_RADIUS)) {
                mine.spatialTargets.remove(target);
                Interest tgt = interests.get(target);
                if (tgt == null || !canSee(mine, tgt)) {
                    it.remove();
                    if (tgt != null) {
                        tgt.watchedBy.remove(mover);
                    }
                    out.removed(mover, target);
                }
            }
        }
        if (mineWasFull) {
            refill(mine, out);
        }
        for (Iterator<ScenePlayer> it = mine.watchedBy.iterator(); it.hasNext(); ) {
            ScenePlayer watcher = it.next();
            if (!watcher.position().within(at, LEAVE_RADIUS)) {
                Interest obs = interests.get(watcher);
                if (obs != null) {
                    obs.spatialTargets.remove(mover);
                    if (!canSee(obs, mine)) {
                        boolean obsWasFull = isFull(obs);
                        it.remove();
                        obs.watching.remove(mover);
                        out.removed(watcher, mover);
                        if (obsWasFull) {
                            refill(obs, out);
                        }
                    }
                } else {
                    it.remove();
                }
            }
        }
        candidates.clear();
        grid.collectAround(mine, candidates);
        for (int c = 0; c < candidates.size(); c++) {
            Interest theirs = candidates.get(c);
            if (theirs == mine || !theirs.player.position().within(at, VIEW_RADIUS)) {
                continue;
            }
            if (!theirs.stealthed && showNearby(mine, theirs, out)) {
                out.added(mover, theirs.player);
            }
            if (!mine.stealthed && showNearby(theirs, mine, out)) {
                out.added(theirs.player, mover);
            }
        }
    }

    Set<ScenePlayer> watchers(ScenePlayer target) {
        Interest interest = interests.get(target);
        return interest == null ? Set.of() : interest.watchedByView;
    }

    Set<ScenePlayer> watching(ScenePlayer watcher) {
        Interest interest = interests.get(watcher);
        return interest == null ? Set.of() : interest.watchingView;
    }

    boolean contains(ScenePlayer player) {
        return interests.containsKey(player);
    }

    int size() {
        return interests.size();
    }

    int pendingMoves() {
        return pendingRefresh.size();
    }

    void clear() {
        grid.clear();
        interests.clear();
        pendingRefresh.clear();
        freed.clear();
        candidates.clear();
    }

    private boolean canSee(Interest watcher, Interest target) {
        if (target.stealthed) {
            return hasStealthDetection(watcher, target.player);
        }
        return watcher.spatialTargets.contains(target.player) || watcher.explicitTargets.containsKey(target.player);
    }

    private static boolean hasStealthDetection(Interest watcher, ScenePlayer target) {
        Map<ExplicitKey, ExplicitSource> map = watcher.explicitTargets.get(target);
        if (map == null || map.isEmpty()) {
            return false;
        }
        for (ExplicitSource src : map.values()) {
            if (src.detectsStealth()) {
                return true;
            }
        }
        return false;
    }

    /** 正在显示的目标占名额的权重：各来源里最高的。 */
    private static int effectiveWeight(Interest watcher, ScenePlayer target) {
        int explicit = explicitWeight(watcher, target);
        return watcher.spatialTargets.contains(target) ? Math.max(explicit, nearbyWeight(watcher.player, target)) : explicit;
    }

    private static int nearbyWeight(ScenePlayer watcher, ScenePlayer target) {
        return teammates(watcher, target) ? WEIGHT_TEAMMATE : WEIGHT_SPATIAL_NORMAL;
    }

    /** 显式来源里最高的权重；没有显式来源为 0。 */
    private static int explicitWeight(Interest watcher, ScenePlayer target) {
        Map<ExplicitKey, ExplicitSource> sources = watcher.explicitTargets.get(target);
        if (sources == null) {
            return 0;
        }
        int weight = 0;
        for (ExplicitSource source : sources.values()) {
            weight = Math.max(weight, source.weight());
        }
        return weight;
    }

    /**
     * 附近的人看得见了：已在显示的记上空间来源，没显示的争一个名额（挤掉谁记进 {@code evicted}）。返回这次有没有显示出来。
     * 被拒的不留登记，所以人来人往也不会在满着的观察者身上越积越多；名额空出后由 {@link #refill} 重扫附近补回。
     */
    private boolean showNearby(Interest watcher, Interest target, ViewChanges evicted) {
        ScenePlayer nearby = target.player;
        boolean shown = false;
        if (!watcher.watching.contains(nearby)) {
            int weight = Math.max(nearbyWeight(watcher.player, nearby), explicitWeight(watcher, nearby));
            if (weight == WEIGHT_SPATIAL_NORMAL && isFull(watcher)) {
                return false; // 普通的人挤不掉任何人，满了就不必扫表
            }
            if (!show(watcher, target, weight, evicted)) {
                return false;
            }
            shown = true;
        }
        watcher.spatialTargets.add(nearby);
        return shown;
    }

    /** 按显式来源显示。人就在附近的同时记上空间来源：显式来源撤掉以后照样看得见。 */
    private boolean showExplicit(Interest watcher, Interest target, ViewChanges out) {
        if (!show(watcher, target, explicitWeight(watcher, target.player), out)) {
            return false;
        }
        if (!target.stealthed && target.player.position().within(watcher.player.position(), VIEW_RADIUS)) {
            watcher.spatialTargets.add(target.player);
        }
        out.added(watcher.player, target.player);
        return true;
    }

    /**
     * 让 watcher 显示 target；满着时挤掉权重最低、且严格低于 {@code weight} 的最早一个，记进 {@code evicted}。
     * 返回这次有没有显示出来（已在显示也是 false）。
     */
    private boolean show(Interest watcher, Interest target, int weight, ViewChanges evicted) {
        if (watcher.watching.contains(target.player)) {
            return false;
        }
        if (isFull(watcher)) {
            ScenePlayer victim = null;
            int victimWeight = weight;
            for (ScenePlayer existing : watcher.watching) {
                int existingWeight = effectiveWeight(watcher, existing);
                if (existingWeight < victimWeight) {
                    victimWeight = existingWeight;
                    victim = existing;
                }
            }
            if (victim == null) {
                return false;
            }
            hide(watcher, interests.get(victim), evicted);
        }
        watcher.watching.add(target.player);
        target.watchedBy.add(watcher.player);
        return true;
    }

    /** watcher 不再显示 target。显式来源的登记留着（暂隐）。 */
    private static void hide(Interest watcher, Interest target, ViewChanges out) {
        watcher.watching.remove(target.player);
        watcher.spatialTargets.remove(target.player);
        target.watchedBy.remove(watcher.player);
        out.removed(watcher.player, target.player);
    }

    private void hideAndRefill(Interest watcher, Interest target, ViewChanges out) {
        boolean wasFull = isFull(watcher);
        hide(watcher, target, out);
        if (wasFull) {
            refill(watcher, out);
        }
    }

    /**
     * 补满空出的名额：先按权重补暂隐的显式关注，再按权重、远近补附近的人，不用等谁走动。
     * 只有原来满着的观察者才可能有被拒、被挤掉的人，没满的不必调。
     */
    private void refill(Interest watcher, ViewChanges out) {
        if (isFull(watcher)) {
            return;
        }
        List<Ranked> waiting = new ArrayList<>();
        for (ScenePlayer target : watcher.explicitTargets.keySet()) {
            Interest state = interests.get(target);
            if (state != null && !watcher.watching.contains(target) && canSee(watcher, state)) {
                waiting.add(new Ranked(state, explicitWeight(watcher, target), 0));
            }
        }
        waiting.sort(Ranked.KEEP_FIRST);
        for (Ranked next : waiting) {
            if (isFull(watcher)) {
                return;
            }
            showExplicit(watcher, next.target(), out);
        }
        waiting.clear();
        Vec3 at = watcher.player.position();
        List<Interest> around = new ArrayList<>(); // 不能用 candidates：重判遍历它的时候会走到这里
        grid.collectAround(watcher, around);
        for (Interest near : around) {
            if (near != watcher && !near.stealthed && !watcher.watching.contains(near.player)
                    && near.player.position().within(at, VIEW_RADIUS)) {
                waiting.add(new Ranked(near, nearbyWeight(watcher.player, near.player),
                        near.player.position().distanceSquared(at)));
            }
        }
        waiting.sort(Ranked.KEEP_FIRST);
        for (Ranked next : waiting) {
            if (isFull(watcher)) {
                return;
            }
            if (showNearby(watcher, next.target(), out)) {
                out.added(watcher.player, next.target().player);
            }
        }
    }

    private static boolean teammates(ScenePlayer first, ScenePlayer second) {
        return first.teamId() != 0 && first.teamId() == second.teamId();
    }

    private boolean isFull(Interest interest) {
        return interest.watching.size() >= effectiveCapacity;
    }

    /** 一个玩家在本场景的兴趣状态。两张可见表互为镜像：A ∈ watching(B) ⇔ B ∈ watchedBy(A)。 */
    private static final class Interest {

        final ScenePlayer player;
        final Set<ScenePlayer> watching = new LinkedHashSet<>();
        final Set<ScenePlayer> watchedBy = new LinkedHashSet<>();
        final Set<ScenePlayer> watchingView = Collections.unmodifiableSet(watching);
        final Set<ScenePlayer> watchedByView = Collections.unmodifiableSet(watchedBy);
        /** 因为就在附近而显示的目标：一定在 {@link #watching} 里，被拒、被挤掉的不留。 */
        final Set<ScenePlayer> spatialTargets = new HashSet<>();
        /** 显式关注正向表：target → (kind, instanceId) → source。 */
        final Map<ScenePlayer, Map<ExplicitKey, ExplicitSource>> explicitTargets = new LinkedHashMap<>();
        /** 显式关注反向表：谁显式关注了本实体（供离场 O(度) 清理）。 */
        final Set<ScenePlayer> explicitObservers = new HashSet<>();
        /** 是否处于隐身态。 */
        boolean stealthed;
        boolean pendingRefresh;
        Vec3 evaluatedAt;

        Interest(ScenePlayer player) {
            this.player = player;
        }
    }
}
