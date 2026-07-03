# Dubbo Example — Istio GOAWAY 对照实验

Dubbo **3.2.10** + Triple (HTTP/2) + Istio sidecar，**无注册中心**，Consumer 直连 Provider K8s Service。

两组完整对照栈（Provider + Consumer 成对，agent 状态一致）：

| 栈 | Provider | Consumer | Agent |
|----|----------|----------|-------|
| 对照组 | `dubbo-provider-no-agent` | `dubbo-consumer-no-agent` | 均无 |
| 实验组 | `dubbo-provider-with-agent` | `dubbo-consumer-with-agent` | 均有 |

> **说明**：GOAWAY 问题主要出在 Consumer **出站**连接收到 sidecar GOAWAY 时（`NettyConnectionHandler.onGoAway`）。
> Provider 侧挂载 agent 用于 mesh 全链路对称部署；对照实验时建议 Provider / Consumer 成对切换 agent。

---

## 1. 构建并推送镜像（buildx 多架构）

```bash
cd dubbo-example

# provider + consumer 打包为同一镜像 demo-dubbo
make all
make image VERSION=v0.1

# agent 单独构建
make image-agent VERSION_AGENT=v0.1
```

---

## 2. 部署到 K8s

```bash
kubectl apply -f k8s/
```

部署清单：

```
k8s/00-namespace.yaml
k8s/01-provider-no-agent.yaml       # 对照 provider × 2
k8s/02-provider-with-agent.yaml     # 实验 provider × 2（含 agent）
k8s/03-consumer-no-agent.yaml       # 对照 consumer → provider-no-agent
k8s/04-consumer-with-agent.yaml     # 实验 consumer → provider-with-agent（含 agent）
k8s/05-envoyfilter-goaway-trigger.yaml           # 可选（legacy，无效）
k8s/06-destinationrule-goaway-trigger.yaml       # 可选（仅 sidecar 间上游，不传 GOAWAY 给 Dubbo）
k8s/07-envoyfilter-goaway-consumer-outbound.yaml # 可选（推荐，直接对 Dubbo 发 GOAWAY）
```

服务发现：`registry.address=N/A`，Consumer 通过环境变量 `DUBBO_PROVIDER_URL` 直连：

```
tri://dubbo-provider-no-agent.dubbo-demo.svc.cluster.local:50051
tri://dubbo-provider-with-agent.dubbo-demo.svc.cluster.local:50051
```

---

## 3. 触发 GOAWAY

### 为什么 DR 单独不够？

Istio sidecar 会**终结** Dubbo 的 HTTP/2，再向上游 Provider sidecar 建独立连接：

```
Dubbo 应用 ──HTTP/2──► Consumer sidecar ──HTTP/2──► Provider sidecar ──► Provider
              连接 A（Dubbo 感知）          连接 B（DR 作用于此）
```

`DestinationRule` 只轮换连接 B，sidecar 对 Dubbo 静默建上游新连接，**连接 A 收不到 GOAWAY**。
必须在 Consumer sidecar 面向 Dubbo 的 outbound listener `:50051` 上配置 `max_requests_per_connection`。

### 操作步骤

先确认 baseline 正常：

```bash
kubectl -n dubbo-demo logs -f deployment/dubbo-consumer-no-agent -c consumer --tail=10
```

apply EnvoyFilter 并更新 consumer（含 `CONSUMER_SCHEDULE_DELAY=200` 提高命中率）：

```bash
kubectl apply -f k8s/03-consumer-no-agent.yaml
kubectl apply -f k8s/07-envoyfilter-goaway-consumer-outbound.yaml
kubectl -n dubbo-demo rollout restart deployment/dubbo-consumer-no-agent
```

约 1–2s 后观察；对照组应出现间歇性 `No provider available`，实验组应看到 agent 日志且请求仍成功。

验证 EnvoyFilter 是否打到 Dubbo 侧 HCM：

```bash
POD=$(kubectl -n dubbo-demo get pod -l app=dubbo-consumer-no-agent -o jsonpath='{.items[0].metadata.name}')
istioctl proxy-config listener "$POD" -n dubbo-demo --port 50051 -o json \
  | jq '.[0].filterChains[0].filters[] | select(.name=="envoy.filters.network.http_connection_manager") | .typedConfig.commonHttpProtocolOptions'
```

预期含 `"maxRequestsPerConnection": 5`。

### 可选：DR / Provider 重启

`06-destinationrule-goaway-trigger.yaml` 可叠加用于 sidecar 间连接轮换，但**不能单独复现** Dubbo GOAWAY bug。

```bash
kubectl apply -f k8s/06-destinationrule-goaway-trigger.yaml
kubectl -n dubbo-demo rollout restart deployment/dubbo-provider-no-agent
```

---

## 4. 观察对照结果

```bash
kubectl -n dubbo-demo logs -f deployment/dubbo-consumer-no-agent -c consumer
kubectl -n dubbo-demo logs -f deployment/dubbo-consumer-with-agent -c consumer
```

```bash
kubectl -n dubbo-demo port-forward svc/dubbo-consumer-no-agent 8080:8080 &
kubectl -n dubbo-demo port-forward svc/dubbo-consumer-with-agent 8081:8080 &
```

**对照组（无 agent）预期：**

```
[no-agent][scheduled] get failed: No provider available ...
```

**实验组（有 agent）预期：**

```
[GoAwayFixAgent] GOAWAY received on ... scheduling graceful migration in 200ms
[with-agent][scheduled] get => tick-...=...
```

---

## 5. 清理

```bash
kubectl delete -f k8s/ --ignore-not-found=true
```

---

## 镜像说明

| 镜像 | 默认 tag | 说明 |
|------|----------|------|
| `nicolelihui/demo-dubbo:<VERSION>` | `v0.1` | provider + consumer 合一，K8s 通过 `args: ["provider"]` / `args: ["consumer"]` 切换 |
| `nicolelihui/demo-dubbo-agent:<VERSION_AGENT>` | `v0.1` | agent 独立镜像 |

agent 是否挂载由 K8s Deployment 配置决定。

## 6. kind 本地快速验证（可选）

若已有 kind 集群（下例集群名为 `nicole-dubbo-t1`），可跳过步骤 1 的构建，直接拉取现成镜像 load 进集群验证：

```bash
VERSION=v0.1
docker pull nicolelihui/demo-dubbo:$VERSION
kind load docker-image nicolelihui/demo-dubbo:$VERSION --name nicole-dubbo-t1

VERSION_AGENT=v0.2
docker pull nicolelihui/demo-dubbo-agent:$VERSION_AGENT
kind load docker-image nicolelihui/demo-dubbo-agent:$VERSION_AGENT --name nicole-dubbo-t1

kubectl apply -f k8s/02-provider-with-agent.yaml
kubectl apply -f k8s/04-consumer-with-agent.yaml
```

另开一个终端，将 consumer 端口转发到本地 `65483`：

```bash
kubectl -n dubbo-demo port-forward svc/dubbo-consumer-with-agent 65483:8080
```

持续请求，观察成功率：

```bash
success=0; fail=0
while true; do
  code=$(curl -s -o /dev/null -w "%{http_code}" http://localhost:65483/get/test-key)
  if [ "$code" = "200" ]; then
    success=$((success+1))
  else
    fail=$((fail+1))
  fi
  echo "success=$success fail=$fail http=$code"
  sleep 1
done
```
