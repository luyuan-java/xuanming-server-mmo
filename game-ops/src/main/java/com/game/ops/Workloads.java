package com.game.ops;

import java.util.Set;

/** 部署里的固定名字，与 {@code deploy/helm} 的模板一致。 */
final class Workloads {

    static final String PLATFORM_RELEASE = "game-platform";
    /** 试新版本时与稳定版并排跑的那一份全局服务。 */
    static final String CANARY_RELEASE = "game-canary";
    static final String ZONE_RELEASE = "game-zone-";
    static final String ZONE_CHART = "game-zone";
    /** 应用秘密：键名 = 环境变量名。 */
    static final String SECRETS = "game-secrets";
    static final String DATA = "game-data";
    static final String GATE = "game-gate";
    static final String SCENE = "game-scene";
    /** 真实客户端冒烟用的机器人：出镜像给整栈冒烟，不发布。 */
    static final String ROBOT = "game-robot";
    /** 打可执行 jar 但不常驻的模块。 */
    static final Set<String> TOOLS = Set.of(ROBOT, "game-ops");
    /** 自己的镜像与工作负载都以它开头。 */
    static final String PREFIX = "game-";
    static final String NAME_LABEL = "app.kubernetes.io/name";
    static final String ZONE_LABEL = "game/zone";
    /** 全局服务的 Pod 属于稳定版（stable）还是试验副本（canary）；gate 与 scene 没有它，那是整区一起定的。 */
    static final String TRACK_LABEL = "game/track";
    /** 库账号与口令由启动前的登记步骤写进 Pod，不从 Secret 引用。 */
    static final String SQL_WRITER_LABEL = "game/sql-writer";
    /** 带这个标签的 ConfigMap 里是各写库工作负载的账号名册。 */
    static final String SQL_ROSTERS_LABEL = "game/sql-rosters";
    /** 一个写库工作负载的槽位口令：Secret {@code <工作负载>-sql-slots}，键 {@code passwords.json}，一个槽位一个，按序号排。 */
    static final String SLOT_SECRET_SUFFIX = "-sql-slots";
    static final String SLOT_PASSWORDS = "passwords.json";
    static final String SECRETS_REVISION = "secretsRevision";
    /** 写库槽位收尾的定时任务；按区的那份名字后面带 {@code -z<区号>}，试验副本的带 {@code -canary}。 */
    static final String SLOT_RETIRER = "game-sql-slot-retirer";

    private Workloads() {
    }
}
