# dubbo32-fix-goaway-agent Deployment 注入指南

通过 Kubernetes Deployment 配置注入 `dubbo32-fix-goaway-agent-1.0.0.jar`，**无需重新编译业务镜像**即可修复 Dubbo 3.2.10 的 HTTP/2 GOAWAY 优雅迁移问题。

---

## 1. Agent 简介

`dubbo32-fix-goaway-agent` 是基于 ByteBuddy 的 Java Agent，以字节码注入方式对运行中的 Dubbo **3.2.10** 应用热打补丁，无需重新编译或重启。

**解决的问题**：网关（Istio/Envoy、Higress、Nginx）因 `max_requests_per_connection`、`idle_timeout` 或热重启 drain 向 Dubbo Consumer 发送 HTTP/2 `GOAWAY` 帧时，原始代码会立即置空 channel 并调度重连，重连完成前的空窗导致 `No provider available`；同时 GOAWAY 会广播到每个活跃 stream，原始 `ctx.close()` 把在途请求一并打断。并发越高受影响越严重，是 Istio 场景下故障被放大的主因。

**修复方案**：收到 GOAWAY 后保持旧 channel 存活，延迟 200ms 在专用线程建新连接，就绪后原子交换，旧 channel 保留一个 grace period（默认 30s）让在途请求跑完再关闭，全程零失败窗口；迁移期间新请求在 `getNettyChannel()` 等待新连接就绪，不会拿到正在 drain 的旧 channel；stream 级别不再强制 `ctx.close()`，在途请求可跑完。Agent 共注入 6 个补丁点（连接级迁移、原子交换+延迟关闭、新请求等待、`doClose` 幂等、`doConnect` 并发去重、stream 级保护），详见项目 `README.md` 技术实现原理。对应官方修复 [apache/dubbo#16345](https://github.com/apache/dubbo/pull/16345)。

---

## 2. Agent 镜像说明（重要）

示例使用的 `nicolelihui/demo-dubbo-agent:v0.2` 是一个**极简镜像**，定义如下：

```dockerfile
FROM alpine:3.19
COPY dubbo32-fix-goaway-agent-1.0.0.jar /agent/dubbo32-fix-goaway-agent-1.0.0.jar
```

需要特别注意：

- **只携带 JAR，不运行任何服务**。它不是 sidecar 代理，业务运行期间不会驻留进程，不占 CPU/内存。
- **仅作为 initContainer 的镜像源**：initContainer 启动后执行一次 `cp` 把 JAR 拷到共享卷，随即退出。业务容器只从共享卷只读读取该 JAR，**从不运行这个镜像**。
- **JAR 在镜像内路径**：`/agent/dubbo32-fix-goaway-agent-1.0.0.jar`。initContainer 的 `cp` 源路径必须与此一致。
- **解耦发布**：agent 升级只需更新该镜像 tag 并滚动重启，业务镜像完全不动。
- **自建镜像**：若用私有 registry，按上面 Dockerfile 构建即可（先 `mvn clean package` 得到 JAR），然后将 Deployment 中 initContainer 的 `image` 替换为自己的地址。

---

## 3. 注入原理

采用 **initContainer + emptyDir + JAVA_TOOL_OPTIONS** 三段式，业务镜像零改动：

```
initContainer(copy-agent) ──cp JAR──► emptyDir(/opt/agent) ──只读挂载──► 业务容器
                                                                  ▲
                              JAVA_TOOL_OPTIONS=-javaagent:/opt/agent/...jar
```

- initContainer 从 agent 镜像把 JAR 复制到共享卷，业务容器启动前完成；
- emptyDir 在 Pod 生命周期内共享，Pod 删除即释放；
- `JAVA_TOOL_OPTIONS` 被 JVM 自动读取，等价于 `java -javaagent:...`，无需改启动脚本。

---

## 4. 完整 Deployment 示例

### Provider

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: dubbo-provider-with-agent
  namespace: dubbo-demo
spec:
  replicas: 2
  selector:
    matchLabels:
      app: dubbo-provider-with-agent
  template:
    metadata:
      labels:
        app: dubbo-provider-with-agent
      annotations:
        sidecar.istio.io/inject: "true"        # 可选
    spec:
      initContainers:
      - name: copy-agent
        image: nicolelihui/demo-dubbo-agent:v0.2
        imagePullPolicy: IfNotPresent
        command: ["cp", "/agent/dubbo32-fix-goaway-agent-1.0.0.jar", "/opt/agent/"]
        volumeMounts:
        - name: agent-volume
          mountPath: /opt/agent
      containers:
      - name: provider
        image: nicolelihui/demo-dubbo:v0.2
        imagePullPolicy: IfNotPresent
        args: ["provider"]
        env:
        - name: JAVA_TOOL_OPTIONS
          value: "-javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar"
        volumeMounts:
        - name: agent-volume
          mountPath: /opt/agent
          readOnly: true
      volumes:
      - name: agent-volume
        emptyDir: {}
```

### Consumer

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: dubbo-consumer-with-agent
  namespace: dubbo-demo
spec:
  replicas: 1
  selector:
    matchLabels:
      app: dubbo-consumer-with-agent
  template:
    metadata:
      labels:
        app: dubbo-consumer-with-agent
      annotations:
        sidecar.istio.io/inject: "true"        # 可选
    spec:
      initContainers:
      - name: copy-agent
        image: nicolelihui/demo-dubbo-agent:v0.2
        imagePullPolicy: IfNotPresent
        command: ["cp", "/agent/dubbo32-fix-goaway-agent-1.0.0.jar", "/opt/agent/"]
        volumeMounts:
        - name: agent-volume
          mountPath: /opt/agent
      containers:
      - name: consumer
        image: nicolelihui/demo-dubbo:v0.2
        imagePullPolicy: IfNotPresent
        args: ["consumer"]
        env:
        - name: JAVA_TOOL_OPTIONS
          value: "-javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar"
        volumeMounts:
        - name: agent-volume
          mountPath: /opt/agent
          readOnly: true
      volumes:
      - name: agent-volume
        emptyDir: {}
```

> GOAWAY 问题主要发生在 Consumer 出站连接。Provider 侧挂载 agent 用于 mesh 全链路对称部署，建议成对启用。

---

## 5. 改造现有 Deployment（最小改动清单）

只需在 Pod template 中新增四处：

| 步骤 | 改动位置 | 内容 |
|------|----------|------|
| 1 | `initContainers` | 新增 `copy-agent`，从 agent 镜像 `cp` JAR 到 `/opt/agent/` |
| 2 | `volumes` | 新增 `agent-volume`（`emptyDir: {}`） |
| 3 | 业务容器 `volumeMounts` | 挂载 `agent-volume` 到 `/opt/agent`，`readOnly: true` |
| 4 | 业务容器 `env` | 新增 `JAVA_TOOL_OPTIONS` = `-javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar` |

应用后滚动重启：

```bash
kubectl -n <namespace> rollout restart deployment/<your-deployment>
```

> **注意**：若业务容器已设置 `JAVA_TOOL_OPTIONS`，需将 `-javaagent:...` 追加到现有值末尾，不要覆盖。

---

## 6. 配置项（可选）

以下参数通过 JVM `-D` 系统属性配置，追加到 `JAVA_TOOL_OPTIONS` 即可，无需重新编译 agent：

| 属性 | 默认值 | 说明 |
|------|--------|------|
| `dubbo.agent.goaway.migration.delay.ms` | `200` | 收到 GOAWAY 后延迟多久开始建立新连接 |
| `dubbo.agent.goaway.migration.retry.delay.ms` | `1000` | 第一次建连失败后延迟多久重试 |
| `dubbo.agent.goaway.drain.timeout.ms` | `30000` | 迁移完成后旧 channel 保留多久再关闭，让在途请求跑完 |
| `dubbo.agent.goaway.migration.await.timeout.ms` | `= connect.timeout`（默认 `3000`） | 迁移期间新请求等待新连接就绪的最长时间 |

```yaml
env:
- name: JAVA_TOOL_OPTIONS
  value: >-
    -javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar
    -Ddubbo.agent.goaway.migration.delay.ms=100
    -Ddubbo.agent.goaway.migration.retry.delay.ms=500
    -Ddubbo.agent.goaway.drain.timeout.ms=15000
```

---

## 7. 注意事项

- **适用版本**：仅针对 Dubbo **3.2.10**，其他版本类结构可能不同。
- **正式修复**：条件允许时建议升级到包含 [#16345](https://github.com/apache/dubbo/pull/16345) 的正式版本，覆盖面更全。
- **性能影响**：字节码注入只在 JVM 启动时发生一次，运行时无额外开销。
- **JAVA_TOOL_OPTIONS 覆盖风险**：K8s `env` 会整体覆盖而非追加镜像中 `ENV` 设的同名变量，需手动合并原有 JVM 参数。
