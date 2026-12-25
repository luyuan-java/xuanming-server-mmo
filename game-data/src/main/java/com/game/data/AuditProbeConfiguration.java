package com.game.data;

import com.game.audit.AuditProperties;
import com.game.audit.AuditTopics;
import com.game.audit.lag.ConsumerGroupProbe;
import com.game.audit.lag.GroupOffsetSnapshot.Target;
import com.game.audit.lag.KafkaGroupOffsetReader;
import com.game.common.KafkaNames;
import com.game.data.consume.AuditProbeProperties;
import com.game.data.recall.IngestCompleteness;
import com.game.player.store.PlayerMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 与消费循环共用实际组名及 topic 代次；懒建只读 Admin，Spring 装配和 HTTP 读取均不连 broker。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuditProbeProperties.class)
public class AuditProbeConfiguration {
    @Bean
    public ConsumerGroupProbe auditGroupProbe(DataNode data, AuditProperties audit, KafkaNames names,
                                           AuditProbeProperties properties, Clock clock, MeterRegistry meters) {
        int generation = audit.topicGeneration();
        List<Target> targets = List.of(transactionLog(data, audit, names),
                new Target("player_snapshot", new AuditTopics(names).playerSnapshot(generation).name(), generation,
                        data.playerSnapshotGroup(), AuditTopics.PLAYER_SNAPSHOT_PARTITIONS));
        return new ConsumerGroupProbe("data-audit-group-probe", targets,
                new ConsumerGroupProbe.Timing(properties.interval(), properties.timeout(), properties.staleAfter()),
                KafkaGroupOffsetReader.supplier(audit.bootstrapServers(), names.dataAuditProbeClientId(), properties.timeout()), clock, meters);
    }

    /** 落库完整性闸（批量回收执行前、回档查付给别人的钱之前）：每次现查流水消费组，不用探针的缓存。 */
    @Bean
    public IngestCompleteness ingestCompleteness(PlayerMapper outbox, DataNode data, AuditProperties audit, KafkaNames names,
                                                 AuditProbeProperties properties, DataProperties props, Clock clock) {
        return new IngestCompleteness(outbox,
                KafkaGroupOffsetReader.supplier(audit.bootstrapServers(), names.dataAuditProbeClientId() + "-ingest", properties.timeout()),
                transactionLog(data, audit, names), properties.timeout(), props.recall().ingestSlack(), clock);
    }

    private static Target transactionLog(DataNode data, AuditProperties audit, KafkaNames names) {
        int generation = audit.topicGeneration();
        return new Target("transaction_log", new AuditTopics(names).transactionLog(generation).name(), generation,
                data.transactionLogGroup(), AuditTopics.TRANSACTION_LOG_PARTITIONS);
    }
}
