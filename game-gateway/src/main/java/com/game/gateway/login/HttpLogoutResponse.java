package com.game.gateway.login;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code POST /api/logout} 应答（恒 HTTP 200）：0 这次登录的令牌已全部作废（本来就无效也是 0）；401 没带 refresh token；
 * 429 限流；500 login 不可用或内部错误，令牌可能还有效。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HttpLogoutResponse(int code, String message) {
}
