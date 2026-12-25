package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.robot.RobotOptions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 疏散类子命令里不连服务端就能钉住的部分：运维接口给的频道表怎么读、账号与子命令。 */
class EvacuationScenarioTest {

    /** 1、2 号在 1 号图上接客（2 号的频道号大于 Long.MAX_VALUE）；3 号的同图频道在排空、镜像不算、另一张图的不算。 */
    private static final String NODES = """
            [{"node_id":1,"evacuating":false,"evacuating_since":null,"stale_mark":false,"channels":[
               {"scene_id":"11","scene_config_id":1,"kind":"CHANNEL_KIND_WORLD","state":"ACTIVE"}]},
             {"node_id":2,"evacuating":false,"evacuating_since":null,"stale_mark":false,"channels":[
               {"scene_id":"21","scene_config_id":2,"kind":"CHANNEL_KIND_WORLD","state":"ACTIVE"},
               {"scene_id":"9223372036854775809","scene_config_id":1,"kind":"CHANNEL_KIND_UNSPECIFIED","state":"ACTIVE"}]},
             {"node_id":3,"evacuating":false,"evacuating_since":null,"stale_mark":false,"channels":[
               {"scene_id":"31","scene_config_id":1,"kind":"CHANNEL_KIND_WORLD","state":"DRAINING"},
               {"scene_id":"32","scene_config_id":1,"kind":"CHANNEL_KIND_MIRROR","state":"ACTIVE"}]}]""";

    private static JsonNode json(String text) throws Exception {
        return new ObjectMapper().readTree(text);
    }

    @Test
    void 接客的节点_只认这张图上在役的主世界频道_节点号从大到小() throws Exception {
        JsonNode nodes = json(NODES);
        assertThat(EvacuationScenario.hosts(nodes, 1)).containsExactly(2, 1);
        assertThat(EvacuationScenario.hosts(nodes, 2)).containsExactly(2);
        assertThat(EvacuationScenario.hosts(nodes, 9)).isEmpty();
        assertThat(EvacuationScenario.worldChannel(EvacuationScenario.node(nodes, 2), 1)).as("无符号").isEqualTo(0x8000_0000_0000_0001L);
        assertThat(EvacuationScenario.worldChannel(EvacuationScenario.node(nodes, 9), 1)).as("没有这个节点").isZero();
    }

    @Test
    void 按场景号认节点_排空中的也认得() throws Exception {
        JsonNode nodes = json(NODES);
        assertThat(EvacuationScenario.nodeOf(nodes, 0x8000_0000_0000_0001L)).isEqualTo(2);
        assertThat(EvacuationScenario.nodeOf(nodes, 31)).isEqualTo(3);
        assertThat(EvacuationScenario.nodeOf(nodes, 77)).isZero();
    }

    @Test
    void 有人在疏散_自报的_带标记的_旧实例留下标记的都算() throws Exception {
        assertThat(EvacuationScenario.evacuating(json(NODES))).isEmpty();
        assertThat(EvacuationScenario.evacuating(json("""
                [{"node_id":1,"evacuating":true,"evacuating_since":null,"stale_mark":false},
                 {"node_id":2,"evacuating":false,"evacuating_since":1800000000,"stale_mark":false},
                 {"node_id":3,"evacuating":false,"evacuating_since":null,"stale_mark":true},
                 {"node_id":4,"evacuating":false,"evacuating_since":null,"stale_mark":false}]"""))).containsExactly(1, 2, 3);
    }

    @Test
    void 账号带ev标签_四个子命令都认得() throws Exception {
        assertThat(EvacuationScenario.accountName("robot_java_", "x1", 4)).isEqualTo("robot_java_evx1_4");
        for (String name : List.of("evacuate", "evacuate-nowhere", "evacuate-shutdown", "node-loss")) {
            RobotOptions options = RobotOptions.parse(List.of(name, "--run-tag", "x1"), Map.of(RobotOptions.PASSWORD_ENV, "p"), 1L);
            assertThat(options.scenario().name()).isEqualTo(name.toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
        }
    }
}
