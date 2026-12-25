package com.game.ops;

import java.time.Duration;
import java.util.List;

/** 起外部命令（kubectl、helm、git、gh、docker）的唯一出口。单测换成假实现，断言命令序列。 */
interface CommandRunner {

    record Result(int exitCode, String stdout, String stderr) {

        public boolean ok() {
            return exitCode == 0;
        }
    }

    /**
     * 参数原样交给进程，不经 shell。命令不存在抛 {@link OpsFailure}（退出码 2）；超时按失败返回。
     *
     * @param stdin null = 没有输入。秘密只从这里走
     */
    Result run(List<String> command, String stdin, Duration timeout);

    /** 起一个常驻的 {@code kubectl port-forward}，等它报出本地端口。 */
    Tunnel forward(List<String> command);

    interface Tunnel extends AutoCloseable {

        int localPort();

        @Override
        void close();
    }
}
