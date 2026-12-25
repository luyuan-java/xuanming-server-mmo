package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 纯协议预检：默认Surefire会发现本类；不声称完成真实维护进程join或SQL授权。 */
class MaintenancePublicationContractTest {
    private static com.google.protobuf.ByteString bytes(int n,int value){byte[] bytes=new byte[n];java.util.Arrays.fill(bytes,(byte)value);return com.google.protobuf.ByteString.copyFrom(bytes);}
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.SourcePin pin(){return com.game.player.store.state.SqlWriterMaintenanceReceipt.SourcePin.newBuilder().setAbsolutePath(java.nio.file.Path.of("maintenance-report.pb").toAbsolutePath().toString()).setSha256(bytes(32,7)).build();}
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure tool(){return com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure.newBuilder().setIssuerId(bytes(16,1)).setInstanceId(bytes(16,2)).setLogicalRole("MAINTENANCE").setPermanentRevivalFenceId(bytes(16,3)).addSourceEvidence(pin()).build();}
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan manifest(){return com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan.newBuilder().addMaintenanceIssuers(tool()).build();}
    private static com.google.protobuf.ByteString digest(com.google.protobuf.Message message)throws Exception{byte[] raw=new byte[message.getSerializedSize()];var out=com.google.protobuf.CodedOutputStream.newInstance(raw);out.useDeterministicSerialization();message.writeTo(out);out.checkNoSpaceLeft();return com.google.protobuf.ByteString.copyFrom(java.security.MessageDigest.getInstance("SHA-256").digest(raw));}
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.ReleaseReadiness ready()throws Exception{
        var seed=com.game.player.store.state.SqlWriterMaintenanceReceipt.PublicationEvidence.newBuilder().addLogicalRoles(tool()).build();
        var closed=tool().toBuilder().setAcceptingClosedMs(10).setAcceptedSettledMs(11).setAcceptedFrontierDigest(bytes(32,4)).build();
        return com.game.player.store.state.SqlWriterMaintenanceReceipt.ReleaseReadiness.newBuilder().setMaintenancePublication(seed.toBuilder().clearLogicalRoles().addLogicalRoles(closed).setIssuerInventoryDigest(digest(seed)).addSourceEvidence(pin())).build();
    }
    @Test void 空目录只能缺省_不能预填空闭合(){
        var empty=com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan.getDefaultInstance();var absent=com.game.player.store.state.SqlWriterMaintenanceReceipt.ReleaseReadiness.getDefaultInstance();
        assertThatCode(()->InitializeRouteAuthority.validateMaintenancePublication(empty,absent)).doesNotThrowAnyException();
        var present=absent.toBuilder().setMaintenancePublication(com.game.player.store.state.SqlWriterMaintenanceReceipt.PublicationEvidence.getDefaultInstance()).build();
        assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePublication(empty,present)).isInstanceOf(SQLException.class);
    }
    @Test void 完整维护闭合通过_缺省报告拒绝()throws Exception{
        var ready=ready();assertThatCode(()->InitializeRouteAuthority.validateMaintenancePublication(manifest(),ready)).doesNotThrowAnyException();
        assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePublication(manifest(),ready.toBuilder().clearMaintenancePublication().build())).isInstanceOf(SQLException.class);
    }
    @Test void 维护工具不能复用旧业务issuer或instance(){
        for(var role:List.of(tool().toBuilder().setLogicalRole("SOURCE").build(),tool().toBuilder().setIssuerId(bytes(16,9)).setLogicalRole("RELAY").build())){
            var plan=manifest().toBuilder().addRootIssuers(role).build();assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePlan(plan)).isInstanceOf(SQLException.class);
        }
    }
    @Test void 维护角色目录拒绝writer复用_错role_重复boot_未来结果(){
        for(var role:List.of(tool().toBuilder().setPhysicalWriterKey(bytes(16,5)).build(),tool().toBuilder().setLogicalRole("SOURCE").build(),tool().toBuilder().setAcceptingClosedMs(1).build())){
            var plan=manifest().toBuilder().clearMaintenanceIssuers().addMaintenanceIssuers(role).build();assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePlan(plan)).isInstanceOf(SQLException.class);
        }
        assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePlan(manifest().toBuilder().addMaintenanceIssuers(tool()).build())).isInstanceOf(SQLException.class);
    }
    @Test void 未join_未知副作用_换boot_错目录摘要均拒绝()throws Exception{
        var ready=ready();var closed=ready.getMaintenancePublication().getLogicalRoles(0);
        for(var bad:List.of(closed.toBuilder().setAcceptedSettledMs(0).build(),closed.toBuilder().setAcceptedSettledMs(9).build(),closed.toBuilder().setUnresolvedPublications(1).build(),closed.toBuilder().setInstanceId(bytes(16,8)).build())){
            var mutated=ready.toBuilder().setMaintenancePublication(ready.getMaintenancePublication().toBuilder().setLogicalRoles(0,bad)).build();assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePublication(manifest(),mutated)).isInstanceOf(SQLException.class);
        }
        var wrong=ready.toBuilder().setMaintenancePublication(ready.getMaintenancePublication().toBuilder().setIssuerInventoryDigest(bytes(32,8))).build();
        assertThatThrownBy(()->InitializeRouteAuthority.validateMaintenancePublication(manifest(),wrong)).isInstanceOf(SQLException.class);
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan consumerPlan(){
        var plan=com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan.newBuilder().setRunId(bytes(16,20));for(int partition=0;partition<2;partition++)plan.addKafkaPartitions(com.game.player.store.state.SqlWriterMaintenanceReceipt.KafkaPartitionClosure.newBuilder().setClusterId(bytes(16,21)).setTopicId(bytes(16,22)).setTopicName("results").setGroup("ratings").setPartition(partition));return plan.build();
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness consumer(int partition,int generation){
        var plan=consumerPlan();var group=com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness.newBuilder().setOperationId(plan.getRunId()).setManifestDigest(bytes(32,23)).setIssuerId(bytes(16,30+partition)).setInstanceId(bytes(16,40+partition)).setGroup("ratings").setGenerationId(generation).setMemberId("member-"+partition).addAllExpectedPartitions(plan.getKafkaPartitionsList()).addAssignedPartitions(plan.getKafkaPartitions(partition));
        return com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness.newBuilder().addGroups(group).build();
    }
    @Test void 两副本各持子集聚合为全集_历史退役组无需复活()throws Exception{
        var plan=consumerPlan().toBuilder().addKafkaPartitions(consumerPlan().getKafkaPartitions(0).toBuilder().setGroup("retired-history")).build();
        assertThatCode(()->InitializeRouteAuthority.validateConsumerReadiness(plan,bytes(32,23),List.of(consumer(0,7),consumer(1,7),com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness.getDefaultInstance()))).doesNotThrowAnyException();
    }
    @Test void 分区遗漏_重复_owner代次漂移或配置偷删均拒绝(){
        for(var reports:List.of(List.of(consumer(0,7)),List.of(consumer(0,7),consumer(0,7)),List.of(consumer(0,7),consumer(1,8))))assertThatThrownBy(()->InitializeRouteAuthority.validateConsumerReadiness(consumerPlan(),bytes(32,23),reports)).isInstanceOf(SQLException.class);
        var original=consumer(1,7);var changed=original.toBuilder().setGroups(0,original.getGroups(0).toBuilder().clearExpectedPartitions().addExpectedPartitions(consumerPlan().getKafkaPartitions(1))).build();
        assertThatThrownBy(()->InitializeRouteAuthority.validateConsumerReadiness(consumerPlan(),bytes(32,23),List.of(consumer(0,7),changed))).isInstanceOf(SQLException.class);
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.RedisTargetClosure redisTarget(){
        return com.game.player.store.state.SqlWriterMaintenanceReceipt.RedisTargetClosure.newBuilder().setRole("mapping").setAddress("127.0.0.1:6379").setDb(2).setServerRunId(com.google.protobuf.ByteString.copyFromUtf8("a".repeat(40))).setMaintenanceNonce(bytes(16,7)).build();
    }
    private static com.fasterxml.jackson.databind.node.ObjectNode redisSource(boolean baseline){
        var target=redisTarget();var mapper=new com.fasterxml.jackson.databind.ObjectMapper();var json=mapper.createObjectNode().put("schema",baseline?"SQL_DRAIN_REDIS_BASELINE_V1":"SQL_DRAIN_REDIS_SCAN_V2").put("role",target.getRole()).put("address",target.getAddress()).put("db",target.getDb()).put("server_run_id",java.util.Base64.getEncoder().encodeToString(target.getServerRunId().toByteArray())).put("observed_start_ms",100).put("observed_end_ms",110).put("nonce_key","sql:writer:maintenance:"+java.util.HexFormat.of().formatHex(bytes(16,20).toByteArray())+":nonce").put("nonce_before",java.util.Base64.getEncoder().encodeToString(target.getMaintenanceNonce().toByteArray())).put("nonce_after",java.util.Base64.getEncoder().encodeToString(target.getMaintenanceNonce().toByteArray())).put("nonce_pttl_before_ms",-1).put("nonce_pttl_after_ms",-1);
        if(!baseline){var pages=json.putArray("pages");for(String pattern:List.of("kafka:retry:queue:*","kafka:dead:queue:*","kafka:retry:processing:*","kafka:retry:instances:*","kafka:retry:instance_mode:*","player:save_pending:*","player:{*}:save_barrier"))pages.addObject().put("pattern",pattern).put("input_cursor",0).put("output_cursor",0).putArray("keys");}return json;
    }
    private static byte[] redisRaw(com.fasterxml.jackson.databind.JsonNode json)throws Exception{return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(json);}
    @Test void Redis每物理目标唯一真实nonce基线_不要求P0扫描页()throws Exception{
        var plan=com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan.newBuilder().setRunId(bytes(16,20)).addRedisTargets(redisTarget()).build();byte[] raw=redisRaw(redisSource(true));
        assertThatCode(()->InitializeRouteAuthority.validateRedisBaseline(plan,List.of(raw))).doesNotThrowAnyException();
        assertThatThrownBy(()->InitializeRouteAuthority.validateRedisBaseline(plan,List.of())).isInstanceOf(SQLException.class);assertThatThrownBy(()->InitializeRouteAuthority.validateRedisBaseline(plan,List.of(raw,raw))).isInstanceOf(SQLException.class);
        var duplicate=plan.toBuilder().addRedisTargets(redisTarget().toBuilder().setRole("scene")).build();assertThatThrownBy(()->InitializeRouteAuthority.validateRedisBaseline(duplicate,List.of(raw,raw))).isInstanceOf(SQLException.class);
        var pages=redisSource(true);pages.putArray("pages");assertThatThrownBy(()->InitializeRouteAuthority.validateRedisBaseline(plan,List.of(redisRaw(pages)))).isInstanceOf(SQLException.class);
    }
    @Test void Redis基线和P4均拒nonce缺失变化过期及错run()throws Exception{
        for(boolean baseline:List.of(true,false)){
            var original=redisSource(baseline);var missing=original.deepCopy();missing.remove("nonce_before");var changed=original.deepCopy().put("nonce_after",java.util.Base64.getEncoder().encodeToString(bytes(16,8).toByteArray()));var wrongRun=original.deepCopy().put("nonce_key","sql:writer:maintenance:"+"00".repeat(16)+":nonce");var ttl=original.deepCopy().put("nonce_pttl_before_ms",0);var absent=original.deepCopy().put("nonce_pttl_after_ms",-2);var wrongInstance=original.deepCopy().put("server_run_id",java.util.Base64.getEncoder().encodeToString("b".repeat(40).getBytes(java.nio.charset.StandardCharsets.UTF_8)));var unknown=original.deepCopy().put("unknown",true);var hexBytes=original.deepCopy().put("nonce_after",java.util.Base64.getEncoder().encodeToString(java.util.HexFormat.of().formatHex(bytes(16,7).toByteArray()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            for(var bad:List.of(missing,changed,wrongRun,ttl,absent,wrongInstance,unknown,hexBytes))assertThatThrownBy(()->InitializeRouteAuthority.validateRedisObservationSource(redisRaw(bad),bytes(16,20),redisTarget(),baseline,90,120)).isInstanceOf(SQLException.class);
        }
    }
    @Test void RedisP4实采游标全集绑定原nonce与窗口_允许SCAN重复key()throws Exception{
        var scan=redisSource(false);var pages=(com.fasterxml.jackson.databind.node.ArrayNode)scan.get("pages");((com.fasterxml.jackson.databind.node.ArrayNode)pages.get(0).get("keys")).add("kafka:retry:queue:commands").add("kafka:retry:queue:commands");
        assertThat(InitializeRouteAuthority.validateRedisObservationSource(redisRaw(scan),bytes(16,20),redisTarget(),false,90,120)).containsExactly("kafka:retry:queue:commands");
        var partial=scan.deepCopy();((com.fasterxml.jackson.databind.node.ArrayNode)partial.get("pages")).remove(6);var cursor=scan.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)cursor.get("pages").get(0)).put("input_cursor",1);var unknown=scan.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)unknown.get("pages").get(0)).put("unknown",true);var outOfWindow=scan.deepCopy().put("observed_end_ms",121);
        for(var bad:List.of(partial,cursor,unknown,outOfWindow))assertThatThrownBy(()->InitializeRouteAuthority.validateRedisObservationSource(redisRaw(bad),bytes(16,20),redisTarget(),false,90,120)).isInstanceOf(SQLException.class);
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan manualPlan(){
        var plan=com.game.player.store.state.SqlWriterMaintenanceReceipt.Plan.newBuilder().setRunId(bytes(16,20));for(int node:List.of(1,3)){
            var issuer=bytes(16,50+node);var instance=bytes(16,60+node);plan.addRootIssuers(tool().toBuilder().setIssuerId(issuer).setInstanceId(instance).setLogicalRole("SOURCE"));
            plan.addManualAssignments(com.game.player.store.state.SqlWriterMaintenanceReceipt.ManualConsumerAssignment.newBuilder().setIssuerId(issuer).setInstanceId(instance).setConsumerId("command-"+node).setClusterId(bytes(16,21)).setTopicId(bytes(16,22)).setTopicName("commands").setPartitionCount(2).setPartition(1).setTargetNodeId(node).setTargetInstanceId(instance).setAssignmentRevision(2).setStartOffset(4).setPosition(5).setEarliest(0).setExclusiveEnd(10).setObservedMs(100));
        }return plan.build();
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.ManualConsumerEvidence manualReport(boolean preparing){
        var plan=manualPlan();var report=com.game.player.store.state.SqlWriterMaintenanceReceipt.ManualConsumerEvidence.newBuilder().setOperationId(plan.getRunId()).setManifestDigest(bytes(32,23)).setAcceptingClosed(true).setCallbacksJoined(true).setAccepted(2).setSettled(2).addSourcePins(pin());
        for(int i=0;i<2;i++){var actual=plan.getManualAssignments(i).toBuilder().setPosition(10).setObservedMs(200);if(preparing){int node=2+2*i;actual.setInstanceId(bytes(16,80+i)).setTargetInstanceId(bytes(16,80+i)).setTargetNodeId(node).setPartition(0).setConsumerId("command-"+node).setAssignmentRevision(1).setStartOffset(15).setPosition(15).setExclusiveEnd(15).setObservedMs(300);}report.addAssignments(actual);}
        if(preparing)report.setAccepted(0).setSettled(0);return report.build();
    }
    @Test void 同一手动分区允许多个目标boot_旧boot仍须完整闭合()throws Exception{
        assertThatCode(()->InitializeRouteAuthority.validateManualPlan(manualPlan())).doesNotThrowAnyException();assertThatCode(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(manualReport(false)),false)).doesNotThrowAnyException();
        var partial=manualReport(false).toBuilder().removeAssignments(1).build();assertThatThrownBy(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(partial),false)).isInstanceOf(SQLException.class);
    }
    @Test void 手动新boot允许真实新nodeID并按取模分配_拒绝旧UUID和跳读(){
        assertThatCode(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(manualReport(true)),true)).doesNotThrowAnyException();var ready=manualReport(true);
        for(var bad:List.of(ready.getAssignments(0).toBuilder().setPartition(1).build(),ready.getAssignments(0).toBuilder().setStartOffset(16).build(),ready.getAssignments(0).toBuilder().setInstanceId(manualPlan().getManualAssignments(0).getInstanceId()).setTargetInstanceId(manualPlan().getManualAssignments(0).getInstanceId()).build())){
            var changed=ready.toBuilder().setAssignments(0,bad).build();assertThatThrownBy(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(changed),true)).isInstanceOf(SQLException.class);
        }
    }
    @Test void 手动P8暂停后新增尾部合法_不能跳到新尾或接受尾部倒退(){
        var original=manualReport(true);var paused=original.toBuilder().setAssignments(0,original.getAssignments(0).toBuilder().setExclusiveEnd(18)).build();
        assertThatCode(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(paused),true)).doesNotThrowAnyException();
        assertThat(paused.getAssignments(0).getStartOffset()).isEqualTo(15);assertThat(paused.getAssignments(0).getPosition()).isEqualTo(15);
        for(var bad:List.of(paused.getAssignments(0).toBuilder().setExclusiveEnd(14).build(),paused.getAssignments(0).toBuilder().setPosition(18).build(),paused.getAssignments(0).toBuilder().setEarliest(16).build())){
            var changed=paused.toBuilder().setAssignments(0,bad).build();assertThatThrownBy(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(changed),true)).isInstanceOf(SQLException.class);
        }
    }
    @Test void 手动P4拒绝增尾_历史截断_未join和UNKNOWN(){
        var closed=manualReport(false);for(var bad:List.of(closed.toBuilder().setCallbacksJoined(false).build(),closed.toBuilder().setUnresolvedPublications(1).build(),closed.toBuilder().setAssignments(0,closed.getAssignments(0).toBuilder().setExclusiveEnd(11)).build(),closed.toBuilder().setAssignments(0,closed.getAssignments(0).toBuilder().setEarliest(6)).build()))assertThatThrownBy(()->InitializeRouteAuthority.validateManualClosure(manualPlan(),bytes(32,23),List.of(bad),false)).isInstanceOf(SQLException.class);
    }

    private static byte[] leaderBytes(List<com.game.player.store.state.SqlWriterMaintenanceReceipt.ManualConsumerEvidence> reports)throws Exception{
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();var json=mapper.createObjectNode().put("schema","SQL_DRAIN_MANUAL_KAFKA_LEADER_V1").put("observed_start_ms",190).put("observed_end_ms",210).put("catalog_first_sha256",java.util.Base64.getEncoder().encodeToString(bytes(32,90).toByteArray())).put("catalog_last_sha256",java.util.Base64.getEncoder().encodeToString(bytes(32,91).toByteArray()));var consumers=json.putArray("consumers");for(var report:reports)consumers.add(mapper.readTree(com.google.protobuf.util.JsonFormat.printer().preservingProtoFieldNames().print(report)));return mapper.writeValueAsBytes(json);
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.SourcePin rawPin(byte[] raw)throws Exception{return pin().toBuilder().setAbsolutePath(java.nio.file.Path.of("manual-leader.json").toAbsolutePath().toString()).setSha256(com.google.protobuf.ByteString.copyFrom(java.security.MessageDigest.getInstance("SHA-256").digest(raw))).build();}
    @Test void Go目录摘要固定向量_时间变化不改摘要而配置变化会改()throws Exception{
        byte[] raw="{\"schema\":\"SQL_DRAIN_KAFKA_CATALOG_V2\",\"observed_start_ms\":100,\"observed_end_ms\":110,\"cluster_id\":\"Yw==\",\"topic_partitions\":{\"z\":2,\"a\":1},\"topic_ids\":{\"z\":\"eg==\",\"a\":\"YQ==\"},\"topic_names\":[\"a\",\"z\"],\"group_names\":[\"g\"],\"broker_configs\":{\"1\":{\"z\":\"<&>\\n\",\"a\":\"值\"}},\"topic_configs\":{\"z\":{\"x\":\"y\"},\"a\":{\"x\":\"z\"}}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);var digest=InitializeRouteAuthority.stableKafkaCatalogDigest(raw);assertThat(java.util.HexFormat.of().formatHex(digest.toByteArray())).isEqualTo("79b42451b737b20024a84862bbb1b172dce904cf5fdcdf79f2627c0552ca7fea");
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();var value=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(raw);value.put("observed_start_ms",200).put("observed_end_ms",220);assertThat(InitializeRouteAuthority.stableKafkaCatalogDigest(mapper.writeValueAsBytes(value))).isEqualTo(digest);((com.fasterxml.jackson.databind.node.ObjectNode)value.get("topic_partitions")).put("z",3);assertThat(InitializeRouteAuthority.stableKafkaCatalogDigest(mapper.writeValueAsBytes(value))).isNotEqualTo(digest);
        value.put("unknown",true);assertThatThrownBy(()->InitializeRouteAuthority.stableKafkaCatalogDigest(mapper.writeValueAsBytes(value))).isInstanceOf(SQLException.class);
    }
    @Test void 正式consumer原件兼容跨语言字段名和binary_拒绝空对象与未知嵌套()throws Exception{
        var parser=InitializeRouteAuthority.parseConsumerReadiness("{\"groups\":[],\"manual_assignments\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));assertThat(parser).isEqualTo(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness.getDefaultInstance());assertThat(InitializeRouteAuthority.parseConsumerReadiness("{\"groups\":[],\"manualAssignments\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8))).isEqualTo(parser);
        var report=consumer(0,7);assertThat(InitializeRouteAuthority.parseConsumerReadiness(report.toByteArray())).isEqualTo(report);
        for(String bad:List.of("{}","{\"groups\":[],\"manualAssignments\":[],\"manual_assignments\":[]}","{\"groups\":[{\"unknown\":true}]}"))assertThatThrownBy(()->InitializeRouteAuthority.parseConsumerReadiness(bad.getBytes(java.nio.charset.StandardCharsets.UTF_8))).isInstanceOf(Exception.class);assertThatThrownBy(()->InitializeRouteAuthority.parseConsumerReadiness(new byte[0])).isInstanceOf(SQLException.class);
    }
    @Test void manualLeader原件精确绑定_拒绝换正文和任意附加pin()throws Exception{
        var sampled=manualReport(false);byte[] raw=leaderBytes(List.of(sampled));var leader=rawPin(raw);var published=sampled.toBuilder().addSourcePins(leader).build();assertThat(InitializeRouteAuthority.validateManualLeaderPublication(raw,leader,List.of(published),180,220)).containsExactly(sampled);
        for(var bad:List.of(published.toBuilder().setAccepted(3).build(),published.toBuilder().addSourcePins(pin()).build(),published.toBuilder().setSourcePins(0,leader).build()))assertThatThrownBy(()->InitializeRouteAuthority.validateManualLeaderPublication(raw,leader,List.of(bad),180,220)).isInstanceOf(SQLException.class);
        byte[] changed=java.util.Arrays.copyOf(raw,raw.length+1);changed[changed.length-1]=' ';assertThatThrownBy(()->InitializeRouteAuthority.validateManualLeaderPublication(changed,leader,List.of(published),180,220)).isInstanceOf(SQLException.class);assertThatThrownBy(()->InitializeRouteAuthority.validateManualLeaderPublication(raw,leader,List.of(published),200,220)).isInstanceOf(SQLException.class);
    }
    @Test void manualLeader拒绝不在真实窗口的assignment()throws Exception{
        var sampled=manualReport(false).toBuilder().setAssignments(0,manualReport(false).getAssignments(0).toBuilder().setObservedMs(211)).build();byte[] raw=leaderBytes(List.of(sampled));var leader=rawPin(raw);assertThatThrownBy(()->InitializeRouteAuthority.validateManualLeaderPublication(raw,leader,List.of(sampled.toBuilder().addSourcePins(leader).build()),180,220)).isInstanceOf(SQLException.class);
    }
}
