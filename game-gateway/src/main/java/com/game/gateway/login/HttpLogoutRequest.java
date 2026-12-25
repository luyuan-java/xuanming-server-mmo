package com.game.gateway.login;

/** {@code POST /api/logout} 请求体：要作废的那次登录的 refresh token（当前的或已轮换掉的都行）。 */
public record HttpLogoutRequest(String refreshToken) {
}
