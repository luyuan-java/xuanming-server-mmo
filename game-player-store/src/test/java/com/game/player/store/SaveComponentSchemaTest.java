package com.game.player.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.MailOutboxEntryState;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;

/** 邮件出箱条目未知字段往返（持久 schema 台账 {@link PlayerStateSchemaLedgerTest} 新增消息时引用的证据）。 */
class SaveComponentSchemaTest {

    @Test
    void MailOutboxEntryState保留未知字段() throws Exception {
        UnknownFieldSet future = UnknownFieldSet.newBuilder()
                .addField(999, UnknownFieldSet.Field.newBuilder().addVarint(77L).build())
                .build();
        MailOutboxEntryState original = MailOutboxEntryState.newBuilder()
                .setRequestId(42L)
                .setUnknownFields(future)
                .build();
        MailOutboxEntryState roundTripped = MailOutboxEntryState.parseFrom(original.toByteArray()).toBuilder().build();
        assertThat(roundTripped.getUnknownFields().hasField(999)).isTrue();
    }
}
