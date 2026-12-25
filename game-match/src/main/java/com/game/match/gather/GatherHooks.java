package com.game.match.gather;

import com.game.match.proto.BattlePlacement;
import java.util.List;

/**
 * 开局留给观战的接缝（spectate-spec §4.6）。bean 由观战包提供（{@code spectate.WatchableConfiguration} 的 {@code SpectateGatherHooks}）：
 * 开局前清退正在观战的参战者、开局后登记这一场的展示数据、散场后收掉它。
 * {@link #NOOP} 只给不关心观战的测试用（生产装配里没有它）。
 *
 * <p><b>契约</b>：前两个方法在推进成局的<b>虚拟线程</b>上被同步调用，可以阻塞（{@link #beforePrepare} 每名成员至多 3 s），
 * 但不得在 {@code synchronized} 块里阻塞。{@link #onStarted} 抛出的异常会被吞掉并记日志，不影响开局。
 */
public interface GatherHooks {

    /** 什么都不做（测试里不关心观战时用）。 */
    GatherHooks NOOP = new GatherHooks() {
        @Override
        public void beforePrepare(List<Long> members) {
        }

        @Override
        public void onStarted(BattlePlacement placement) {
        }
    };

    /**
     * 在备战之前调用，每条开局路都经过。随后没开成时，这里做过的事不回滚。
     *
     * @param members 参战名单
     */
    void beforePrepare(List<Long> members);

    /**
     * 房间建好之后调用。<b>失败路径不调它</b>；恢复扫描确认房间已建时可能再调一次，实现须幂等。
     *
     * @param placement 这一局的位置与展示字段
     */
    void onStarted(BattlePlacement placement);

    /** 终局已提交、结果已发出之后在另起的虚拟线程上调用。尽力而为：漏掉的由各键的到期时间兜底。 */
    default void onEnded(long battleId) {
    }
}
