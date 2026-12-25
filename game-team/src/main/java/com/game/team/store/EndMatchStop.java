package com.game.team.store;

/** {@link TeamStore#endMatch} 的结局（基线 store.go EndMatchStop）。只有 {@link #RELEASED} 写了记录。 */
public enum EndMatchStop {
    /** 已清锁（{@link EndMatchResult#commit()} 有值）。 */
    RELEASED,
    /** 记录已不存在，不写。 */
    RECORD_MISSING,
    /** 锁已被清或已重新加锁（token 不符），不写。 */
    TOKEN_MISMATCH,
    /** 匹配还没有落库的终局，或循环到截止仍是冲突 / 故障（见 {@link TeamStore#endMatchDeadlineMs}）：没有写，锁和开战原件留给后台恢复。 */
    DEADLINE,
    /** 退避等待被中断（进程正在停机），锁和开战原件留给后台恢复。Java 独有：基线进程退出不等 EndMatch。 */
    INTERRUPTED
}
