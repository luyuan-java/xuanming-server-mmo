package com.game.scene.player;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.PlayerAppearanceInfo;
import com.game.proto.ShowcaseCosmeticEntry;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;

class NewerVersionFieldsTest {

    private static UnknownFieldSet field(int number) {
        return UnknownFieldSet.newBuilder().addField(number, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
    }

    @Test
    void 不认识的号算新版本_嵌套里的也算_落在reserved段的退役号不算() {
        ShowcaseCosmeticEntry known = ShowcaseCosmeticEntry.newBuilder().setConfigId(1).build();
        assertThat(NewerVersionFields.carriedBy(known)).isFalse();
        // 4、13、14 是这条消息退役的号：旧数据里还带着它们，不是更新版本写的
        assertThat(NewerVersionFields.carriedBy(known.toBuilder().setUnknownFields(field(13)).build())).isFalse();

        ShowcaseCosmeticEntry newer = known.toBuilder().setUnknownFields(field(900)).build();
        assertThat(NewerVersionFields.carriedBy(newer)).isTrue();
        assertThat(NewerVersionFields.carriedBy(PlayerAppearanceInfo.newBuilder().addShowcaseCosmetics(known).build())).isFalse();
        assertThat(NewerVersionFields.carriedBy(PlayerAppearanceInfo.newBuilder().addShowcaseCosmetics(newer).build())).isTrue();
    }
}
