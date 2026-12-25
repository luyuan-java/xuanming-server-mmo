#!/usr/bin/env python3
"""deploy/helm 与代码、compose 对得上吗。不需要 helm，不连集群，只依赖 PyYAML。

    python tools/k8s-chart-check.py                            # 事实表与 values 对 pom、application.yaml、调用代码、ServiceSecret、compose
    python tools/k8s-chart-check.py --rendered all.yaml        # 再查 helm template 的输出（game-platform、game-canary 与各区的 game-zone 拼成一份）
    python tools/k8s-chart-check.py --self-test                # 逐条改坏输入，确认上面的检查真的会报

问题逐条打印，有问题退出码 1。.github/workflows/k8s.yml 的静态 job 每次推送都跑这三条；红了按打印的那一行改 chart 或代码。
"""
import argparse
import collections
import functools
import pathlib
import re
import sys

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent
HELM = ROOT / "deploy/helm"
LOADER = getattr(yaml, "CSafeLoader", yaml.SafeLoader)
# 打可执行 jar 但不常驻的模块，同 game-ops 的 Workloads.TOOLS
TOOLS = {"game-robot", "game-ops"}
# 每个服务都带着的库，它们读的变量对谁都算有落点
SHARED = ("game-common", "game-api", "game-audit", "game-discovery", "game-net", "game-pbmysql", "game-player-store", "game-gateway-store",
          "game-table")
# 库账号与口令由登记步骤写进 Pod，不从 game-secrets 取
SLOT_PASSWORDS = {"GAME_MYSQL_PASSWORD", "MMORPG_SQL_PASSWORD"}
NODE_PORT_KEYS = {
    ("game-gate", "client"): "game.gate.client-port",
    ("game-battle", "client"): "game.battle.client-port",
    ("game-battle", "rpc"): "game.battle.rpc-port",
    ("game-scene", "link"): "game.scene.link-port",
    ("game-scene", "rpc"): "game.scene.asset-rpc-port",
}
# 不用注解、自己调 ReferenceConfig.setUrl 的调用方；setUrl 同样认用 ; 隔开的多个地址
SET_URL = {
    ("game-battle", "GAME_DUBBO_MATCHURL"): "BattleConfiguration.java",
    ("game-match", "GAME_DUBBO_INBOXURL"): "RatingConfiguration.java",
    ("game-data", "GAME_DUBBO_GUILD_URL"): "DubboGuildInternalClient.java",
    ("game-scene", "GAME_SCENE_MANAGER_URL"): "SceneManagerSwitchTargets.java",
}
DUBBO_SHUTDOWN_WAIT = 10
PRE_STOP = 5
# 有会话的进程在 stop() 里同步做完的收尾；Spring 的单阶段上限只管 stop() 返回之后的等待，管不到这一段
SYNCHRONOUS_STOP = {
    "game-gate": ["game.gate.shutdown-drain-timeout"],
    "game-scene": ["game.scene.evacuation.budget", "game.scene.shutdown-save-timeout"],
    "game-battle": ["game.battle.shutdown-flush-timeout", "game.battle.outbox-drain-timeout"],
}
# 它们随后关 Netty 线程组：每组 2 秒，最多三组
NETTY_STOP = 6
# 能起试验副本的服务里，自己不看发布轨道的定时循环与消费者，以及为什么不用看
LOCAL_LOOPS = {
    "BattleNode.java": "只管自己进程里的房间",
    "BattleDirectoryPublisher.java": "登记自己",
    "BattleEdgeServer.java": "收自己的空闲连接",
    "EventLoopBattleScheduler.java": "只管自己进程里的房间",
    "SceneClientSweeper.java": "收自己的空闲连接",
    "NodeClientSweeper.java": "收自己的空闲连接",
    "SceneTeamEndpointSweeper.java": "收自己的空闲连接",
    "GuildRanks.java": "续自己手上那把锁",
    "GuildAssetRuntime.java": "GuildConfiguration 不给试验副本排全服的任务",
    "GuildSweeper.java": "GuildConfiguration 不给试验副本排全服的任务",
    "MatcherRunner.java": "只撮合分到的匹配池，试验副本一个也分不到（RedisWorkShardMembership）",
    "TournamentSeasonDriver.java": "只由分到 tournament:driver 的副本做，试验副本分不到（RedisWorkShardMembership）",
    "BattleResultIngest.java": "RatingConfiguration 不给试验副本起消费者",
    "PaymentWorkers.java": "PaymentConfiguration 不给试验副本开",
}
KINDS = {"ConfigMap", "CronJob", "HorizontalPodAutoscaler", "Ingress", "Job", "NetworkPolicy", "PodDisruptionBudget", "Role", "RoleBinding",
         "Service", "ServiceAccount", "StatefulSet"}
SECRET_NAME = re.compile(r"(SECRET|PASSWORD|TOKEN|PRIVATE_KEY|API_KEY|MACHINE_KEY|SALT)(_|$)")

# 自检用：文件、原文、改成什么、应当报出来的问题
SERVICES = "deploy/helm/game-lib/templates/_services.tpl"
SABOTAGE = [
    (SERVICES, "\ngame-inbox:\n", "\ngame-inbocks:\n", "game-inbox: has no entry"),
    (SERVICES, "managementPort: 18112", "managementPort: 18119", "game-battle.managementPort: 18119"),
    (SERVICES, "clientPort: 12000", "clientPort: 12001", "game-battle.client: 12001"),
    (SERVICES, "terminationGracePeriodSeconds: 360", "terminationGracePeriodSeconds: 300", "game-battle: terminationGracePeriodSeconds 300"),
    (SERVICES, "{game-scene: rpc, game-battle: rpc}", "{game-scene: rpc}", "game-match: the code calls ['game-battle'"),
    (SERVICES, "    GAME_DUBBO_GUILD_URL: game-guild\n", "", "game-data: peers is []"),
    (SERVICES, "    GAME_SCENE_INBOX_URL: game-inbox\n", "    GAME_SCENE_INBOX_URL: game-mail\n", "game-scene.singlePeers.GAME_SCENE_INBOX_URL: game-mail listens"),
    (SERVICES, "    - MMORPG_PVE_LLM_API_KEY?\n", "", "game-battle: secret MMORPG_PVE_LLM_API_KEY is missing"),
    (SERVICES, "GAME_BATTLE_PLANNED_DRAIN_BUDGET", "GAME_BATTLE_PLANNED_DRAIN_TIME", "nothing reads the variable GAME_BATTLE_PLANNED_DRAIN_TIME"),
    (SERVICES, "  podNamespaceVar: GAME_MATCH_BATTLE_POD_NAMESPACE\n", "", "game-match: the service reads the cluster token"),
    ("deploy/helm/values/prod.example.yaml", "GAME_LOGIN_MODE: prod", "GAME_LOGIN_DEV_PASSWORD: prod", "GAME_LOGIN_DEV_PASSWORD looks like a secret"),
    ("deploy/helm/zones/zone-1.yaml", "zoneId: 1", "zoneId: 2", "zone-1.yaml: zoneId does not match"),
    ("deploy/helm/game-infra/values.yaml", "@sha256:6f81", "@sha256:0f81", "game-infra image redis differs"),
    ("deploy/helm/game-canary/values.schema.json", '"autoscale": false, ', "", "game-canary/values.schema.json must be the same file as"),
    ("deploy/helm/values/prod.example.yaml", "  game-login: {}", "  game-login: {env: {GAME_LOGIN_MOOD: prod}}", "nothing reads the variable GAME_LOGIN_MOOD"),
    ("game-login/src/main/java/com/game/login/compliance/NppaReporter.java", "!track.runsGlobalBackgroundWork()", "false", "NppaReporter.java: a periodic loop"),
]

problems = []
overrides = {}


def check(ok, message):
    if not ok:
        problems.append(message)


def text(path):
    return overrides.get(path) or path.read_text(encoding="utf-8")


def flatten(value, prefix=""):
    if isinstance(value, dict):
        for key, child in value.items():
            yield from flatten(child, f"{prefix}.{key}" if prefix else str(key))
    elif isinstance(value, list):
        for index, child in enumerate(value):
            yield from flatten(child, f"{prefix}[{index}]")
    else:
        yield prefix, "" if value is None else str(value)


@functools.lru_cache(None)
def config(module):
    """application.yaml 摊平成 键 → 原文（占位符不展开）。"""
    flat = {}
    for document in yaml.load_all(text(ROOT / module / "src/main/resources/application.yaml"), LOADER):
        flat.update(flatten(document or {}))
    return flat


@functools.lru_cache(None)
def java(module):
    """文件名 → 源码，只有 main；不同包里的同名文件接在一起。"""
    sources = collections.defaultdict(str)
    for path in sorted((ROOT / module / "src/main/java").rglob("*.java")):
        sources[path.name] += text(path)
    return sources


def relaxed(key):
    """一个配置键认的两种环境变量名：去掉横线，或横线换成下划线。"""
    upper = re.sub(r"\[(\d+)]", r".\1", key).upper().replace(".", "_")
    return {upper.replace("-", ""), upper.replace("-", "_")}


@functools.lru_cache(None)
def shared_landings():
    return set().union(*(java_landings(module) for module in SHARED))


@functools.lru_cache(None)
def java_landings(module):
    """代码里直接读的变量、@Value / @ConditionalOnProperty 里写的配置键对应的变量、随包资源文件里的占位符。"""
    names = set()
    for path in (ROOT / module / "src/main/resources").glob("*.*ml"):
        names.update(re.findall(r"\$\{([A-Z][A-Z0-9_]*)", text(path)))
    for source in java(module).values():
        names.update(re.findall(r'"(?:\$\{)?([A-Z][A-Z0-9_]{3,})["}:]', source))
        for key in re.findall(r'"(?:\$\{)?((?:game|spring|dubbo)\.[a-z0-9.-]+)', source):
            names |= relaxed(key)
    return names


@functools.lru_cache(None)
def landings(module):
    names = set(shared_landings()) | java_landings(module)
    for key, value in config(module).items():
        names |= relaxed(key)
        names.update(re.findall(r"\$\{([A-Z][A-Z0-9_]*)", value))
    return names


@functools.lru_cache(None)
def property_pattern(module):
    """能绑到 @ConfigurationProperties 字段上的变量名：前缀 + 字段，字段可以再套一层。"""
    source = "\n".join("\n".join(java(name).values()) for name in (module, "game-audit", "game-discovery"))
    prefixes = {next(iter(relaxed(prefix))) for prefix in re.findall(r'@ConfigurationProperties\((?:prefix\s*=\s*)?"([^"]+)"', source)}
    declared = {re.sub(r"(?<!^)([A-Z])", r"-\1", field) for field in re.findall(r"[\w>\]]\s+([a-z]\w*)\s*[,;)=]", source)}
    fields = "(?:%s)" % "|".join(sorted(set().union(*map(relaxed, declared))))
    return re.compile(f"(?:{'|'.join(sorted(prefixes))})_{fields}(?:_{fields})?")


def lands(module, name):
    # MANAGEMENT_* 是 Spring Boot 自己的配置键
    return name in landings(module) or name.startswith("MANAGEMENT_") or name == "JDK_JAVA_OPTIONS" \
        or property_pattern(module).fullmatch(name) is not None


def seconds(value):
    match = re.fullmatch(r"(\d+)(ms|s|m)", value)
    return int(match[1]) * {"ms": 0.001, "s": 1, "m": 60}[match[2]]


def number(value):
    """18101 或 ${SERVER_PORT:18112} 里的数。"""
    match = re.search(r"(\d+)}?$", value or "")
    return int(match[1]) if match else None


def facts():
    template = text(HELM / "game-lib/templates/_services.tpl")
    blocks = {name: yaml.load(body, LOADER) for name, body
              in re.findall(r'\{\{- define "game-lib\.(\w+)" -}}\n(.*?)\n\{\{- end -}}', template, re.S)}
    return {module: {**blocks["serviceDefaults"], **own} for module, own in blocks["services"].items()}


def check_modules(services):
    modules = re.findall(r"<module>([\w-]+)</module>", text(ROOT / "pom.xml"))
    bootable = {m for m in modules if "<goal>repackage</goal>" in text(ROOT / m / "pom.xml")}
    for module in sorted((bootable - TOOLS) ^ set(services)):
        check(False, f"{module}: " + ("has no entry in _services.tpl" if module in bootable else "is in _services.tpl but builds no service jar"))
    check(TOOLS <= bootable, f"TOOLS lists modules that no longer build a jar: {sorted(TOOLS - bootable)}")


def check_ports(module, svc):
    flat = config(module)
    management = flat.get("management.server.port")
    expected = {"managementPort": management or flat["server.port"], "rpcPort": flat.get("dubbo.protocol.port"),
                "httpPort": flat["server.port"] if management else svc.get("httpPort") and flat["server.port"]}
    for field, value in expected.items():
        check(svc.get(field) == number(str(value or "")), f"{module}.{field}: {svc.get(field)}, application.yaml says {value}")
    ports = dict(svc.get("nodePorts") or {}, **({"client": svc["clientPort"]} if svc.get("clientPort") else {}))
    declared = {port: key for (owner, port), key in NODE_PORT_KEYS.items() if owner == module}
    check(set(ports) == set(declared), f"{module}: node ports {sorted(ports)}, NODE_PORT_KEYS has {sorted(declared)}")
    for port, key in declared.items():
        check(ports.get(port) == number(flat.get(key)), f"{module}.{port}: {ports.get(port)}, {key} is {flat.get(key)}")


def check_shutdown(module, svc):
    """宽限期 ≥ Spring 单阶段上限 + Dubbo 停服等待，再加：无会话的加摘流量等待；有会话的加在 stop() 里同步做完的收尾；battle 加等房间打完的预算。"""
    has_sessions = svc.get("clientPort") or svc.get("nodePorts")
    needed = seconds(config(module).get("spring.lifecycle.timeout-per-shutdown-phase", "30s")) + DUBBO_SHUTDOWN_WAIT
    needed += NETTY_STOP + sum(seconds(config(module)[key]) for key in SYNCHRONOUS_STOP[module]) if has_sessions else PRE_STOP
    drain = (svc.get("env") or {}).get("GAME_BATTLE_PLANNED_DRAIN_BUDGET")
    if drain:
        needed += seconds(drain)
    grace = svc["terminationGracePeriodSeconds"]
    check(grace >= needed, f"{module}: terminationGracePeriodSeconds {grace} is shorter than the {needed:.0f}s the process may need to stop")


def service_secrets():
    """模块 → {键: 有没有条件}，解析 ServiceSecret.java。"""
    source = text(ROOT / "game-common/src/main/java/com/game/common/startup/ServiceSecret.java")
    uses = collections.defaultdict(dict)
    for key, arguments in re.findall(r"^    ([A-Z][A-Z0-9_]+)\(Kind\.\w+,([^;]*?)\)[,;]", source, re.M | re.S):
        for use in re.findall(r'"([^"]+)"', arguments):
            service, mark, _ = use.partition("?")
            uses["game-" + service][key] = bool(mark)
    return uses


def check_secrets(module, svc, wanted):
    listed = {key.rstrip("?"): key.endswith("?") for key in svc.get("secrets") or []}
    expected = {key: conditional for key, conditional in wanted.items() if key not in SLOT_PASSWORDS}
    for key in sorted(set(listed) | set(expected)):
        check(listed.get(key) == expected.get(key),
              f"{module}: secret {key} is {describe(listed.get(key))} in _services.tpl but {describe(expected.get(key))} in ServiceSecret.java")
    check(bool(SLOT_PASSWORDS & set(wanted)) == ("database" in svc["uses"]), f"{module}: 'database' in uses does not match ServiceSecret.java")


def describe(conditional):
    return {None: "missing", True: "optional", False: "required"}[conditional]


def default_variables(values):
    """给全部服务的变量，不要求每个服务都读。"""
    return {name for document in values for name in (document.get("serviceDefaults") or {}).get("env") or {}}


def check_variables(module, svc, values):
    literal = set(svc.get("env") or {})
    for document in values:
        for section in ("services", "canary"):
            literal |= set(((document.get(section) or {}).get(module) or {}).get("env") or {})
    addresses = {name for kind in ("peers", "singlePeers", "httpPeers", "hostPeers") for name in svc.get(kind) or {}}
    for name in sorted(literal | addresses | {svc[key] for key in ("clientHostVar", "clientPortVar", "podNamespaceVar") if key in svc}):
        check(lands(module, name), f"{module}: nothing reads the variable {name}")
    for name in sorted(literal):
        check(not SECRET_NAME.search(name), f"{module}: {name} looks like a secret, it must come from a Secret")


@functools.lru_cache(None)
def reference_keys(module):
    """每个 @DubboReference 的 url 读哪个配置键；写死地址的是 None。"""
    bodies = re.findall(r"@(?:[\w.]+\.)?DubboReference\s*\(((?:[^()]|\([^()]*\))*)\)", "\n".join(java(module).values()))
    return [match and match[1] for match in (re.search(r'url\s*=\s*"\$\{([\w.-]+)', body) for body in bodies)]


@functools.lru_cache(None)
def called_by_address(module):
    """不经 @DubboReference、拿着单个地址直连的提供方；gate 到 scene 是 Netty 链路。"""
    source = "\n".join(java(module).values())
    interfaces = set(re.findall(r"new\s+(?:[\w.]+\.)?NodeRpcClients<[^>]*>\(\s*(?:\"[^\"]*\"|\w+)\s*,\s*(?:[\w.]+\.)?(\w+)\.class", source))
    if re.search(r"new\s+(?:[\w.]+\.)?SceneAssetOpClients\(", source):
        interfaces.add("SceneAssetOpService")
    return {provider(interface) for interface in interfaces} | ({"game-scene"} if module == "game-gate" else set())


def check_calls(module, svc, services):
    """代码里真有的调用都要写进事实表：漏写 = 用着 127.0.0.1 的缺省地址，或者被网络策略挡住。"""
    peers = set(svc.get("peers") or {})
    annotated = set()
    for key in reference_keys(module):
        check(key, f"{module}: a @DubboReference has no configurable url")
        if key:
            variables = relaxed(key) | variables_of(module, key)
            annotated |= variables
            check(variables & peers, f"{module}: @DubboReference reads {key}, which no variable in peers sets")
    by_hand = {name: file for (owner, name), file in SET_URL.items() if owner == module}
    callers = {file for file, source in java(module).items() if re.search(r"new\s+(?:[\w.]+\.)?ReferenceConfig<", source)}
    check(callers == set(by_hand.values()), f"{module}: ReferenceConfig is built in {sorted(callers)}, SET_URL lists {sorted(by_hand.values())}")
    check(peers == peers & annotated | set(by_hand), f"{module}: peers is {sorted(peers)}, the code reads {sorted(peers & annotated | set(by_hand))}")
    for name in svc.get("singlePeers") or {}:
        check(name not in annotated, f"{module}: {name} feeds a @DubboReference, move it to peers")
    reached = set((svc.get("singlePeers") or {}).values()) | set((svc.get("hostPeers") or {}).values()) | set(svc.get("nodePeers") or {})
    called = called_by_address(module)
    check(called == reached, f"{module}: the code calls {sorted(called)} by address, _services.tpl says {sorted(reached)}")
    for kind in ("peers", "singlePeers", "hostPeers", "httpPeers"):
        for name, peer in (svc.get(kind) or {}).items():
            port = services.get(peer, {}).get("httpPort" if kind == "httpPeers" else "rpcPort")
            check(port, f"{module}.{kind}.{name}: {peer} has no such port")
            # application.yaml 的缺省地址用的就是被调模块的端口，拿它认出写错的模块
            local = {int(found) for key, raw in config(module).items() if name in relaxed(key) | variables_of(module, key)
                     for found in re.findall(r"//[\w.]+:(\d+)", raw)}
            check(local <= {port}, f"{module}.{kind}.{name}: {peer} listens on {port}, the default address uses {sorted(local)}")
    for peer, port in (svc.get("nodePeers") or {}).items():
        check(port == ("link" if module == "game-gate" else "rpc"), f"{module}.nodePeers.{peer}: unexpected port {port}")


def check_cluster_api(module, svc):
    """常驻进程要用 K8s 接口，chart 就得给它令牌和授权；部署期的工具（*.tools 包）另有自己的账号。"""
    calls = any("serviceaccount/token" in source for source in java(module).values() if not re.search(r"^package [\w.]+\.tools;", source, re.M))
    check(calls == ("podNamespaceVar" in svc), f"{module}: the service {'reads' if calls else 'does not read'} the cluster token, podNamespaceVar says otherwise")
    check(not calls or "database" in svc["uses"], f"{module}: only database workloads have a ServiceAccount to give the token of")


def check_canary_loops(services):
    """全服的后台工作只由稳定版做（主仓 docs/design/release-track-gray-canary.md §2.5）：能起试验副本的服务，每个循环都要看轨道，或写明为什么不用看。"""
    ungated = {file for module in {*services["game-gate"]["peers"].values(), "game-battle"} for file, source in java(module).items()
               if re.search(r"schedule(WithFixedDelay|AtFixedRate)\(|@Scheduled\b|new KafkaConsumer<", source)
               and not re.search(r"runsGlobalBackgroundWork|FleetLoops\.runHere|WorkShard", source)}
    for file in sorted(ungated - set(LOCAL_LOOPS)):
        check(False, f"{file}: a periodic loop or consumer that also runs on canary replicas; check ReleaseTrack.runsGlobalBackgroundWork, or say in LOCAL_LOOPS why it may")
    check(not set(LOCAL_LOOPS) - ungated, f"LOCAL_LOOPS lists files without such a loop: {sorted(set(LOCAL_LOOPS) - ungated)}")


def variables_of(module, key):
    return set(re.findall(r"\$\{([A-Z][A-Z0-9_]*)", config(module).get(key, "")))


@functools.lru_cache(None)
def implementers():
    """类型名 → 声明了 implements 它的服务模块。"""
    found = collections.defaultdict(set)
    for module in facts():
        for source in java(module).values():
            for clause in re.findall(r"\bimplements\s([^{]*)\{", source):
                for name in re.findall(r"\w+", clause):
                    found[name].add(module)
    return found


def provider(interface):
    modules = implementers()[interface]
    check(len(modules) == 1, f"{interface} is provided by {sorted(modules)}, expected one module")
    return min(modules, default=interface)


def check_infra():
    images = yaml.load(text(HELM / "game-infra/values.yaml"), LOADER)["images"]
    compose = "\n".join(text(path) for path in sorted((ROOT / "deploy/compose").glob("*.yaml")))
    for name, image in images.items():
        check(f"image: {image}\n" in compose, f"game-infra image {name} differs from deploy/compose: {image}")
    for path in sorted((HELM / "game-infra/files").iterdir()):
        check(text(path) == text(ROOT / "deploy/compose/tidb" / path.name), f"{path.relative_to(ROOT)} differs from deploy/compose/tidb/{path.name}")


def check_files():
    for name in ("values.yaml", "values.schema.json"):
        for chart in ("game-canary", "game-zone"):
            check(text(HELM / chart / name) == text(HELM / "game-platform" / name), f"{chart}/{name} must be the same file as game-platform/{name}")
    for path in sorted((HELM / "zones").glob("*.yaml")):
        check(path.name == f"zone-{yaml.load(text(path), LOADER)['zoneId']}.yaml", f"zones/{path.name}: zoneId does not match the file name")
    templates = "\n".join(text(path) for path in sorted((HELM / "game-lib/templates").iterdir()))
    command = java("game-data")["DatabaseDeployCommand.java"]
    code = re.search(r"GRANT_CONSUMED_EXIT_CODE = (\d+)", command)[1]
    check(f"exit {code}\n" in templates, f"the entrypoint does not exit with GRANT_CONSUMED_EXIT_CODE {code}")
    label, value = re.search(r'WRITER_POD_LABEL = "([^=]+)=(\w+)"', command).groups()
    check(f'{label}: "{value}"' in templates, f"writer pods do not carry the label {label}={value}")
    check('".consumed"' in java("game-common")["WriterAuthority.java"], "WriterAuthority no longer writes *.consumed markers")
    check('preStop: {exec: {command: [sleep, "%d"]}}' % PRE_STOP in templates, f"preStop no longer sleeps {PRE_STOP}s, update PRE_STOP")


def environment_files():
    return [yaml.load(text(path), LOADER) or {} for folder in ("values", "zones") for path in sorted((HELM / folder).glob("*.yaml"))]


def static_checks():
    services = facts()
    secrets = service_secrets()
    values = environment_files()
    check_modules(services)
    for module, svc in services.items():
        if not (ROOT / module).is_dir():
            continue
        check_ports(module, svc)
        check_shutdown(module, svc)
        check_secrets(module, svc, secrets[module])
        check_variables(module, svc, values)
        check_calls(module, svc, services)
        check_cluster_api(module, svc)
    check(number(config("game-match")["game.match.rank-publisher.port"]) == services["game-rank"]["rpcPort"],
          "game-match and game-rank disagree on the rank port")
    for name in sorted(default_variables(values)):
        check(any(lands(module, name) for module in services), f"serviceDefaults: nothing reads the variable {name}")
        check(not SECRET_NAME.search(name), f"serviceDefaults: {name} looks like a secret, it must come from a Secret")
    check_canary_loops(services)
    check_infra()
    check_files()
    return services


def pods(documents):
    """(对象名, Pod 模板, 是不是常驻服务)。"""
    for d in documents:
        if d["kind"] in ("StatefulSet", "Job"):
            yield d["metadata"]["name"], d["spec"]["template"], d["kind"] == "StatefulSet"
        elif d["kind"] == "CronJob":
            yield d["metadata"]["name"], d["spec"]["jobTemplate"]["spec"]["template"], False


def check_pod(name, template, objects):
    spec = template["spec"]
    check(spec.get("enableServiceLinks") is False, f"{name}: enableServiceLinks must be false")
    check(spec["securityContext"].get("runAsNonRoot") is True, f"{name}: runAsNonRoot is missing")
    account = spec.get("serviceAccountName")
    check(account is None or ("ServiceAccount", account) in objects, f"{name}: ServiceAccount {account} is not rendered")
    volumes = {volume["name"]: volume for volume in spec.get("volumes", [])}
    for volume in volumes.values():
        config_map = (volume.get("configMap") or {}).get("name")
        check(config_map in (None, "kube-root-ca.crt") or ("ConfigMap", config_map) in objects, f"{name}: ConfigMap {config_map} is not rendered")
    commands = dict(re.findall(r'"([a-z-]+)", Set\.of\(([^)]*)\)', java("game-data")["DatabaseDeployCommand.java"]))
    for container in spec.get("initContainers", []) + spec["containers"]:
        where = f"{name}/{container['name']}"
        check(re.search(r"@sha256:[0-9a-f]{64}$|:(?!latest$)[\w.-]+$", container["image"]), f"{where}: image {container['image']} is not pinned")
        check(container["resources"].get("limits", {}).get("memory"), f"{where}: no memory limit")
        security = container.get("securityContext") or {}
        check(security.get("readOnlyRootFilesystem") is True and security.get("allowPrivilegeEscalation") is False
              and security.get("capabilities") == {"drop": ["ALL"]}, f"{where}: container securityContext is not locked down")
        for mount in container.get("volumeMounts", []):
            check(mount["name"] in volumes, f"{where}: volume {mount['name']} does not exist")
        variables = collections.Counter(variable["name"] for variable in container.get("env", []))
        check(max(variables.values(), default=1) == 1, f"{where}: a variable is set twice")
        for variable in container.get("env", []):
            check("value" not in variable or not SECRET_NAME.search(variable["name"]), f"{where}: {variable['name']} has a literal value")
        words = " ".join(container.get("command", []) + container.get("args", []))
        call = re.search(r"DatabaseDeployCommand\s+([\w-]+)(.*)", words, re.S)
        if call:
            options = set(re.findall(r'"(--[\w-]+)"', commands.get(call[1], '"--no-such-command"')))
            check(set(re.findall(r"--[\w-]+", call[2])) == options, f"{where}: wrong options for {call[1]}, it takes {sorted(options)}")


def memory_fits(options, limit):
    """堆与堆外都写了上限，而且给 JVM 其余部分至少留 256 MiB。"""
    caps = re.findall(r"-(?:Xmx|XX:MaxDirectMemorySize=)(\d+)m\b", options)
    mebibytes = int(limit[:-2]) * {"Mi": 1, "Gi": 1024}[limit[-2:]]
    return len(caps) == 2 and sum(map(int, caps)) + 256 <= mebibytes


def check_service_container(name, template, ports_by_service, services):
    """常驻服务的主容器：变量都有人读，写着本机地址的配置都被盖掉，被调服务的地址真存在。"""
    module = template["metadata"]["labels"]["app.kubernetes.io/name"]
    advertised = services[module].get("nodePorts") or services[module].get("clientPort")
    container = template["spec"]["containers"][0]
    script = " ".join(container.get("args", []))
    exported = set(re.findall(r"[A-Z][A-Z0-9_]+", " ".join(re.findall(r"^\s*export ([A-Z][^=\n]*)", script, re.M))))
    values = {variable["name"]: variable.get("value", "") for variable in container["env"]}
    from_secrets = {variable["name"] for variable in container["env"] if "secretKeyRef" in variable.get("valueFrom", {})}
    check(memory_fits(values["JDK_JAVA_OPTIONS"], container["resources"]["limits"]["memory"]), f"{name}: heap and direct memory do not fit into the memory limit")
    # 秘密已经逐个对过 ServiceSecret；它们有的在代码里是按前缀拼出来读的
    for variable in (exported | set(values)) - from_secrets - default_variables(environment_files()):
        used_by_chart = re.search(r"\$[({]?" + variable + r"\b", script + " " + " ".join(values.values()))
        check(lands(module, variable) or used_by_chart, f"{name}: nothing reads the variable {variable}")
    local = {key: raw for key, raw in config(module).items() if "127.0.0.1" in raw}
    for source in java(module).values():
        for key, raw in re.findall(r'"\$\{([a-z][\w.-]+):([^}"]*127\.0\.0\.1[^}"]*)}', source):
            if key not in config(module):
                local[key] = raw
    for key, raw in local.items():
        # 通告地址都从 game.advertise-host 带出来；只经 Service 被调用的提供方不用通告，监听的本来就是全部网卡
        if "${game.advertise-host:" in raw or key == "game.advertise-host" and not advertised:
            continue
        check((relaxed(key) | variables_of(module, key)) & (exported | set(values)), f"{name}: {key} keeps its local default {raw}")
    for variable, value in values.items():
        for host, port in re.findall(r"(?:tri|http)://(game-[\w-]+):(\d+)", value):
            check(int(port) in ports_by_service.get(host, ()), f"{name}: {variable} points at {host}:{port}, which no Service exposes")
    declared = {port["name"] for port in container["ports"]}
    for probe in ("startupProbe", "livenessProbe", "readinessProbe"):
        check(container[probe]["httpGet"]["port"] in declared, f"{name}: {probe} uses an unknown port")
    return declared


@functools.lru_cache(None)
def release_track_names():
    """(进程读的变量名, 地址里的参数名)。"""
    source = java("game-common")["ReleaseTrack.java"]
    return [re.search(rf'String {name} = "([^"]+)"', source)[1] for name in ("ENV_NAME", "URL_PARAM_KEY")]


def check_tracks(documents, services):
    """试验副本只接灰度区玩家的请求，靠三处对得上：进程自己报的轨道、Service 选得中谁、谁的地址表里有它。任何一处错了，稳定版的玩家就会用上新版本。"""
    variable, parameter = release_track_names()
    canaries, gates = {}, []
    for d in documents:
        if d["kind"] != "StatefulSet":
            continue
        name, template = d["metadata"]["name"], d["spec"]["template"]
        labels = template["metadata"]["labels"]
        module = labels["app.kubernetes.io/name"]
        values = {entry["name"]: entry.get("value", "") for entry in template["spec"]["containers"][0]["env"]}
        track = values.get(variable, "stable")
        check("game/zone" in labels or labels.get("game/track") == track, f"{name}: labelled {labels.get('game/track')} but runs as {track}")
        if labels.get("game/track") == "canary":
            canaries[name] = (module, d["spec"]["replicas"])
        listed = {address for value in values.values() for address in value.split(";") if re.match(r"tri://.*(-canary-|\?)", address)}
        for address in sorted(listed):
            check(("-canary-" in address) == address.endswith(f"?{parameter}=canary"), f"{name}: {address} and its {parameter} parameter disagree")
        if module == "game-gate" and track == "canary":
            gates.append((name, listed))
        else:
            check(not listed, f"{name}: lists canary replicas, only the gates of canary zones may")
    called = set(services["game-gate"]["peers"].values())
    for name, listed in gates:
        for workload, (module, replicas) in canaries.items():
            missing = [ordinal for ordinal in range(replicas) if not any(f"//{workload}-{ordinal}:" in address for address in listed)]
            check(module not in called or not missing, f"{name}: does not list {workload} replicas {missing}")


def rendered_checks(files, services):
    documents = [d for file in files for d in yaml.load_all(text(pathlib.Path(file)), LOADER) if d]
    counts = collections.Counter((d["kind"], d["metadata"]["name"]) for d in documents)
    for (kind, name), count in counts.items():
        check(count == 1, f"{kind} {name} is rendered {count} times")
        # Secret 也在此列：秘密由 game-ops 单独建，chart 不渲染
        check(kind in KINDS, f"{kind} {name}: unexpected kind, nothing here checks it")
    ports_by_service = {d["metadata"]["name"]: {port["port"] for port in d["spec"]["ports"]} for d in documents if d["kind"] == "Service"}
    workloads = {}
    for name, template, long_running in pods(documents):
        check_pod(name, template, counts)
        if long_running:
            workloads[name] = (template["metadata"]["labels"], check_service_container(name, template, ports_by_service, services))
    for d in documents:
        kind, name, spec = d["kind"], d["metadata"]["name"], d.get("spec") or {}
        if kind == "StatefulSet":
            check(("PodDisruptionBudget", name) in counts, f"{name}: no PodDisruptionBudget")
            check(spec["serviceName"] in ports_by_service, f"{name}: Service {spec['serviceName']} is not rendered")
            check(("replicas" in spec) != (("HorizontalPodAutoscaler", name) in counts), f"{name}: exactly one of replicas and an autoscaler must be set")
            check(("NetworkPolicy", spec["template"]["metadata"]["labels"]["app.kubernetes.io/name"]) in counts, f"{name}: no NetworkPolicy")
        elif kind == "Service":
            selector = {key: value for key, value in spec["selector"].items() if key != "statefulset.kubernetes.io/pod-name"}
            matched = [declared for labels, declared in workloads.values() if selector.items() <= labels.items()]
            check(len(matched) == 1, f"Service {name} selects {len(matched)} workloads")
            # 只有玩家要连回正在排空的 gate 与 battle；别的服务没就绪就不该收到请求，例如还没有词库的 content-guard
            check(not spec.get("publishNotReadyAddresses") or [port["name"] for port in spec["ports"]] == ["client"],
                  f"Service {name}: sends requests to replicas that are not ready")
            for port in spec["ports"]:
                check(matched and port["targetPort"] in matched[0], f"Service {name}: target port {port['targetPort']} does not exist")
    check(("NetworkPolicy", "game-default-deny") in counts, "the default deny NetworkPolicy is not rendered")
    check_tracks(documents, services)
    return len(workloads)


def self_test():
    services = static_checks()
    baseline = len(problems)
    for file, original, broken, expected in SABOTAGE:
        path = ROOT / file
        content = path.read_text(encoding="utf-8")
        assert content.count(original) == 1, f"SABOTAGE is out of date: {original!r} occurs {content.count(original)} times in {file}"
        del problems[baseline:]
        overrides[path] = content.replace(original, broken)
        if path.suffix == ".java":
            java.cache_clear()
        static_checks()
        overrides.clear()
        if path.suffix == ".java":
            java.cache_clear()
        assert any(expected in problem for problem in problems[baseline:]), f"not reported: {expected}"
    self_test_tracks(services)
    assert memory_fits("-Xmx576m -XX:MaxDirectMemorySize=128m -XX:+UseG1GC", "1Gi")
    assert not memory_fits("-Xmx576m -XX:MaxDirectMemorySize=256m", "1Gi") and not memory_fits("-XX:MaxRAMPercentage=60", "1Gi")
    print(f"ok: all {len(SABOTAGE)} planted mistakes were reported")
    return 0


def self_test_tracks(services):
    def workload(name, module, labels, track=None, addresses=None):
        variables = {"MMORPG_RELEASE_TRACK": track, "GAME_DUBBO_LOGINURL": addresses}
        return {"kind": "StatefulSet", "metadata": {"name": name}, "spec": {"replicas": 1, "template": {
            "metadata": {"labels": {"app.kubernetes.io/name": module, **labels}},
            "spec": {"containers": [{"env": [{"name": key, "value": value} for key, value in variables.items() if value]}]}}}}

    stable, both = "tri://game-login-0:1", "tri://game-login-0:1;tri://game-login-canary-0:1?release.track=canary"
    for gate_track, addresses, canary_track, expected in [
            ("canary", both, "canary", None),
            (None, stable, "canary", None),
            (None, both, "canary", "game-gate-z1: lists canary replicas"),
            ("canary", stable, "canary", "game-gate-z1: does not list game-login-canary replicas [0]"),
            ("canary", both.partition("?")[0], "canary", "release.track parameter disagree"),
            ("canary", both, None, "game-login-canary: labelled canary but runs as stable")]:
        del problems[:]
        check_tracks([workload("game-login", "game-login", {"game/track": "stable"}),
                      workload("game-login-canary", "game-login", {"game/track": "canary"}, canary_track),
                      workload("game-gate-z1", "game-gate", {"game/zone": "1"}, gate_track, addresses)], services)
        assert any(expected in problem for problem in problems) if expected else not problems, (expected, problems)


def main():
    parser = argparse.ArgumentParser(description="Check deploy/helm against the code and the compose stack.")
    parser.add_argument("--rendered", nargs="+", metavar="FILE", help="also check the output of helm template for game-platform and every game-zone")
    parser.add_argument("--self-test", action="store_true", help="break the inputs one by one and make sure every mistake is reported")
    options = parser.parse_args()
    if options.self_test:
        return self_test()
    services = static_checks()
    workloads = rendered_checks(options.rendered, services) if options.rendered else 0
    for problem in problems:
        print(f"error: {problem}")
    print(f"{'failed' if problems else 'ok'}: {len(problems)} problem(s), {len(services)} services" + (f", {workloads} rendered workloads" if workloads else ""))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
