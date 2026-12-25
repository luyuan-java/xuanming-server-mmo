package com.game.battle.rpc;

import com.game.battle.BattleIdentity;
import com.game.battle.GlobalBattleProperties;
import com.game.common.token.NetworkProbes;
import com.game.proto.*;
import java.util.*;

/** 只在 battle 逻辑线程访问。已确认销毁的操作保留墓碑，迟到创建不能复活；进程更换由实例 UUID 拒绝。 */
public final class CreationLedger {
    private record Entry(String operation,byte[] canonical,long expiry,boolean aborted) { }
    private final Map<Long,Entry> entries=new HashMap<>();
    private final GlobalBattleProperties config;
    private final BattleIdentity identity;
    public CreationLedger(GlobalBattleProperties config,BattleIdentity identity){this.config=config;this.identity=identity;}
    public boolean marked(CreateBattleRequest r){return !r.getPlacementOperationId().isEmpty();}
    public boolean admit(CreateBattleRequest r,long now,boolean exists) {
        return admit(r,now,exists,id->id==r.getBattleId()&&exists);
    }
    public boolean admit(CreateBattleRequest r,long now,boolean exists,java.util.function.LongPredicate liveRoom) {
        if(!marked(r))return !config.enabled();
        entries.entrySet().removeIf(e->e.getValue().expiry()<now&&!liveRoom.test(e.getKey()));
        if(!config.enabled()||r.getRequiredPhysicalRegion()!=config.physicalRegion()||!r.getTargetInstanceId().equals(identity.instanceId())
                ||r.getAdmitBeforeMs()<=now||r.getBattleId()==0||r.getOutcomeProtocolVersion()>1)return false;
        var old=entries.get(r.getBattleId());
        return old==null||(!old.aborted()&&exists&&old.operation().equals(r.getPlacementOperationId())
                &&Arrays.equals(old.canonical(),NetworkProbes.bytes(r)));
    }
    public void created(CreateBattleRequest r){if(marked(r))entries.put(r.getBattleId(),new Entry(r.getPlacementOperationId(),NetworkProbes.bytes(r),Math.max(r.getDeadlineMs(),r.getAdmitBeforeMs())+60_000,false));}
    /**
     * 销毁请求过账。返回 false = 房间还在，这次销毁不做任何事、也不立墓碑（基线 {@code battle_room_manager.cpp HandleDestroyBattle}）：
     * 房间只由 match 的持久决定收尾，终局原件可能已提交，迟到的旧 worker 也不能销毁新 worker 已确认的同一房间。
     */
    public boolean destroy(DestroyBattleRequest r,long now,boolean exists) {
        var old=entries.get(r.getBattleId());
        if(r.getPlacementOperationId().isEmpty()) {
            if(old!=null||!r.getTargetInstanceId().isEmpty())throw new IllegalArgumentException("全球创建操作不允许无身份销毁");
            return true;
        }
        if(!config.enabled()||!r.getTargetInstanceId().equals(identity.instanceId())
                ||old!=null&&!old.operation().equals(r.getPlacementOperationId()))throw new IllegalArgumentException("创建操作或执行实例不符");
        // 和建房同一逻辑线程，判断与立墓碑之间插不进别的建房。
        if(exists)return false;
        entries.entrySet().removeIf(e->e.getValue().aborted()&&e.getValue().expiry()<now&&e.getKey()!=r.getBattleId());
        entries.put(r.getBattleId(),new Entry(r.getPlacementOperationId(),old==null?new byte[0]:old.canonical(),
                Math.max(now+360_000,old==null?0:old.expiry()),true));
        return true;
    }
    public QueryBattleCreationResponse query(QueryBattleCreationRequest r,boolean exists) {
        var state=BattleCreationState.BATTLE_CREATION_UNKNOWN;
        var response=QueryBattleCreationResponse.newBuilder();
        if(config.enabled()&&!r.getPlacementOperationId().isEmpty()&&r.getTargetInstanceId().equals(identity.instanceId())) {
            response.setTargetInstanceId(identity.instanceId()).setSupportedOutcomeProtocolVersion(1);
            var old=entries.get(r.getBattleId());
            if(old==null)state=BattleCreationState.BATTLE_CREATION_ABSENT;
            else if(old.operation().equals(r.getPlacementOperationId())) {
                state=old.aborted()?BattleCreationState.BATTLE_CREATION_ABORTED:
                        exists?BattleCreationState.BATTLE_CREATION_PRESENT:BattleCreationState.BATTLE_CREATION_ABSENT;
                if(old.canonical().length>0)try {
                    response.setAdoptedOutcomeProtocolVersion(CreateBattleRequest.parseFrom(old.canonical()).getOutcomeProtocolVersion());
                } catch(com.google.protobuf.InvalidProtocolBufferException corrupt) { throw new IllegalStateException("原建房账本损坏",corrupt); }
            }
        }
        return response.setState(state).build();
    }
}
