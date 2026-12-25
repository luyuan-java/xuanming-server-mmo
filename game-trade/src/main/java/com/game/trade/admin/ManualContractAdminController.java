package com.game.trade.admin;

import com.game.common.RunMode;
import com.game.common.admin.DualControlValidator;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.proto.common.base.ServiceCallAuth;
import com.game.proto.trade.ListManualContractsRequest;
import com.game.proto.trade.ListManualContractsResponse;
import com.game.proto.trade.ManualContractMode;
import com.game.proto.trade.ResolveManualContractRequest;
import com.game.proto.trade.ResolveManualContractResponse;
import com.game.trade.commerce.CommerceStore;
import com.game.trade.commerce.ManualContractService;
import com.google.protobuf.InvalidProtocolBufferException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 交易转人工合同管理端口（对齐 Go {@code TradeAdmin.ListManualContracts} / {@code ResolveManualContract}）：
 * <ul>
 *   <li>缺省关闭（{@code game.trade.manual-resolution.enabled=false}）；启用时须同时配置环境名与独立密钥（≥32 字节），缺一样就保持关闭；</li>
 *   <li>专用调用方 {@code ops-commerce} 的 HMAC-SHA256 鉴权（{@link ServiceCallAuth}）与时间窗口校验（±300s），与普通运维令牌隔离；</li>
 *   <li>{@code EXECUTE} 要求携带双人复核批准记录，规则同其他管理面（{@link DualControlValidator}）。只有本机能用 {@code allow-unapproved} 放开，
 *       用一次记一次告警计数；生产模式开着它拒绝启动。</li>
 * </ul>
 */
@RestController
public class ManualContractAdminController {

    public static final String LIST_PATH = "/admin/trade/manual/list";
    public static final String RESOLVE_PATH = "/admin/trade/manual/resolve";
    public static final String ALLOWED_CALLER = "ops-commerce";
    public static final String SECRET_ENV = "GAME_TRADE_MANUAL_SECRET";
    static final int MIN_SECRET_BYTES = 32;
    static final long AUTH_SKEW_SECONDS = 300L;
    /** 环境名的字符集：进审计行不会被读成别的字段。 */
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private static final MediaType PROTOBUF = MediaType.parseMediaType(SeedListingController.CONTENT_TYPE);
    private static final MediaType TEXT = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
    private static final Logger log = LoggerFactory.getLogger(ManualContractAdminController.class);
    private static final Logger audit = LoggerFactory.getLogger(TradeAdminAuthFilter.AUDIT_LOGGER);

    private final ManualContractService service;
    private final boolean enabled;
    private final byte[] secret;
    private final boolean allowUnapproved;
    private final Counter unapproved;
    private final java.util.function.LongSupplier clockMs;

    @Autowired
    public ManualContractAdminController(
            ObjectProvider<ManualContractService> service, MeterRegistry meters,
            @Value("${game.trade.manual-resolution.enabled:false}") boolean enabled,
            @Value("${game.trade.manual-resolution.environment:}") String environment,
            @Value("${game.trade.manual-resolution.allow-unapproved:false}") boolean allowUnapproved,
            @Value("${game.run-mode:prod}") String runMode) {
        this(service.getIfAvailable(), enabled, environment, System.getenv(SECRET_ENV), allowUnapproved, RunMode.parse(runMode), meters,
                System::currentTimeMillis);
    }

    public ManualContractAdminController(ManualContractService service, boolean enabled, String environment,
            String secretValue, boolean allowUnapproved, RunMode runMode, MeterRegistry meters, java.util.function.LongSupplier clockMs) {
        DualControlValidator.assertProductionPolicy(runMode, allowUnapproved);
        this.service = service;
        byte[] rawSecret = secretValue == null ? new byte[0] : secretValue.getBytes(StandardCharsets.UTF_8);
        boolean envValid = environment != null && ENVIRONMENT.matcher(environment).matches();
        if (enabled && (rawSecret.length < MIN_SECRET_BYTES || !envValid || service == null)) {
            log.error("trade manual resolution stays closed: it needs {} of at least {} bytes, a valid environment name and the commerce engine",
                    SECRET_ENV, MIN_SECRET_BYTES);
            this.enabled = false;
            this.secret = new byte[0];
        } else {
            this.enabled = enabled;
            this.secret = rawSecret;
        }
        this.allowUnapproved = allowUnapproved;
        this.unapproved = AdminApprovals.unapprovedCounter(meters, "trade", "resolve_manual_contract");
        this.clockMs = clockMs;
    }

    @PostMapping(LIST_PATH)
    public ResponseEntity<byte[]> listManual(HttpServletRequest request) throws IOException {
        TradeAdminAuthFilter.authenticatedOperator(request);
        if (!enabled) {
            return text(HttpStatus.FORBIDDEN, "交易人工处置入口未开启");
        }
        byte[] body = readBody(request);
        if (body == null) {
            return text(HttpStatus.BAD_REQUEST, "请求体过大");
        }
        ListManualContractsRequest in;
        try {
            in = ListManualContractsRequest.parseFrom(body);
        } catch (InvalidProtocolBufferException bad) {
            return text(HttpStatus.BAD_REQUEST, "请求体不是 ListManualContractsRequest");
        }
        if (!verifyServiceAuth(in.getAuth(), "trade.TradeAdmin/ListManualContracts",
                in.toBuilder().clearAuth().build())) {
            return text(HttpStatus.FORBIDDEN, "ops-commerce 专用鉴权未通过");
        }
        ListManualContractsResponse out = service.listManual(in);
        return ResponseEntity.ok().contentType(PROTOBUF).body(out.toByteArray());
    }

    @PostMapping(RESOLVE_PATH)
    public ResponseEntity<byte[]> resolveManual(HttpServletRequest request) throws IOException {
        TradeAdminAuthFilter.authenticatedOperator(request);
        if (!enabled) {
            return text(HttpStatus.FORBIDDEN, "交易人工处置入口未开启");
        }
        byte[] body = readBody(request);
        if (body == null) {
            return text(HttpStatus.BAD_REQUEST, "请求体过大");
        }
        ResolveManualContractRequest in;
        try {
            in = ResolveManualContractRequest.parseFrom(body);
        } catch (InvalidProtocolBufferException bad) {
            return text(HttpStatus.BAD_REQUEST, "请求体不是 ResolveManualContractRequest");
        }
        if (!verifyServiceAuth(in.getAuth(), "trade.TradeAdmin/ResolveManualContract",
                in.toBuilder().clearAuth().build())) {
            return text(HttpStatus.FORBIDDEN, "ops-commerce 专用鉴权未通过");
        }
        String refusal = admitApproval(in);
        ResolveManualContractResponse out;
        try {
            out = refusal.isEmpty() ? service.resolve(in, Deadline.after(10_000)) : service.refused(in, refusal);
        } catch (CommerceStore.CommitOutcomeUnknownException unknown) {
            return text(HttpStatus.SERVICE_UNAVAILABLE, "commit outcome unknown: retry with the same approval_id"
                    + " (it returns the recorded result if the change was applied), or run show first");
        }
        if (!out.getAuditLine().isEmpty()) {
            audit.info("{}", out.getAuditLine());
        }
        return ResponseEntity.ok().contentType(PROTOBUF).body(out.toByteArray());
    }

    /** 核对双人复核批准记录，回非空串就是带内拒绝的原因。带了就必须合格，DRY_RUN 也一样：它用来查同一个批准号是不是已经执行过。 */
    private String admitApproval(ResolveManualContractRequest in) {
        if (!in.hasApproval()) {
            if (in.getMode() != ManualContractMode.MANUAL_CONTRACT_MODE_EXECUTE) {
                return "";
            }
            if (!allowUnapproved) {
                return "dual_control_approval_required";
            }
        }
        try {
            AdminApprovals.requireForOperator(in.getApproval(), in.getOperator(), in.hasApproval(), unapproved, "trade", "resolve_manual_contract");
            return "";
        } catch (SecurityException invalid) {
            return "dual_control_approval_invalid: " + invalid.getMessage();
        }
    }

    boolean verifyServiceAuth(ServiceCallAuth auth, String fullMethod, com.google.protobuf.Message payloadWithoutAuth) {
        if (auth == null || !ALLOWED_CALLER.equals(auth.getCaller())) {
            return false;
        }
        long nowMs = clockMs.getAsLong();
        if (Math.abs(nowMs - auth.getTimestampMs()) > AUTH_SKEW_SECONDS * 1000L) {
            return false;
        }
        String expectedHex = signHex(secret, fullMethod, auth.getCaller(), auth.getTimestampMs(), payloadWithoutAuth);
        return MessageDigest.isEqual(
                expectedHex.getBytes(StandardCharsets.UTF_8),
                auth.getSignatureHex().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    /** 按 {@code service_call_auth.proto} 规范串生成 HMAC-SHA256 小写十六进制签名。 */
    public static String signHex(byte[] secret, String fullMethod, String caller, long timestampMs,
            com.google.protobuf.Message payloadWithoutAuth) {
        try {
            byte[] det = deterministicBytes(payloadWithoutAuth);
            String payloadSha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(det));
            String canonical = "v1\n" + fullMethod + "\n" + caller + "\n"
                    + Long.toUnsignedString(timestampMs) + "\n" + payloadSha;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] deterministicBytes(com.google.protobuf.Message msg) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        com.google.protobuf.CodedOutputStream coded = com.google.protobuf.CodedOutputStream.newInstance(out);
        coded.useDeterministicSerialization();
        msg.writeTo(coded);
        coded.flush();
        return out.toByteArray();
    }

    private static byte[] readBody(HttpServletRequest request) throws IOException {
        try (InputStream in = request.getInputStream()) {
            byte[] body = in.readNBytes(SeedListingController.MAX_BODY_BYTES + 1);
            return body.length > SeedListingController.MAX_BODY_BYTES ? null : body;
        }
    }

    private static ResponseEntity<byte[]> text(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(TEXT).body(message.getBytes(StandardCharsets.UTF_8));
    }
}
