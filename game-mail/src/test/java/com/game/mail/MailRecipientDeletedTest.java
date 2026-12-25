package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.mail.SendMailRequest;
import com.game.table.MailErrorTip;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 个人邮件投给已删除的角色回 kMailRecipientDeleted(17011)，整笔回滚；角色在不在只由发信事务里锁住的角色行说了算。 */
class MailRecipientDeletedTest {

    @Test
    void 已删角色拒收且一行不留_角色在就照常收() throws Exception {
        var request = SendMailRequest.newBuilder()
                .setSenderKind(MailStore.sender("rank"))
                .setRequestId(9001L)
                .setRecipientPlayerId(42L)
                .setTitle("赛季结算奖励")
                .setBody("恭喜上榜")
                .build();
        try (var db = new MailH2()) {
            assertThatThrownBy(() -> db.store.send("rank", 1, request, MailH2.budget()))
                    .isInstanceOf(MailStore.Reject.class)
                    .extracting(MailProvider::error)
                    .isEqualTo(MailErrorTip.mail_error.kMailRecipientDeleted_VALUE);
            for (String table : List.of("mail_box", "mail_message", "mail_state", "mail_request_receipt")) {
                assertThat(db.count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
            }

            db.update("INSERT INTO player VALUES(?)", 42L);
            assertThat(db.store.send("rank", 1, request, MailH2.budget()).getDuplicated()).as("上次没留下判重收据").isFalse();
        }
    }
}
