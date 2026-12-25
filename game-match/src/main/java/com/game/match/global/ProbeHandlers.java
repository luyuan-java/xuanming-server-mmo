package com.game.match.global;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.*;
import com.game.match.support.MatchTips;
import com.game.proto.match.*;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/** 排队之前的测速：领计划、交回执。没有合格测速的人排不了队。 */
public final class ProbeHandlers {
    private ProbeHandlers(){}
    public static final class Plan implements MatchMethodHandler{
        private final GlobalMatchService service;
        public Plan(GlobalMatchService service){this.service=service;}
        public String method(){return MatchMethods.GET_NETWORK_PROBE_PLAN;}
        public Reply handle(SessionContext session,ByteString body,Deadline deadline)throws InvalidProtocolBufferException{
            GetNetworkProbePlanRequest.parseFrom(body);return Reply.body(service.plan(session,deadline));}
        public Reply onOverload(){return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);}
    }
    public static final class Commit implements MatchMethodHandler{
        private final GlobalMatchService service;
        public Commit(GlobalMatchService service){this.service=service;}
        public String method(){return MatchMethods.COMMIT_NETWORK_PROBE;}
        public Reply handle(SessionContext session,ByteString body,Deadline deadline)throws InvalidProtocolBufferException{
            var request=CommitNetworkProbeRequest.parseFrom(body);
            try{return Reply.body(service.commit(session,request,deadline));}catch(Exception e){return onOverload();}}
        public Reply onOverload(){return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);}
    }
}
