package com.game.gm;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/** 后台各 REST 入口共用的请求解析、回包外形与错误映射。 */
public abstract class GmRestSupport {

    protected static final int DEFAULT_MAX_BODY_BYTES = 16_384;

    protected final ObjectMapper json;

    protected GmRestSupport(ObjectMapper json) {
        this.json = json;
    }

    /** 请求体必须是一个 JSON 对象；重复键、多余内容与超长一律拒绝。 */
    protected final ObjectNode parse(String body, int maxBytes) {
        if (body == null || body.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            bad("请求体过大");
        }
        try (JsonParser parser = json.getFactory().createParser(body)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode node = json.readTree(parser);
            if (!(node instanceof ObjectNode obj) || parser.nextToken() != null) {
                bad("请求 JSON 无效");
                return null;
            }
            return obj;
        } catch (IOException e) {
            bad("请求 JSON 无效");
            return null;
        }
    }

    protected static void fields(ObjectNode node, Set<String> allowed) {
        node.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                bad("存在未知字段");
            }
        });
    }

    protected static String uuid(ObjectNode input) {
        String clientId = text(input, "clientRequestId", 1, 36);
        try {
            if (!UUID.fromString(clientId).toString().equals(clientId)) {
                bad("请求号无效");
            }
        } catch (IllegalArgumentException e) {
            bad("请求号无效");
        }
        return clientId;
    }

    protected static String text(ObjectNode input, String field, int min, int max) {
        JsonNode value = input.get(field);
        if (value == null || !value.isTextual()) {
            bad(field + " 必须是文本");
        }
        String result = value.textValue();
        int length = result.codePointCount(0, result.length());
        if (length < min || length > max || (min > 0 && result.isBlank())) {
            bad(field + " 长度无效");
        }
        return result;
    }

    protected static int integer(ObjectNode input, String field, int min, int max) {
        JsonNode value = input.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < min || value.intValue() > max) {
            bad(field + " 超出允许范围");
        }
        return value.intValue();
    }

    protected static String decimal(String value, String label) {
        if (!value.matches("[1-9][0-9]{0,18}") || new BigInteger(value).compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            bad(label + " 必须是正整数文本");
        }
        return value;
    }

    protected static void bad(String message) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    protected final String ok(JsonNode result) {
        return json.createObjectNode().put("success", true).put("code", 200).put("message", "").set("result", result).toString();
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<String> badParameter() {
        return error(400, "请求参数格式无效");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<String> rejected(ResponseStatusException e) {
        return error(e.getStatusCode().value(), e.getReason());
    }

    @ExceptionHandler(GmGamePort.CallFailure.class)
    public ResponseEntity<String> upstream(GmGamePort.CallFailure e) {
        return "INVALID_ARGUMENT".equals(e.getCode()) ? error(400, e.getMessage())
                : error(502, "游戏服务调用未完成：" + e.getCode() + " " + e.getMessage());
    }

    private ResponseEntity<String> error(int code, String message) {
        return ResponseEntity.status(code).contentType(MediaType.APPLICATION_JSON)
                .body(json.createObjectNode().put("success", false).put("code", code).put("message", message == null ? "" : message).toString());
    }
}
