package com.game.data.admin;

import com.game.data.ops.OpsIds;
import com.game.data.tools.FallbackReplayer;
import com.game.pbmysql.PbMysql;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 审计兜底日志回灌（data-ops-spec §2.4）：请求体就是日志原文，把 game-scene 写进 {@code game.audit.fallback} 的资产流水行补进
 * {@code transaction_log}，别的行不管。核心见 {@link FallbackReplayer}：重复提交同样的内容不会重复入库。
 *
 * <p>写库的账号和流水号都是本服务自己的，运维手里不需要库账号。日志怎么从 Loki 导出、怎么分批送进来，见
 * docs/ops/release-and-deploy.md「审计兜底日志回灌」。
 */
@RestController
public final class AuditReplayAdminController {
    public static final String PATH = "/admin/audit/replay";
    /** 一次请求的上限；本机的文本日志按 10 MB 轮转，一个文件放得下。 */
    static final int MAX_BYTES = 16 << 20;

    private final DataSource dataSource;
    private final PbMysql opsTables;
    private final FallbackReplayer.Ids ids;

    @Autowired
    public AuditReplayAdminController(DataSource dataSource, @Qualifier("opsTables") PbMysql opsTables, OpsIds ids) {
        this(dataSource, opsTables, ids::tryNext);
    }

    AuditReplayAdminController(DataSource dataSource, PbMysql opsTables, FallbackReplayer.Ids ids) {
        this.dataSource = dataSource;
        this.opsTables = opsTables;
        this.ids = ids;
    }

    /**
     * 只收 text/plain：表单类型的请求体会在取参数时被容器读走，那样会回「0 行」而不是报错。
     *
     * @param dryRun 只解析、报告计数，不连库
     * @return {@code aborted} 为真 = 中途发不出新流水号，之前的行已经入库，同样的内容再提交一次就接着做
     */
    @PostMapping(path = PATH, consumes = MediaType.TEXT_PLAIN_VALUE)
    public FallbackReplayer.Stats replay(@RequestParam(name = "dry_run", defaultValue = "false") boolean dryRun,
                                         HttpServletRequest request) throws IOException, SQLException {
        AdminAuthFilter.authenticatedOperator(request);
        byte[] content = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (content.length > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "at most " + MAX_BYTES + " bytes of log per request");
        }
        if (dryRun) {
            return FallbackReplayer.parseOnly(content);
        }
        try (Connection connection = dataSource.getConnection()) {
            return new FallbackReplayer(connection, opsTables, ids, System::currentTimeMillis).replay(content);
        }
    }
}
