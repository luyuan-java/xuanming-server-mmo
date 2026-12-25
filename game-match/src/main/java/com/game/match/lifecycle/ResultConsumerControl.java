package com.game.match.lifecycle;

/**
 * 对局结果消费（{@code match-rating-consumer}：来源归档 + 评分入账）的启停口：{@link MatchLifecycle} 只经它启停，不认识具体的消费类。
 * 评分包把自己的消费者做成这个接口的 bean（一个进程恰好一个，生产实现是 {@code rating.BattleResultIngest}）。上下文里没有这个 bean 时进程拒绝启动。
 *
 * <p><b>契约</b>（match-spec §9.8 第 9 步、§5.3）：
 * <ul>
 *   <li>实现<b>不得自己启停</b>（理由同 {@link MatcherControl}）：消费排在凑单之后启动、凑单与工作池停完之后才停。</li>
 *   <li>{@link #start} 只调一次，在启动线程上（Dubbo 已导出、凑单已启动之后），不阻塞：topic 在装配期已经核对过，建连、拉取、入账都在自己的线程上。</li>
 *   <li>{@link #stop} 停止拉取并等手上这一条入账结束（有界），未提交的位点留给下次启动重放（入账按 battle_id 幂等）。幂等；
 *       没 {@link #start} 过也能调；不抛异常。</li>
 * </ul>
 */
public interface ResultConsumerControl {

    /** 开始消费。 */
    void start();

    /** 停止消费。 */
    void stop();
}
