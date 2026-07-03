# dubbo32-fix-goaway-agent

Java Agent (ByteBuddy) — 将 HTTP/2 GOAWAY 优雅迁移修复（[apache/dubbo#16345](https://github.com/apache/dubbo/pull/16345)）
以字节码注入方式热打补丁到正在运行的 Dubbo **3.2.10** Consumer，**无需重新编译或重启**。

---

## 问题背景

当网关（Envoy、Higress、Nginx）因 `max_requests_per_connection` / `idle_timeout` / 热重启 drain
向 Dubbo Consumer 发送 `GOAWAY(errorCode=0, lastStreamId=MAX_INT)` 帧时，原始代码会：

1. `NettyConnectionHandler.onGoAway()` 立即调用 `connectionClient.onGoaway()` → channel 引用被置 null  
2. 随后调度 `doConnect()` 重连  
3. 两步之间存在短暂空窗，`isAvailable()` 返回 false → RpcException: "No provider available"  
4. 该异常发生在 FailoverCluster 重试循环**之外**，`retries=N` 无法缓解

另外还有一个独立的问题：Netty 的 `Http2MultiplexHandler` 会把 GOAWAY 帧作为 user event 广播给
每个活跃的 HTTP/2 stream 子 channel，而 `TripleHttp2ClientResponseHandler.userEventTriggered()`
收到后直接 `ctx.close()`，把 GOAWAY 那一刻所有**正在处理中**的请求也一并打断了——这个问题和上面
连接级别的问题彼此独立，并发量越大受影响的在途请求越多，是 Istio 场景下故障被放大的主因之一。

## 修复方案

保持旧 channel 存活，200ms 后后台建立新连接，新连接就绪后原子交换，全程零失败窗口：

```
原始行为：GOAWAY → 立即 null channel → 调度重连 → [失败空窗]

修复行为：GOAWAY → 保持旧 channel → 200ms 后 doConnect()（专用线程，不阻塞 Netty I/O EventLoop）
                 → 新 channel 就绪 → onConnected() 原子交换
                 → 旧 channel 延迟关闭（默认 30s grace period，让在途请求跑完）→ 零失败空窗
                 （迁移期间新请求在 getNettyChannel() 等待新连接就绪，不会拿到 draining channel）
```

---

## 构建

**前提条件**：JDK 8+、Maven 3.6+、本地 Maven 仓库中有 `dubbo-remoting-netty4:3.2.10`

```bash
cd /Users/nicole/go/src/dubbo/dubbo32-fix-goaway-agent
mvn clean package -q
# 产物：target/dubbo32-fix-goaway-agent-1.0.0.jar
```

> **⚠️ 如果本地没有 Dubbo 3.2.10 的 JAR，不要用 `mvn install -pl dubbo-remoting/dubbo-remoting-netty4 -am`
> 从 dubbo 主仓库安装！** 这会把*本地已经打了图优雅迁移补丁的源码*安装到本地 `~/.m2` 仓库，
> 覆盖掉 Maven Central 上真正未经修改的 3.2.10 官方发布包（坐标完全相同，Maven 不会提示冲突）。
> 一旦这样做了，这个 agent 项目和 `dubbo-example` 编译/运行时看到的就不再是"打补丁前"的原始类，
> 字节码注入的验证结果会失真——本项目开发过程中就踩过这个坑，`NettyConnectionClient` 一度被
> 静默替换成带 `migrating`/`awaitActiveChannel` 字段的版本，只有对比 sha1 checksum 才发现。
>
> 正确做法是直接从 Maven Central 拉取官方 jar：
> ```bash
> mvn dependency:get -Dartifact=org.apache.dubbo:dubbo-remoting-netty4:3.2.10
> mvn dependency:get -Dartifact=org.apache.dubbo:dubbo-remoting-api:3.2.10
> ```
> 如果怀疑本地仓库已经被污染，可以对比 checksum 确认：
> ```bash
> shasum -a 1 ~/.m2/repository/org/apache/dubbo/dubbo-remoting-netty4/3.2.10/dubbo-remoting-netty4-3.2.10.jar
> curl -sL https://repo1.maven.org/maven2/org/apache/dubbo/dubbo-remoting-netty4/3.2.10/dubbo-remoting-netty4-3.2.10.jar.sha1
> # 两者应该一致；不一致就说明本地被本仓库自己的补丁分支覆盖过，需要用上面的 dependency:get 重新拉取
> ```

---

## 使用方式

### 方式 A：JVM 启动时挂载（推荐）

在启动命令中加入 `-javaagent` 参数：

```bash
java -javaagent:/path/to/dubbo32-fix-goaway-agent-1.0.0.jar \
     -jar your-dubbo-consumer-app.jar
```

预期日志（应用启动时输出）：

```
[GoAwayFixAgent] Installing GOAWAY graceful migration patch (mode=premain, target=...NettyConnectionHandler)
[GoAwayFixAgent] SUCCESS — patched: org.apache.dubbo.remoting.transport.netty4.NettyConnectionHandler
[GoAwayFixAgent] GOAWAY graceful migration patch installed.
```

---

### 方式 B：Attach 到运行中的进程（无需重启）

**需要 JDK（不能是 JRE）**，目标进程与 agent 使用同一 JDK。

**Step 1** — 找到目标进程的 PID：

```bash
# 方法 1：jps
jps -l | grep YourAppMainClass

# 方法 2：ps
ps aux | grep java | grep YourAppMainClass
```

**Step 2** — 执行 Attach：

```bash
java -cp /path/to/dubbo32-fix-goaway-agent-1.0.0.jar \
     org.apache.dubbo.agent.GoAwayFixAgent <pid>
```

示例：

```bash
java -cp dubbo32-fix-goaway-agent-1.0.0.jar \
     org.apache.dubbo.agent.GoAwayFixAgent 12345
```

预期输出：

```
[GoAwayFixAgent] Successfully attached to PID 12345
```

同时目标进程的标准输出（或日志文件）中会出现：

```
[GoAwayFixAgent] Installing GOAWAY graceful migration patch (mode=agentmain, ...)
[GoAwayFixAgent] SUCCESS — patched: ...NettyConnectionHandler
```

---

### 方式 C：Docker / Kubernetes 环境

在容器镜像的启动脚本中加入 `-javaagent` 参数：

```dockerfile
# Dockerfile 示例
COPY dubbo32-fix-goaway-agent-1.0.0.jar /opt/agent/
ENV JAVA_TOOL_OPTIONS="-javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar"
```

或在 Kubernetes Deployment 的环境变量中设置：

```yaml
env:
  - name: JAVA_TOOL_OPTIONS
    value: "-javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar"
```

---

## 运行时日志说明

| 日志 | 含义 |
|------|------|
| `SUCCESS — patched: ...NettyConnectionHandler` / `...NettyConnectionClient` | 字节码注入成功，补丁生效（每个目标类一行） |
| `Injected runtime helper classes into application classloader ...` | Advice 运行时类已注入应用 classloader（见技术原理） |
| `GOAWAY received on ... scheduling graceful migration in <N>ms` | 收到 GOAWAY，已触发优雅迁移（延迟可配置，见下方"配置项"） |
| `Graceful migration complete: new channel for ...` | `doConnect()` 成功，新连接已建立 |
| `Graceful migration complete, active=..., draining=... (kept alive)` | `onConnected()` 原子交换完成，旧 channel 保留到 drain timeout 后再关闭 |
| `Migration attempt failed ... retrying in <N>ms` | 第一次重连失败，按配置的延迟重试 |
| `Graceful migration failed ... falling back to onGoaway` | 两次均失败，回退到原始行为（置空 channel） |
| `GOAWAY user event on stream channel — keeping stream open ...` | Stream 收到 GOAWAY 广播事件，不再强制 `ctx.close()`，in-flight 请求可以正常跑完 |

---

## 配置项

以下参数通过 JVM `-D` 系统属性配置，均可在不重新编译 agent 的情况下调整：

| 属性 | 默认值 | 说明 |
|------|--------|------|
| `dubbo.agent.goaway.migration.delay.ms` | `200` | 收到 GOAWAY 后，延迟多久开始建立新连接 |
| `dubbo.agent.goaway.migration.retry.delay.ms` | `1000` | 第一次建连失败后，延迟多久重试 |
| `dubbo.agent.goaway.drain.timeout.ms` | `30000` | 迁移完成后，旧（draining）channel 保留多久再关闭，让在途请求跑完 |
| `dubbo.agent.goaway.migration.await.timeout.ms` | `= connect.timeout`（默认 `3000`） | 迁移期间新请求在 `getNettyChannel()` 等待新连接就绪的最长时间，超时后放行 |

示例：

```bash
java -javaagent:/opt/agent/dubbo32-fix-goaway-agent-1.0.0.jar \
     -Ddubbo.agent.goaway.migration.delay.ms=100 \
     -Ddubbo.agent.goaway.migration.retry.delay.ms=500 \
     -Ddubbo.agent.goaway.drain.timeout.ms=15000 \
     -jar your-dubbo-consumer-app.jar
```

---

## 技术实现原理

Agent 对 Dubbo 3.2.10 打 **6 个补丁点**（注入到 3 个目标类），覆盖连接级迁移状态机、
并发去重、幂等关闭与 stream 级别保护：

```
(1) 连接级别 — NettyConnectionHandler.onGoAway(Object channel)
        │
        ▼ ByteBuddy 在方法入口内联 GoAwayMigrationAdvice.onEnter()
        │
        ├─ 返回 true  → 跳过原始方法体（优雅迁移路径）
        │      │  · 设置 channel 的 dubbo_channel_goaway Attribute（channelInactive 幂等检查依赖）
        │      │  · 置 $goawayMigrating=true、记录 $goawayMigrationDrainingChannel
        │      │
        │      └─ 专用线程 MIGRATION_EXECUTOR.schedule(delay，默认200ms，可配置)
        │              · 不用 nettyChannel.eventLoop()：doConnect() 会同步阻塞
        │                （Promise#awaitUninterruptibly，最长 connect.timeout），用共享 I/O
        │                线程会卡住同 loop 上所有其它 channel
        │              → doConnect()（反射调用 protected 方法）
        │              → 成功：onConnected() 原子交换 channel（见 (2)）
        │              → 失败：重试1次（延迟可配置）→ 仍失败 → onGoaway()（回退，置空 channel）
        │
        └─ 返回 false → 执行原始方法体（非 Channel 参数等异常情况）

(2) 连接级别 — NettyConnectionClient.onConnected(Object channel)
        │
        ▼ OnConnectedAdvice：onEnter() 在原方法体执行前快照"旧 channel"
          onExit() 在原方法体执行后（channel 已被覆盖）决定如何处置旧 channel：
        │
        ├─ migrating=true → 保留旧（draining）channel，清迁移标记，
        │      调度 GlobalEventExecutor 延迟关闭（drain.timeout.ms，默认 30s）
        │      让在途请求跑完（不立即切断）
        └─ migrating=false → 立即关闭孤儿旧 channel
              （stock onConnected() 从不关旧 channel 会泄漏；此处 backport #16345 closeFuture 修复）

(3) 连接级别 — NettyConnectionClient.getNettyChannel()
        │
        ▼ AwaitChannelAdvice.onEnter()：迁移期间阻塞调用方，等新连接就绪再放行
        │  · stock 中 getChannel()/getChannel(Boolean)/isAvailable()/write() 都走这个方法，
        │    一处拦截即覆盖四处，无需各自打补丁
        │  · 等待有界：最多 migration.await.timeout.ms（默认=connect.timeout），
        │    超时放行避免业务线程被迁移风暴长时间占用
        │  · 不会把 draining channel 交给调用方

(4) 连接级别 — NettyConnectionClient.doClose()
        │
        ▼ DoCloseAdvice.onEnter()：幂等守卫
        │  · stock doClose() 在 isClosed() 后会被自己的 current.close() 经 closeFuture
        │    监听器重入第二次，而 closePromise.setSuccess(null) 非幂等 → IllegalStateException
        │  · 守卫只在 isClosed() 为真时用 $goawayCloseCompleted CAS 去重；未关闭时照常执行

(5) 连接级别 — NettyConnectionClient.doConnect()
        │
        ▼ DoConnectGuardAdvice：并发去重守卫
        │  · GOAWAY 迁移路径（反射，专用线程）与 stock 重连路径（channelInactive 触发的
        │    reconnect / ConnectionListener 重试）可能同时调用 doConnect()，两个 bootstrap.connect() 竞争
        │  · 用 $goawayConnectInProgress CAS：已在建连则跳过，避免冗余 socket + TLS/H2 握手

(6) Stream 级别 — TripleHttp2ClientResponseHandler.userEventTriggered(ctx, evt)
        │
        ▼ TripleGoAwayStreamAdvice.onEnter()
        │
        ├─ evt 是 Http2GoAwayFrame → release 引用计数、跳过原始方法体（不再 ctx.close()）
        │      （GOAWAY 只代表"不再开新流"，不代表要打断正在跑的流）
        │
        └─ 其他事件（如 Http2ResetFrame）→ 执行原始方法体，行为不变
```

**注入字段**：Agent 通过 ByteBuddy `defineField` 在 `NettyConnectionClient` 上新增 4 个字段
（`@Advice` 只能读写已存在字段，新字段必须在挂 Advice 前于 builder 层定义）：

| 字段 | 类型 | 作用 |
|------|------|------|
| `$goawayMigrating` | `AtomicBoolean` | 标记当前是否处于 GOAWAY 迁移中 |
| `$goawayMigrationDrainingChannel` | `AtomicReference` | 持有正在 drain 的旧 channel |
| `$goawayCloseCompleted` | `AtomicBoolean` | `doClose()` 幂等守卫 |
| `$goawayConnectInProgress` | `AtomicBoolean` | `doConnect()` 并发去重守卫 |

---

**为什么 Advice 类与 Runtime 类要拆开？**
`Advice.to(...)` 在转换期会通过 `getDeclaredMethods()` 反射扫描 Advice 类的**每一个**方法，
用的是 agent 自身 classloader（`-javaagent` jar 在系统 classpath 上）。Advice 类一旦在签名里
出现 `Channel`、`NettyConnectionClient` 等应用空间类型（这些类型只存在于目标应用的 classloader，
对 Spring Boot fat jar 是 `LaunchedURLClassLoader`），就会抛 `NoClassDefFoundError` 导致整个
转换失败。因此所有 Channel 逻辑放进与 Advice 同名的 `*Runtime` 普通类——ByteBuddy 不会反射它们，
首次真正调用时才惰性解析。

但这只解决了**转换期**的问题。**执行期**还有一层：被内联进应用类（如 `NettyConnectionHandler`）
的 `INVOKESTATIC GoAwayMigrationRuntime.handleGoAway` 指令运行时，用**引用方**（应用）的
classloader 解析 `GoAwayMigrationRuntime`；父优先委派下系统 classloader 会抢先定义它，而系统
classloader 看不到子 classloader 里的 Netty 类型 → `NoClassDefFoundError`。`RuntimeClassInjector`
在转换时把这些 Runtime 类的字节码直接 `defineClass` 进**应用 classloader**，保证与应用自身的
`Channel` 类身份一致。

**为什么 (6) 单独拆出来？**  
Netty 的 `Http2MultiplexHandler` 会把连接级别的 GOAWAY 帧作为 user event 广播给每一个活跃的
HTTP/2 stream 子 channel。原始代码收到后直接 `ctx.close()`，等于把 GOAWAY 那一刻所有正在跑的
请求全部打断——这和"新连接还没建好导致新请求失败"是两个独立的问题，并发量越高、受影响的
在途请求越多，是 Istio 场景下问题被放大的主要原因之一。不需要新增字段，风险最低，因此和
(1)-(5) 的连接迁移逻辑分开注入。

**为什么用 `@Advice` 而不是 `MethodDelegation`？**  
`@Advice` 将逻辑字节码内联到目标方法中，不创建新的代理对象，更适合 Java Agent 场景。

**为什么 `doConnect()` 用反射？**  
该方法在 `AbstractConnectionClient` 中声明为 `protected`，从不同包的 Agent 代码无法直接调用，
需通过 `setAccessible(true)` 绕过访问控制。

**为什么延迟参数不能声明成 `static final long X = 200`？**  
javac 会在编译期把 `static final` 的字面量常量直接内联进引用它的字节码（constant folding），
而 ByteBuddy `@Advice` 又是把 `onEnter` 的字节码原样内联进目标方法——两次内联叠加后，运行时
再改 `-D` 参数也不会生效。所以延迟改成通过 `resolveDelayMs()` 这个普通方法在运行时读取
`System.getProperty(...)`，方法调用不会被内联，天然支持启动时通过 `-D` 配置。

---

## 注意事项

- **适用版本**：仅针对 Dubbo **3.2.10**。其他版本的 `NettyConnectionHandler` /
  `TripleHttp2ClientResponseHandler` 字段结构可能不同。
- **正式修复**：建议升级到包含 [#16345](https://github.com/apache/dubbo/pull/16345) 的正式版本，
  或使用同目录下的 `dubbo/backport/16345-goaway-graceful-migration` 源码分支重新编译。
  本 agent 已与该源码分支的连接迁移状态机对齐（完整覆盖：迁移期间新请求等待新连接、`doClose()`
  幂等修复、`doConnect()` 并发去重、drain timeout 与 await timeout 独立可配），仅在 (6) stream 级别
  补丁上做了上游 PR 之外的额外扩展。条件允许时仍建议优先走源码分支以获得官方维护的修复。
- **性能影响**：字节码注入只发生一次（JVM 启动或 Attach 时），运行时无额外开销。
- **JDK 要求**：Attach 方式（方式 B）需要 JDK，不支持纯 JRE 环境。

---

## 文件结构

```
dubbo32-fix-goaway-agent/
├── pom.xml
├── README.md
└── src/main/java/org/apache/dubbo/agent/
    ├── GoAwayFixAgent.java           # Agent 入口：premain / agentmain / main(attach)，注册 6 个补丁点 + 4 个注入字段
    ├── GoAwayMigrationAdvice.java    # @Advice：onGoAway 入口（连接级别补丁 1）
    ├── GoAwayMigrationRuntime.java   # onGoAway 实际逻辑：延迟调度 doConnect / 重试 / 回退
    ├── OnConnectedAdvice.java        # @Advice：onConnected onEnter+onExit（补丁 2）
    ├── OnConnectedRuntime.java       # onConnected 逻辑：迁移则延迟关旧 channel，否则立即关孤儿 channel
    ├── AwaitChannelAdvice.java       # @Advice：getNettyChannel 入口（补丁 3）
    ├── AwaitChannelRuntime.java      # 迁移期间阻塞调用方等新连接就绪（覆盖 getChannel/isAvailable/write）
    ├── DoCloseAdvice.java            # @Advice：doClose 幂等守卫（补丁 4）
    ├── DoCloseRuntime.java           # isClosed() 后 CAS 去重重入
    ├── DoConnectGuardAdvice.java     # @Advice：doConnect 并发去重守卫（补丁 5）
    ├── TripleGoAwayStreamAdvice.java # @Advice：userEventTriggered，GOAWAY 不再强制关 stream（补丁 6，stream 级别）
    ├── ReflectionSupport.java        # 反射工具：findMethod / setAccessible / 字段惰性初始化
    └── RuntimeClassInjector.java     # 把 *Runtime 类字节码注入应用 classloader，解决执行期 ClassLoader 隔离
```

## 相关文档

| 文档 | 内容 |
|------|------|
| [`dubbo-example/README.md`](dubbo-example/README.md) | 完整对照测试环境：K8s 部署清单、对照组/实验组 Provider + Consumer、EnvoyFilter 触发 GOAWAY 等 |
| [`AGENT-INJECTION-GUIDE.md`](AGENT-INJECTION-GUIDE.md) | 通过 K8s Deployment 注入 agent、无需重新编译业务镜像的部署指南 |

