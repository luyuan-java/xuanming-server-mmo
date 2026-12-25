package com.game.mall;

import com.game.discovery.serviceauth.AdminApprovals;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

/**
 * 商城管理入口。调用方只有后台（game-gm-admin）：HMAC 主体是管理调用方，写命令另带双人复核批准记录
 * （主仓 docs/design/admin-identity-and-dual-control.md §5.5）。批准记录缺省必须合格；只有本机开发显式放开
 * （{@code game.mall.admin-allow-unapproved}，生产模式下打开就拒启）才接受不带记录的写命令，每次都打 ERROR 并计数。
 * 带了记录就必须合格，放开时也一样。
 */
@RestController
public final class CatalogAdminController {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogAdminController.class);
    private final CatalogAdminStore store;
    private final MallOrderStore orders;
    private final ManualAdminStore manual;
    private final boolean allowUnapproved;
    private final Counter unapproved;
    public CatalogAdminController(CatalogAdminStore store, MallOrderStore orders, ManualAdminStore manual,
                                  MallProperties properties, MeterRegistry meters) {
        this.store = store;
        this.orders = orders;
        this.manual = manual;
        this.allowUnapproved = properties.adminAllowUnapproved();
        this.unapproved = AdminApprovals.unapprovedCounter(meters, "mall", "admin_command");
        if (allowUnapproved) {
            LOG.error("game.mall.admin-allow-unapproved is on: mall admin write commands without a dual-control approval record are accepted; keep it off outside local development");
        }
    }

    @PostMapping("/internal/admin/manual/list")
    public ManualAdminApi.Summary listManual(HttpServletRequest request, @RequestBody ManualAdminApi.ListQuery input) {
        actor(request);
        return manual.list(input);
    }

    @PostMapping("/internal/admin/manual/orders/resolve")
    public ManualAdminApi.Resolution resolveOrder(HttpServletRequest request, @RequestBody ManualAdminApi.ResolveOrder input) {
        return manual.resolveOrder(approved(request, input), input);
    }

    @PostMapping("/internal/admin/manual/refunds/resolve")
    public ManualAdminApi.Resolution resolveRefund(HttpServletRequest request, @RequestBody ManualAdminApi.ResolveRefund input) {
        return manual.resolveRefund(approved(request, input), input);
    }

    @PostMapping("/internal/admin/manual/consignments/resolve")
    public ManualAdminApi.Resolution resolveConsignment(HttpServletRequest request, @RequestBody ManualAdminApi.ResolveConsignment input) {
        return manual.resolveConsignment(approved(request, input), input);
    }

    @PostMapping("/internal/admin/manual/incomes/dispute")
    public ManualAdminApi.Resolution resolveIncomeDispute(HttpServletRequest request, @RequestBody ManualAdminApi.ResolveIncomeDispute input) {
        return manual.resolveIncomeDispute(approved(request, input), input);
    }

    @PostMapping("/internal/admin/order-view")
    public MallApi.Order orderView(HttpServletRequest request, @Valid @RequestBody MallApi.OrderQuery input) {
        actor(request);
        return orders.paymentOrderView(input.orderId());
    }

    @PostMapping("/internal/admin/skus/list")
    public CatalogAdminApi.Skus list(HttpServletRequest request, @RequestBody DeliveryApi.SkuPage input) {
        actor(request);
        return store.list(input);
    }
    @PostMapping("/internal/admin/skus/create")
    public CatalogAdminApi.Sku create(HttpServletRequest request, @RequestBody CatalogAdminApi.Create input) {
        return store.create(approved(request, input), input);
    }
    @PostMapping("/internal/admin/skus/update")
    public CatalogAdminApi.Sku update(HttpServletRequest request, @RequestBody CatalogAdminApi.Update input) {
        return store.update(approved(request, input), input);
    }
    @PostMapping("/internal/admin/skus/stock")
    public CatalogAdminApi.Sku stock(HttpServletRequest request, @RequestBody CatalogAdminApi.AdjustStock input) {
        return store.adjustStock(approved(request, input), input);
    }
    /** 写命令的准入：先认调用方，再核批准记录。拒绝发生在任何读写之前；返回 HMAC 主体（幂等表的 actor）。 */
    private String approved(HttpServletRequest request, AdminApproval.Command input) {
        String actor = actor(request);
        if (input == null) { throw new MallException(400, "admin command body is missing"); }
        if (input.approval() == null && allowUnapproved) {
            unapproved.increment();
            LOG.error("mall admin write command accepted without a dual-control approval record: route={} requestId={} (game.mall.admin-allow-unapproved is on)",
                request.getRequestURI(), input.requestId());
            return actor;
        }
        AdminApproval.require(input);
        return actor;
    }
    private static String actor(HttpServletRequest request) {
        if (!"admin".equals(request.getAttribute(MallAuthentication.ROLE))) {
            throw new MallException(401, "管理调用方认证失败");
        }
        return (String) request.getAttribute(MallAuthentication.SUBJECT);
    }
}
