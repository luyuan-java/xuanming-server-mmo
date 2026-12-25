package com.game.data.admin;

import com.game.data.ops.OpsRequests;
import com.game.data.recall.RecallService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维：批量回收（data-ops-spec §5；对应 108 BatchRecallItems）。预览（缺省）同步回 200；执行是作业，受理后回 202 {@code {jobId}}，
 * 进度与结果经 {@link OpsJobAdminController} 查。鉴权见 {@link AdminAuthFilter}。
 */
@RestController
public class RecallAdminController {

    public static final String PATH = RecallService.PATH;

    private final RecallService recalls;

    public RecallAdminController(RecallService recalls) {
        this.recalls = recalls;
    }

    @PostMapping(PATH)
    public ResponseEntity<Map<String, Object>> recall(@RequestBody(required = false) RecallService.Body body,
                                                      @RequestHeader(name = OpsRequests.IDEMPOTENCY_HEADER,
                                                              required = false) String key,
                                                      HttpServletRequest request) {
        String operator = AdminAuthFilter.operator(request.getHeader(AdminAuthFilter.OPERATOR_HEADER));
        if (body != null) {
            DualControl.requireUnlessPreview("recall", body.preview(), body.approval(), operator, key);
        }
        Map<String, Object> out = recalls.handle(body, operator, key);
        boolean dryRun = Boolean.TRUE.equals(out.get("dryRun"));
        return ResponseEntity.status(dryRun ? HttpStatus.OK : HttpStatus.ACCEPTED).body(out);
    }
}
