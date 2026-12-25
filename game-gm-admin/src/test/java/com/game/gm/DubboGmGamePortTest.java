package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.api.MailAdminService;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.token.GmPlayerCommandAuth;
import com.game.common.token.GmRequestAuth;
import com.game.discovery.NodeDirectory;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.proto.PlayerLocation;
import com.game.discovery.proto.PlayerPresence;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.mail.ImportMailRecipientsResponse;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandResponse;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 批准过的命令从流水走到下游：邮件带着批准记录（邮件服没有它就拒收），在线玩家命令只带场景认的那几项。 */
class DubboGmGamePortTest {

    private static final long PLAYER = 42L;
    private static final int ZONE = 1;
    private static final int NODE = 3;
    private static final String COMMAND_SECRET = "p".repeat(32);

    private final ObjectMapper json = new ObjectMapper();
    private final MailAdminService mail = mock(MailAdminService.class);
    @SuppressWarnings("unchecked")
    private final NodeDirectory<SceneNodeInfo> scenes = mock(NodeDirectory.class);
    private final AtomicReference<NodeRpcClients.Target> target = new AtomicReference<>();
    private final AtomicReference<GmExecutePlayerCommandRequest> executed = new AtomicReference<>();
    private GmCommandJournal journal;
    private DubboGmGamePort port;

    @BeforeEach
    void setUp() throws Exception {
        DataSource source = GmTestDatabase.open();
        journal = new GmCommandJournal(new JdbcTemplate(source), json, new DataSourceTransactionManager(source)).withDualControlRequired(true);
        PlayerPresenceDirectory presence = mock(PlayerPresenceDirectory.class);
        when(presence.findStrictAsync(PLAYER)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(PlayerPresence.newBuilder().setPlayerId(PLAYER).setSessionId(7).build())));
        PlayerLocationDirectory locations = mock(PlayerLocationDirectory.class);
        when(locations.findHolderAsync(PLAYER)).thenReturn(CompletableFuture.completedFuture(new PlayerLocationDirectory.HolderRead(
                PlayerLocationDirectory.LocationStatus.ONLINE,
                PlayerLocation.newBuilder().setPlayerId(PLAYER).setZoneId(ZONE).setSceneNodeId(NODE).setOwnerEpoch(11L).build(), null)));
        when(scenes.findAsync(ZONE, NODE)).thenReturn(CompletableFuture.completedFuture(Optional.of(SceneNodeInfo.newBuilder()
                .setZoneId(ZONE).setNodeId(NODE).setInstanceId("scene-a").setRpcHost("10.0.0.3").setRpcPort(7003).build())));
        port = new DubboGmGamePort(json, null, null, presence, locations, mail, "a".repeat(32), null, null, scenes, (scene, timeout, signed) -> {
            target.set(scene);
            executed.set(signed);
            return CompletableFuture.completedFuture(
                    GmExecutePlayerCommandResponse.newBuilder().setCommandId(signed.getCommandId()).setExecuted(true).build());
        }, COMMAND_SECRET, 5000L);
    }

    /** bob 批准 alice 的申请；回命令号。 */
    private String approve(ObjectNode draft) {
        String id = draft.path("id").asText();
        journal.approve(id, "bob");
        return id;
    }

    private static String requestKey() {
        return UUID.randomUUID().toString();
    }

    private ObjectNode mailContent() {
        ObjectNode content = json.createObjectNode().put("senderKind", 1).put("title", "补偿").put("body", "内容").put("validDays", 7);
        content.putObject("attachments").putArray("currencies").addObject().put("currencyType", 1).put("amount", "5");
        return content;
    }

    private static void assertApproval(AdminApproval approval, String id) {
        assertThat(approval.getApprovalId()).isEqualTo(id);
        assertThat(approval.getProposer()).isEqualTo("alice");
        assertThat(approval.getApprover()).isEqualTo("bob");
        assertThat(approval.getApprovedAtMs()).isPositive();
    }

    @Test
    void 个人邮件带上批准记录_批准号就是请求号() {
        when(mail.sendPersonalMail(any())).thenReturn(CompletableFuture.completedFuture(SendMailResponse.newBuilder().setMailId(1L).build()));
        String id = approve(journal.prepare("alice", requestKey(), Long.toString(PLAYER), "工单 9", mailContent()));

        assertThat(journal.send(id, "alice", port::sendMail).path("status").asText()).isEqualTo("DELIVERED");

        ArgumentCaptor<SendMailRequest> sent = ArgumentCaptor.forClass(SendMailRequest.class);
        verify(mail).sendPersonalMail(sent.capture());
        assertThat(Long.toString(sent.getValue().getRequestId())).isEqualTo(id);
        assertApproval(sent.getValue().getApproval(), id);
    }

    @Test
    void 活动邮件的批准记录跟着建活动那一次请求走() {
        SendMailResponse accepted = SendMailResponse.newBuilder().setMailId(1L).build();
        when(mail.sendSystemMail(any())).thenReturn(CompletableFuture.completedFuture(accepted));
        when(mail.importMailRecipients(any())).thenReturn(CompletableFuture.completedFuture(
                ImportMailRecipientsResponse.newBuilder().setImportedCount(2L).build()));
        when(mail.sealMailCampaign(any())).thenReturn(CompletableFuture.completedFuture(accepted));
        MailCampaignManifest.Plan plan = MailCampaignManifest.build(List.of("42", "43"));
        ObjectNode campaign = json.createObjectNode();
        campaign.set("mail", mailContent().put("expectedRecipientCount", Integer.toString(plan.recipientCount()))
                .put("expectedShardCount", plan.shards().size()).put("manifestHash", plan.manifestHash()));
        ArrayNode shards = campaign.putArray("shards");
        for (List<String> shard : plan.shards()) {
            shard.forEach(shards.addArray()::add);
        }
        String id = approve(journal.prepareMailCampaign("alice", requestKey(), "工单 9", campaign));

        assertThat(journal.sendMailCampaign(id, "alice", port::sendMailCampaign).path("status").asText()).isEqualTo("DELIVERED");

        ArgumentCaptor<SendMailRequest> sent = ArgumentCaptor.forClass(SendMailRequest.class);
        verify(mail).sendSystemMail(sent.capture());
        assertThat(Long.toString(sent.getValue().getCampaignId())).isEqualTo(id);
        assertApproval(sent.getValue().getApproval(), id);
    }

    private String approvedLevelCommand() {
        ObjectNode input = json.createObjectNode().put("operation", "player.level");
        input.putObject("arguments").put("level", 40);
        return approve(journal.preparePlayerCommand("alice", requestKey(), Long.toString(PLAYER), "工单 9", input));
    }

    @Test
    void 批准过的在线玩家命令直连玩家所在的节点_场景验得过() {
        String id = approvedLevelCommand();

        assertThat(journal.sendPlayerCommand(id, "alice", port::sendPlayerCommand).path("status").asText()).isEqualTo("EXECUTED");

        assertThat(target.get()).isEqualTo(new NodeRpcClients.Target("10.0.0.3", 7003, "scene-a"));
        assertThat(new GmPlayerCommandAuth(COMMAND_SECRET, NODE, () -> System.currentTimeMillis() / 1000).verify(executed.get()))
                .isEqualTo(GmRequestAuth.Result.OK);
        assertThat(Long.toString(executed.get().getCommandId())).isEqualTo(id);
        assertThat(executed.get().getExpectedSessionId()).isEqualTo(7);
        assertThat(executed.get().getExpectedLoginGeneration()).isEqualTo(11L);
        assertThat(executed.get().getSetLevel().getLevel()).isEqualTo(40);
    }

    @Test
    void 玩家所在的场景不在目录里_没有发出_不算结局未知() {
        when(scenes.findAsync(ZONE, NODE)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        assertThat(journal.sendPlayerCommand(approvedLevelCommand(), "alice", port::sendPlayerCommand).path("status").asText())
                .isEqualTo("REJECTED");
        assertThat(executed.get()).isNull();
    }
}
