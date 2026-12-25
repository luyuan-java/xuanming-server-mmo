package com.game.mail;

import com.game.api.*;
import com.game.api.proto.*;
import com.game.common.RunMode;
import com.game.common.admin.DualControlValidator;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.DomainClientDispatch;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.TipInfoMessage;
import com.game.proto.mail.*;
import com.game.table.CommonErrorTip;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.annotation.Value;

/** 内部角色签名与玩家入口各自验证，阻塞JDBC只在有界工作池执行。 */
@DubboService(group = DubboGroups.MAIL, interfaceClass = MailAdminService.class)
public final class MailProvider implements MailAdminService, AutoCloseable {
    /** 角色删除清理一批的期限，短于调用方 3 s 的超时。 */
    private static final long PURGE_BUDGET_MS = 2_500;
    private final MailStore store;
    private final ServiceCallSignatures signatures;
    private final MailNotifications notifications;
    private final ThreadPoolExecutor admin;
    private final boolean allowUnapproved;
    private final Counter unapprovedCounter;

    /** @param allowUnapproved 应急开关：后台发信可以不带双人复核记录，每次计数告警；生产开着就拒启 */
    public MailProvider(MailStore store, ServiceCallSignatures signatures, MailNotifications notifications, MeterRegistry meters,
            @Value("${game.mail.admin-allow-unapproved:false}") boolean allowUnapproved,
            @Value("${game.run-mode:prod}") String runMode) {
        DualControlValidator.assertProductionPolicy(RunMode.parse(runMode), allowUnapproved);
        this.store = store;
        this.signatures = signatures;
        this.notifications = notifications;
        this.allowUnapproved = allowUnapproved;
        this.unapprovedCounter = AdminApprovals.unapprovedCounter(meters, "mail", "send_mail");
        admin = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().name("mail-admin-", 0).daemon(true).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    static int error(Throwable failure) {
        if (failure instanceof MailStore.Reject reject)
            return reject.tip;
        if (failure instanceof IllegalArgumentException || failure instanceof SecurityException)
            return CommonErrorTip.common_error.kInvalidParameter_VALUE;
        return CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    }
    @FunctionalInterface
    private interface Work<T> {
        T run(String caller, Deadline deadline) throws Exception;
    }
    @SuppressWarnings("unchecked")
    private <T extends Message> CompletableFuture<T> invoke(String method, Message request, T prototype, Work<T> work) {
        Deadline budget = Deadline.after(3500);
        var response = new CompletableFuture<T>();
        try {
            String caller = signatures.verify(method, request);
            admin.execute(() -> {
                try {
                    response.complete(work.run(caller, budget));
                } catch (Throwable failure) {
                    var b = prototype.toBuilder();
                    var f = b.getDescriptorForType().findFieldByName("error_message");
                    b.setField(f, TipInfoMessage.newBuilder().setId(error(failure)).build());
                    response.complete((T) b.build());
                    if (failure instanceof Error err) throw err;
                }
            });
        } catch (SecurityException refused) {
            // 按鉴权错误码结束，调用方才分得清「密钥或时钟不对」与「邮件服务故障」（NodeRpcClients.isUnauthenticated）
            response.completeExceptionally(new RpcException(RpcException.AUTHORIZATION_EXCEPTION, method + " caller is not authorized"));
        } catch (Exception failure) {
            response.completeExceptionally(failure);
        }
        return response;
    }
    public CompletableFuture<SendMailResponse> sendPersonalMail(SendMailRequest r) {
        return invoke(PERSONAL_METHOD, r, SendMailResponse.getDefaultInstance(), (c, d) -> {
            checkAdminApproval(c, r, "send_personal");
            var response = store.send(c, 1, r, d);
            if (!response.getDuplicated())
                notifications.personal(r.getRecipientPlayerId(), response.getMailId());
            return response;
        });
    }
    public CompletableFuture<SendMailResponse> sendSystemMail(SendMailRequest r) {
        return invoke(SYSTEM_METHOD, r, SendMailResponse.getDefaultInstance(), (c, d) -> {
            checkAdminApproval(c, r, "send_system");
            return store.send(c, 2, r, d);
        });
    }
    public CompletableFuture<SendMailResponse> sendGuildMail(SendMailRequest r) {
        return invoke(GUILD_METHOD, r, SendMailResponse.getDefaultInstance(), (c, d) -> {
            checkAdminApproval(c, r, "send_guild");
            return store.send(c, 3, r, d);
        });
    }

    private void checkAdminApproval(String caller, SendMailRequest r, String action) {
        // 后台发信必须带双人复核记录（approval_id == request_id）；系统生产方不用带，带了就得合格，落库的留痕才可信。
        if ("admin".equals(caller) || r.hasApproval()) {
            AdminApprovals.requireForRequestId(r.getApproval(), Long.toUnsignedString(r.getRequestId()),
                    !allowUnapproved || r.hasApproval(), unapprovedCounter, "mail", action);
        }
    }

    /** 清不下去（角色还在、SQL 出错、超时、池满）一律以异常完成：回 false 会被调用方当成「有进展」一直重调。 */
    @Override
    public CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        Deadline budget = Deadline.after(PURGE_BUDGET_MS);
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return store.purgeRemovedRole(budget, playerId);
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }, admin);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(full);
        }
    }
    public CompletableFuture<ImportMailRecipientsResponse> importMailRecipients(ImportMailRecipientsRequest r) {
        return invoke(IMPORT_METHOD, r, ImportMailRecipientsResponse.getDefaultInstance(), (c, d) -> store.importRecipients(c, r, d));
    }
    public CompletableFuture<SendMailResponse> sealMailCampaign(SealMailCampaignRequest r) {
        return invoke(SEAL_METHOD, r, SendMailResponse.getDefaultInstance(), (c, d) -> store.seal(c, r, d));
    }
    static Message client(MailStore store, String method, long player, Message request, Deadline budget) throws Exception {
        return switch (method) {
            case "ListMails" -> store.list(player, (ListMailsRequest) request, budget);
            case "ReadMail" -> store.read(player, (ReadMailRequest) request, budget);
            case "DeleteMails" -> store.delete(player, ((DeleteMailsRequest) request).getMailIdsList(), false, budget);
            case "ClearReadMails" -> {
                var v = store.delete(player, List.of(), true, budget);
                yield ClearReadMailsResponse.newBuilder()
                        .addAllDeletedMailIds(v.getDeletedMailIdsList())
                        .addAllProtectedMailIds(v.getProtectedMailIdsList())
                        .build();
            }
            case "ClaimMailAttachments" -> {
                var r = (ClaimMailAttachmentsRequest) request;
                if (r.getMailIdsCount() == 0 || r.getMailIdsCount() > 100)
                    throw new IllegalArgumentException();
                var out = ClaimMailAttachmentsResponse.newBuilder();
                for (long id : new LinkedHashSet<>(r.getMailIdsList())) try {
                        out.addResults(store.claim(player, id, budget));
                    } catch (Exception failure) {
                        out.addResults(MailActionResult.newBuilder().setMailId(id).setErrorMessage(
                                TipInfoMessage.newBuilder().setId(error(failure))));
                    }
                yield out.build();
            }
            default -> throw new IllegalArgumentException();
        };
    }
    @Override
    public void close() {
        admin.shutdown();
        try {
            if (!admin.awaitTermination(10, TimeUnit.SECONDS))
                admin.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            admin.shutdownNow();
        }
    }
}
