package com.game.team.service;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.proto.team.StartTeamMatchRequest;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 永久开局的有界恢复；多副本可重放同一原件，失败更新轮转时间，不被首批坏项饿死。 */
public final class TeamLaunchRecovery implements AutoCloseable {
    private static final Logger log=LoggerFactory.getLogger(TeamLaunchRecovery.class);
    /** 分片用的工作种类，也是「本副本负责几片」指标的 kind。 */
    public static final String SHARDS="team_launch_recovery";
    private final AuthorityJdbc sql;private final TeamService service;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("team-launch-recovery").daemon(true).factory());
    private final ExecutorService attempts=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(2),Thread.ofPlatform().name("team-launch-attempt-",0).daemon(true).factory(),new ThreadPoolExecutor.AbortPolicy());
    private final Semaphore permits=new Semaphore(2);
    private final java.util.Set<String> inflight=ConcurrentHashMap.newKeySet();
    private volatile com.game.common.workshard.WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness liveness;
    public TeamLaunchRecovery(DataSource source,TeamService service){this.sql=new AuthorityJdbc(source);this.service=service;}
    /** 挂载 64 片 HRW 后台分工（按发起者 actor_player_id % 64 分片，条件在 LIMIT 之前；成员表为空全做保活）。 */
    public TeamLaunchRecovery withWorkShard(com.game.common.workshard.WorkShard.Membership membership){this.workShard=membership;return this;}
    /** 挂载后台循环活性探针与每轮 Throwable 兜底。 */
    public TeamLaunchRecovery withLiveness(com.game.common.workshard.LoopLiveness liveness){this.liveness=liveness;return this;}
    public void start(){worker.scheduleWithFixedDelay(this::roundSafely,1000,1000,TimeUnit.MILLISECONDS);}
    void roundSafely(){
        var live=this.liveness;
        if(live!=null){live.runGuarded(this::round);}
        else{try{round();}catch(Throwable panic){log.error("[team] launch recovery round threw, the loop goes on",panic);}}
    }
    private record Pending(String request,SessionContext actor,byte[] original){}
    void round(){
        try{
            if(permits.availablePermits()==0)return;
            var m=this.workShard;
            var filter=m==null?com.game.common.workshard.WorkShard.SqlFilter.ALL
                    :m.sqlFilter(SHARDS,"l.actor_player_id");
            if(filter.isNone())return;
            String clause=filter.isAll()?"":" AND "+filter.sql();
            Deadline round=Deadline.after(3000);
            var rows=sql.read(round,c->c.list("SELECT l.request_id,l.actor_player_id,l.owner_account,l.owner_revision,l.request_proto FROM team_launch l JOIN team_authority t ON t.team_id=l.team_id AND t.active_launch_id=l.request_id WHERE l.active=1"+clause
                    // 还在排队、或匹配正在备战的整队没有可收的：重放一次只会给全队再推一遍「已入队」。结局由匹配写到单位行上，写了才轮到这里放锁
                    +" AND NOT EXISTS(SELECT 1 FROM match_global_queue_unit u WHERE u.unit_id=CONCAT('t:',l.team_id,':',l.request_id) AND u.state IN(1,2))"
                    +" ORDER BY l.updated_ms,l.request_id LIMIT 32",r->{
                return new Pending(r.getString(1),SessionContext.newBuilder().setPlayerId(r.getLong(2)).setAccount(r.getString(3)).setOwnerRevision(r.getLong(4)).build(),r.getBytes(5));
            },filter.args().toArray()));
            for(var row:rows){if(Thread.currentThread().isInterrupted())return;
                if(!inflight.add(row.request()))continue;
                // 同时开打的队伍多时，一轮只放两把锁会越积越多：等到有空位再做下一条，等不到就留给下一轮
                if(!permits.tryAcquire(Math.max(0,round.remainingMillis()),TimeUnit.MILLISECONDS)){inflight.remove(row.request());return;}
                try{
                    // 尝试之前轮转。未知/耗尽预算也不饿死后续原件；这里只改恢复投影，不改变名单/业务锁。
                    boolean active=sql.tx(round,c->c.update("UPDATE team_launch SET updated_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED) WHERE request_id=? AND active=1 AND EXISTS(SELECT 1 FROM team_authority t WHERE t.team_id=team_launch.team_id AND t.active_launch_id=team_launch.request_id)",row.request())==1);
                    if(!active){inflight.remove(row.request());permits.release();continue;}
                    attempts.execute(()->{try{service.startTeamMatch(row.actor(),StartTeamMatchRequest.parseFrom(row.original()),Deadline.after(3000));}
                        catch(Exception pending){log.warn("[team] a launch could not be recovered yet, its original is kept request={}: {}",row.request(),pending.toString());}
                        finally{inflight.remove(row.request());permits.release();}});
                }catch(Exception rejected){inflight.remove(row.request());permits.release();throw rejected;}
            }
        }catch(InterruptedException stopping){Thread.currentThread().interrupt();
        }catch(Exception failure){log.warn("[team] launch recovery round failed, originals are kept",failure);}
    }
    public void close(){var live=this.liveness;if(live!=null){live.close();}worker.shutdownNow();attempts.shutdownNow();}
}
