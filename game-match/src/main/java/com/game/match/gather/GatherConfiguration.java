package com.game.match.gather;

import com.game.api.SceneBattleService;
import com.game.api.proto.BattleNodeInfo;
import com.game.discovery.NodeDirectory;
import com.game.discovery.location.SceneAssetLocator;
import com.game.match.port.NodeCalls;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 开局两处对外读写的装配：battle 目录里查一个节点，以及到玩家所在的 scene 备战 / 取消。开局本身在 {@code global.GlobalMatchService}。 */
@Configuration(proxyBeanMethods = false)
public class GatherConfiguration {

    @Bean
    public BattleNodes battleNodes(NodeDirectory<BattleNodeInfo> battleNodeDirectory) {
        return new RedisBattleNodes(battleNodeDirectory);
    }

    @Bean
    public ScenePreparer scenePreparer(SceneAssetLocator sceneLocator, NodeCalls<SceneBattleService> sceneBattleCalls) {
        return new ScenePreparer(sceneLocator, sceneBattleCalls);
    }
}
