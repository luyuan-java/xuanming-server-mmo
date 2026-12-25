package com.game.gate.session;

import com.game.common.net.SourcePrefixRateLimiter;
import io.netty.util.NetUtil;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * 一条客户端连接的来源环境：公网来源地址与设备摘要（规则同 C++ gate 的 {@code client_origin.h}）。验票通过时各算一次存进会话，
 * 随 {@code SessionContext} 交给业务服务做风控比对，gate 自己不据此判断。
 */
final class ClientOrigin {

    private ClientOrigin() {
    }

    /**
     * 玩家的公网来源地址，看不到时为空。
     *
     * @param peer         TCP 对端。它自己就是公网地址时，客户端是直接连过来的，{@code forwardedFor} 是他自己写的，不看
     * @param forwardedFor 对端是内网地址（边缘代理）时，代理写下的来源地址；没校验过的文本，可以为 null
     */
    static String publicAddress(SocketAddress peer, String forwardedFor) {
        String direct = peer instanceof InetSocketAddress socket ? publicText(socket.getAddress()) : "";
        // 只认字面地址：交给 InetAddress.getByName 的话，填个域名就能让 gate 去查 DNS
        byte[] forwarded = forwardedFor == null ? null : NetUtil.createByteArrayFromIpAddressString(forwardedFor);
        return direct.isEmpty() && forwarded != null ? publicText(address(forwarded)) : direct;
    }

    /** 设备标识的摘要：SHA-256 前 16 字节的十六进制，没报为空。业务只需要知道是不是同一台设备；原文不出 gate、不落库、不进日志。 */
    static String deviceDigest(String deviceId) {
        if (deviceId.isEmpty()) {
            return "";
        }
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(deviceId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sha, 0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 写成可以直接比相等的文本：IPv4 是完整地址；IPv6 只留前 64 位、后 64 位清零（同一个家里每台设备的 IPv6 都不同，逐字比永远不等）。
     * 不是公网地址回空：那是代理或集群内的地址，后面可能有成千上万的人，不能当成玩家的网络。
     */
    private static String publicText(InetAddress address) {
        if (!SourcePrefixRateLimiter.isPublicAddress(address)) {
            return "";
        }
        byte[] raw = address.getAddress();
        if (raw.length == 16) {
            Arrays.fill(raw, 8, 16, (byte) 0);
            address = address(raw);
        }
        return NetUtil.toAddressString(address);
    }

    private static InetAddress address(byte[] raw) {
        try {
            return InetAddress.getByAddress(raw);
        } catch (UnknownHostException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
