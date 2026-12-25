package com.game.common.startup;

import com.game.common.RunMode;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 写进节点目录的通告地址：别的机器照着它来连。登记一个连不到的地址不会有任何报错，对方只是连到自己身上，所以写目录之前先核对。
 *
 * <p>只看字面量、不解析主机名：本机解析出来的未必是别人看到的（{@code /etc/hosts} 常把自己的主机名写成 127.0.1.1）。
 */
public final class AdvertiseHost {

    private AdvertiseHost() {
    }

    /**
     * 空、{@code 0.0.0.0}、{@code ::}（意思是监听全部网卡，不是能连的地址）一律拒启；回环地址只在生产模式拒启，本机切片就用它。
     *
     * @param property 报错时点名的配置项
     */
    public static void mustPass(String service, String property, String host, RunMode runMode) {
        if (host == null || host.isBlank() || isUnspecified(host.strip())) {
            throw new IllegalStateException(service + " refuses to start: " + property + "=\"" + host
                    + "\" is not an address other machines can connect to");
        }
        if (runMode == RunMode.PROD && isLoopback(host.strip())) {
            throw new IllegalStateException(service + " refuses to start: " + property + "=" + host
                    + " is a loopback address, other machines would connect to themselves; set GAME_ADVERTISE_HOST");
        }
    }

    /** {@code localhost} 或回环 IP 字面量（IPv4 127/8、IPv6 ::1）；主机名一律不解析。 */
    public static boolean isLoopback(String host) {
        InetAddress literal = literal(host);
        return host.equalsIgnoreCase("localhost") || literal != null && literal.isLoopbackAddress();
    }

    private static boolean isUnspecified(String host) {
        InetAddress literal = literal(host);
        return literal != null && literal.isAnyLocalAddress();
    }

    /** IP 字面量；不是字面量返回 null。{@code getByName} 对字面量只做格式解析，不查 DNS。 */
    private static InetAddress literal(String host) {
        boolean v6 = host.indexOf(':') >= 0 && host.chars().allMatch(c -> Character.digit(c, 16) >= 0 || ":.[]".indexOf(c) >= 0);
        boolean v4 = host.chars().allMatch(c -> c >= '0' && c <= '9' || c == '.') && host.chars().filter(c -> c == '.').count() == 3;
        if (!v6 && !v4) {
            return null;
        }
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
