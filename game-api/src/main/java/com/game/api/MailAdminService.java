package com.game.api;

import com.game.proto.mail.*;
import java.util.concurrent.CompletableFuture;

/** 内部发件，group mail；角色固定admin1/guild2/rank3/trade4/battle5。业务ID及载荷稳定重投。 */
public interface MailAdminService {
    String PERSONAL_METHOD="/mailpb.MailAdmin/SendPersonalMail";
    String SYSTEM_METHOD="/mailpb.MailAdmin/SendSystemMail";
    String GUILD_METHOD="/mailpb.MailAdmin/SendGuildMail";
    String IMPORT_METHOD="/mailpb.MailAdmin/ImportMailRecipients";
    String SEAL_METHOD="/mailpb.MailAdmin/SealMailCampaign";
    CompletableFuture<SendMailResponse> sendPersonalMail(SendMailRequest request);
    CompletableFuture<SendMailResponse> sendSystemMail(SendMailRequest request);
    CompletableFuture<SendMailResponse> sendGuildMail(SendMailRequest request);
    CompletableFuture<ImportMailRecipientsResponse> importMailRecipients(ImportMailRecipientsRequest request);
    CompletableFuture<SendMailResponse> sealMailCampaign(SealMailCampaignRequest request);

    /**
     * 账号注销删角后的邮件收尾清理（幂等），调用方 game-login 的注销执行器。一次调用清一批、一批一个事务，每批先锁邮箱行：他的个人邮件、邮件状态、
     * 资产序号、已封存名单里的他，邮箱行最后删；还在导入的名单里他那一行不删（删了整份名单封不上），终态资产指令是审计、按保留期清。
     *
     * @return {@code true} 已经没有剩；{@code false} 这一批提交了、还有剩，调用方接着调。清不下去以异常完成，调用方下一轮再来
     */
    default CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("mail role purge is not implemented by this provider"));
    }
}
