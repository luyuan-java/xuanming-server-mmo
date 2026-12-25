package com.game.ops;

/** 命令没做成：退出码 + 给操作人看的英文说明（原因与下一步）。 */
final class OpsFailure extends RuntimeException {

    /** 判定不通过，或执行到某一步失败：停在说明里写的状态，处理后重跑同一条命令。 */
    static final int FAILED = 1;
    /** 参数不对，或本机的工具、文件、集群连接用不了。 */
    static final int UNUSABLE = 2;

    private final int exitCode;

    private OpsFailure(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
    }

    static OpsFailure failed(String message) {
        return new OpsFailure(FAILED, message);
    }

    static OpsFailure unusable(String message) {
        return new OpsFailure(UNUSABLE, message);
    }

    int exitCode() {
        return exitCode;
    }
}
