package com.game.data.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.data.txlog.TransactionLogRow;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 审计兜底日志 {@code game.audit.fallback} 的行解析（格式见 game-scene 的 {@code AuditFallbackLog.transaction}：键值对、{@code extra=} 在行尾、
 * 取到行末）。两种行都认，同一份文件里可以混着：
 *
 * <ul>
 *   <li>文本行：日志前缀（时间、级别、线程、logger 名）不管长什么样，只认 {@code "transaction result="} 起的那一段；</li>
 *   <li>容器里的 JSON 行（{@code GAME_LOG_FORMAT=logstash}，行首可以有 compose 加的前缀）：logger 必须是 {@value #LOGGER}，
 *       取反转义后的 {@code message} 按同一条正则解析。</li>
 * </ul>
 *
 * <p>快照行（{@code "snapshot result="}）只有元数据、没有玩法数据本体，<b>不能回灌</b>（有意如此，data-ops-spec §2.4），单独计数。
 */
public final class FallbackLines {

    /** 一行的解析结果。 */
    public sealed interface Parsed permits Transaction, Snapshot, Other, Malformed {
    }

    /**
     * 一条资产流水（{@code row.txId()} 为 0 = 生产方没发出号：未核对 / 发不出号 / 队列满，回灌时要发新号）。
     *
     * @param identity JSON 行自己的身份（Pod、时刻、线程、正文的 SHA-256）：同一条日志从 {@code kubectl logs} 与 Loki 各导出一遍也是同一个；
     *                 文本行没有 Pod 名，为 null
     */
    public record Transaction(String result, TransactionLogRow row, String identity) implements Parsed {
    }

    /** 快照兜底行（不回灌）。 */
    public record Snapshot() implements Parsed {
    }

    /** 不是兜底记录的行（日志里的其他内容、空行）。 */
    public record Other() implements Parsed {
    }

    /** 像兜底流水行、但解析不了。 */
    public record Malformed(String why) implements Parsed {
    }

    static final String LOGGER = "game.audit.fallback";
    static final String TRANSACTION_MARK = "transaction result=";
    static final String SNAPSHOT_MARK = "snapshot result=";
    /** Boot 的 logstash 格式每行都以它开头。 */
    private static final String JSON_START = "{\"@timestamp\":";

    private static final Pattern TRANSACTION = Pattern.compile("transaction result=(\\S+) tx_id=(\\d+) time_ms=(-?\\d+) "
            + "reason=(-?\\d+) kind=(-?\\d+) from=(\\d+) to=(\\d+) currency_type=(-?\\d+) delta=(-?\\d+) before=(\\d+) "
            + "after=(\\d+) item_uuid=(\\d+) item_config_id=(\\d+) item_quantity=(\\d+) correlation_id=(\\d+) zone=(\\d+) "
            + "extra=(.*)", Pattern.DOTALL);
    private static final ObjectMapper JSON = new ObjectMapper();

    private FallbackLines() {
    }

    public static Parsed parse(String rawLine) {
        String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        if (!line.contains(TRANSACTION_MARK) && !line.contains(SNAPSHOT_MARK)) {
            return new Other();
        }
        int json = line.indexOf(JSON_START);
        return json < 0 ? parseMessage(line, null) : parseJson(line.substring(json));
    }

    private static Parsed parseJson(String json) {
        JsonNode line;
        try {
            line = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return new Malformed("incomplete JSON log line");
        }
        if (!LOGGER.equals(line.path("logger_name").asText())) {
            return new Other();
        }
        String message = line.path("message").asText();
        return parseMessage(message, FallbackReplayer.sha256(String.join("\n", line.path("pod").asText(), line.path("@timestamp").asText(),
                line.path("thread_name").asText(), message).getBytes(StandardCharsets.UTF_8)));
    }

    private static Parsed parseMessage(String message, String identity) {
        int at = message.indexOf(TRANSACTION_MARK);
        if (at < 0) {
            return message.contains(SNAPSHOT_MARK) ? new Snapshot() : new Other();
        }
        Matcher m = TRANSACTION.matcher(message.substring(at));
        if (!m.matches()) {
            return new Malformed("missing or malformed fields");
        }
        try {
            int kind = (int) Long.parseLong(m.group(5));
            if (kind == 0) {
                return new Malformed("kind is 0 (unspecified), the consumer would skip it too");
            }
            TransactionLogRow row = new TransactionLogRow(
                    Long.parseUnsignedLong(m.group(2)),
                    Long.parseLong(m.group(3)),
                    (int) Long.parseLong(m.group(4)),
                    kind,
                    Long.parseUnsignedLong(m.group(6)),
                    Long.parseUnsignedLong(m.group(7)),
                    (int) Long.parseLong(m.group(8)),
                    Long.parseLong(m.group(9)),
                    Long.parseUnsignedLong(m.group(10)),
                    Long.parseUnsignedLong(m.group(11)),
                    Long.parseUnsignedLong(m.group(12)),
                    Integer.parseUnsignedInt(m.group(13)),
                    Integer.parseUnsignedInt(m.group(14)),
                    Long.parseUnsignedLong(m.group(15)),
                    m.group(17),
                    Integer.parseUnsignedInt(m.group(16)));
            return new Transaction(m.group(1), row, identity);
        } catch (NumberFormatException e) {
            return new Malformed("number out of range: " + e.getMessage());
        }
    }
}
