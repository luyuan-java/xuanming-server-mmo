package com.game.common.startup;

import com.sun.management.UnixOperatingSystemMXBean;
import java.lang.management.ManagementFactory;

/**
 * 启动时核对进程可打开的文件数上限：低于「客户端连接上限 + 4096 余量」即拒绝启动（对齐 C++ {@code open_file_limit.h}）。
 *
 * <p>软限不用自己抬：HotSpot 缺省开着 {@code MaxFDLimit}，启动时已把软限抬到硬限，这里读到的就是抬完的值。
 * 只在 Linux 上核对，本地 Windows / macOS 开发不受影响。
 */
public final class OpenFileLimit {

    /** 设为 {@code warn} 时不够仅告警并照常启动（硬限暂时改不了的短时应急）；其余取值均按拒启处理。 */
    public static final String MODE_ENV = "NODE_OPEN_FILE_LIMIT_MODE";

    /** 节点间连接、Redis / Kafka / Nacos 客户端、jar 与日志文件的余量，与 C++ 同值。 */
    public static final long NON_CLIENT_RESERVE = 4096;

    private OpenFileLimit() {
    }

    /** 上限不够时抛异常；{@code maxClientConnections} 是客户端面的准入上限，没有客户端面或不限时给 0。 */
    public static void mustPass(String service, int maxClientConnections) {
        if (!System.getProperty("os.name").startsWith("Linux")
                || !(ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean os)) {
            return;
        }
        String refusal = judge(os.getMaxFileDescriptorCount(), maxClientConnections, System.getenv(MODE_ENV));
        if (refusal != null) {
            throw new IllegalStateException(service + " refuses to start: " + refusal);
        }
    }

    /** 可启动返回 null；需拒启返回原因说明。仅 {@code "warn"} 在不够时放行。 */
    public static String judge(long maxOpenFiles, int maxClientConnections, String mode) {
        long required = maxClientConnections + NON_CLIENT_RESERVE;
        String measured = "open file limit is " + maxOpenFiles + ", " + required + " needed (" + maxClientConnections
                + " client connections + " + NON_CLIENT_RESERVE + ")";
        if (maxOpenFiles >= required) {
            System.err.println("open file limit check passed: " + measured);
            return null;
        }
        String reason = measured + "; raise the hard nofile limit or lower the connection cap, or set "
                + MODE_ENV + "=warn to start anyway";
        if ("warn".equals(mode)) {
            System.err.println("open file limit check failed but " + MODE_ENV + "=warn: " + reason);
            return null;
        }
        return reason;
    }
}
