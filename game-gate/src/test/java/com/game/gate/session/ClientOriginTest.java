package com.game.gate.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;

/** 来源环境的取法：对端是公网就用对端、不看代理头；对端是内网才取代理写下的地址；非公网一律回空。 */
class ClientOriginTest {

    @Test
    void 对端是公网时不看代理头_IPv6只留前64位_映射地址按IPv4算() throws UnknownHostException {
        assertThat(ClientOrigin.publicAddress(peer("203.0.113.9"), "198.51.100.7")).isEqualTo("203.0.113.9");
        assertThat(ClientOrigin.publicAddress(peer("2001:db9:1:2:3:4:5:6"), null)).isEqualTo("2001:db9:1:2::");
        assertThat(ClientOrigin.publicAddress(peer("::ffff:203.0.113.9"), null)).isEqualTo("203.0.113.9");
    }

    @Test
    void 对端是内网时取代理写下的地址_看不到公网地址回空() throws UnknownHostException {
        assertThat(ClientOrigin.publicAddress(peer("10.0.0.8"), "203.0.113.9")).isEqualTo("203.0.113.9");
        assertThat(ClientOrigin.publicAddress(peer("10.0.0.8"), "2001:db9:1:2:3:4:5:6")).isEqualTo("2001:db9:1:2::");
        assertThat(ClientOrigin.publicAddress(peer("10.0.0.8"), "::ffff:203.0.113.9")).isEqualTo("203.0.113.9");
        for (String useless : new String[] {null, "", "192.168.1.4", "::1", "localhost", "example.com", "203.0.113.9:443"}) {
            assertThat(ClientOrigin.publicAddress(peer("127.0.0.1"), useless)).as("代理头 %s", useless).isEmpty();
        }
        assertThat(ClientOrigin.publicAddress(null, null)).isEmpty();
    }

    @Test
    void 设备摘要是SHA256前16字节的十六进制_没报为空() {
        assertThat(ClientOrigin.deviceDigest("")).isEmpty();
        assertThat(ClientOrigin.deviceDigest("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223");
    }

    private static InetSocketAddress peer(String literal) throws UnknownHostException {
        return new InetSocketAddress(InetAddress.getByName(literal), 40000);
    }
}
