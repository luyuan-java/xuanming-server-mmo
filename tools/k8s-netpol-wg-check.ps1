<#
.SYNOPSIS
预发 / 生产部署前与部署后门禁脚本（对齐主仓 gate-online-identity.md §10.2~§10.4）：
1. 逐节点核对 Pod 间 WireGuard 加密公钥注解（Calico `projectcalico.org/WireguardPublicKey` 或 Cilium `network.cilium.io/wg-pub-key`），任一节点缺失直接拒签；
2. 核对目标命名空间有默认拒绝与 game-login 的 NetworkPolicy（deploy/helm/game-platform 渲染）；
3. 可选开启 `-ProbeLive`：从别的命名空间实测，放行的网关端口连得上、没放行的 Dubbo 端口连不上。
#>
param(
    # 必须写明查哪个集群，不用 kubectl 当前选中的那个
    [Parameter(Mandatory = $true)]
    [string]$Context,
    [Parameter(Mandatory = $true)]
    [string]$Namespace,
    [ValidateSet("auto", "calico", "cilium")]
    [string]$Cni = "auto",
    [switch]$ProbeLive
)

$ErrorActionPreference = "Stop"

Write-Host "[1/3] 逐节点核对 Pod 间 WireGuard 公钥注解 (CNI=$Cni)..."
$nodesJson = kubectl --context $Context get nodes -o json | ConvertFrom-Json
if (-not $nodesJson.items -or $nodesJson.items.Count -eq 0) {
    throw "未读到任何 Kubernetes Node，拒绝放行部署"
}

$missingWg = @()
foreach ($node in $nodesJson.items) {
    $name = $node.metadata.name
    $ann = $node.metadata.annotations
    $calicoKey = if ($ann) { $ann.'projectcalico.org/WireguardPublicKey' } else { $null }
    $ciliumKey = if ($ann) { $ann.'network.cilium.io/wg-pub-key' } else { $null }
    if (-not $ciliumKey -and ($Cni -eq "auto" -or $Cni -eq "cilium")) {
        $cn = kubectl --context $Context get ciliumnode $name -o json 2>$null | ConvertFrom-Json
        if ($cn -and $cn.metadata -and $cn.metadata.annotations) {
            $ciliumKey = $cn.metadata.annotations.'network.cilium.io/wg-pub-key'
        }
    }
    $ok = switch ($Cni) {
        "calico" { -not [string]::IsNullOrWhiteSpace($calicoKey) }
        "cilium" { -not [string]::IsNullOrWhiteSpace($ciliumKey) }
        default  { -not [string]::IsNullOrWhiteSpace($calicoKey) -or -not [string]::IsNullOrWhiteSpace($ciliumKey) }
    }
    if (-not $ok) {
        $missingWg += $name
    }
}
if ($missingWg.Count -gt 0) {
    throw "以下节点缺少 WireGuard 公钥注解（可能内核不支持或未启用透明加密），拒绝部署: $($missingWg -join ', ')"
}
Write-Host "PASS: 全部 $($nodesJson.items.Count) 个节点均已激活 WireGuard 加密公钥。"

Write-Host "[2/3] 核对命名空间 $Namespace 的 NetworkPolicy..."
foreach ($np in @("game-default-deny", "game-login")) {
    kubectl --context $Context -n $Namespace get networkpolicy $np | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "缺少必需 NetworkPolicy: $np (namespace=$Namespace)"
    }
}
Write-Host "PASS: NetworkPolicy 已就绪。"

if ($ProbeLive) {
    Write-Host "[3/3] 实测命名空间之外的 Pod 连不上 game-login:20881..."
    $probePod = "netpol-probe-$(Get-Random)"
    # 先要连得上放行的端口：否则探针自己没起来也会被当成「拦住了」
    kubectl --context $Context -n default run $probePod --rm -i --restart=Never --image=busybox:1.36 -- sh -c "nc -z -w 5 game-gateway.$Namespace 18081 && ! nc -z -w 5 game-login.$Namespace 20881"
    if ($LASTEXITCODE -ne 0) {
        throw "探针没有跑通，或者连上了不该连上的 game-login:20881：检查 CNI 是否执行 NetworkPolicy"
    }
    Write-Host "PASS: 命名空间之外的 Pod 连不上 game-login:20881。"
}
