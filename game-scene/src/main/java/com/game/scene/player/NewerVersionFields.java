package com.game.scene.player;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Map;

/**
 * 整棵消息树里有没有本版本不认识的字段（更新版本写的）。给读进来、执行完就丢的命令载荷用（收件箱载荷、资产通道请求）：
 * 照常执行会丢掉新字段的含义，还会记成已生效，所以见到就按版本错位处理。{@code bytes} 字段不往里解——命令里原样携带的持久对象
 * 放在 {@code bytes} 里，它们的未知字段是要带走的数据，不是命令的新含义（同基线 TreeCarriesNewerVersionFields）。
 */
public final class NewerVersionFields {

    private NewerVersionFields() {
    }

    public static boolean carriedBy(Message message) {
        for (int number : message.getUnknownFields().asMap().keySet()) {
            // 号落在 reserved 段里的是已退役字段的残留，不代表更新版本的语义
            if (!message.getDescriptorForType().isReservedNumber(number)) {
                return true;
            }
        }
        for (Map.Entry<FieldDescriptor, Object> field : message.getAllFields().entrySet()) {
            if (field.getKey().getJavaType() != FieldDescriptor.JavaType.MESSAGE) {
                continue;
            }
            List<?> children = field.getKey().isRepeated() ? (List<?>) field.getValue() : List.of(field.getValue());
            for (Object child : children) {
                if (carriedBy((Message) child)) {
                    return true;
                }
            }
        }
        return false;
    }
}
