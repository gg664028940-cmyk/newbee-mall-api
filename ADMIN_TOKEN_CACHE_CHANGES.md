# Admin Token 缓存 · 收口改动说明（2026-11-05）

> 范围：11-03 验收遗留的修正项 + x/y/z 失败模式推演的落地。
> 核心改造（cache 类 / 解析器 / 测试骨架）是 11-03 的手写产物，本刀**不动它们的结构**。
> 记号沿用推导过程：**x** = ε 窗口放行；**y** = 执行后复活（活到 TTL）；**z** = 第二步失败。

---

## 0. 这刀在治什么

| 失败模式 | 处置 | 落点 |
|---|---|---|
| (A, x⇒y) 联动：ε 窗口 DB 放行且必然回填复活 | **规避**：统一 B 顺序 | login / logout |
| (B, x)：ε 窗口缓存命中放行 | **接受**（= 吊销延迟亚毫秒级，外部不可瞄准）；高危端点终点再验（改密自带原密码） | 注释记录 |
| (B, y)：in-flight 读迟到回填 | **减轻**：TTL 封顶 + evict 内置 1s 双删 | AdminUserTokenCache.evict |
| (B, z)：evict 静默失败 | **减轻 + 可发现**：不抛 + log.warn（可挂报警）+ 双删补一脚 | 同上 |

---

## 1. 逐文件改动

### 1.1 `cache/AdminUserTokenCache.java` —— evict 单点收口

- 新增 Logger；类注释加第 5 点（与会员端的差异：双删 + 告警）
- `evict()` 重写：null 早退 → 第一脚 DEL（失败 `EVICT_FAILED` warn 不抛）→ `CompletableFuture.delayedExecutor` 排程 1s 后第二脚 DEL（失败 `EVICT_RETRY_FAILED` warn）
- `get/put` 未动（11-03 版本本来就对）

**决策**：双删做进 evict **内部**——三个调用位（login 换发 / logout / updatePassword）自动受益，单点维护，不重复三份。

### 1.2 `service/impl/AdminUserServiceImpl.java` —— 三处失效统一 B 顺序

**login（A 顺序 → B 顺序）**，两处改动：

1. 删掉「换发前 evict」块，改为**先捕获旧 token**：
   ```java
   String oldToken = (adminUserToken == null) ? null : adminUserToken.getToken();
   ```
   ⚠️ **本刀最容易踩的坑**：下面的 `adminUserToken.setToken(token)` 会覆盖实体字段——oldToken 必须在 set 之前取，否则踢掉的是**新 token**（等于没踢还误伤）。
2. `updateByPrimaryKeySelective(...) > 0` 成功**之后**才 `evict(oldToken)` 再 return。

**logout（A 顺序 → B 顺序）**：先取旧行拿 token → `deleteByPrimaryKey` 删 DB → **成功后**才 evict。`deleted &&` 条件保证 DB 删除失败时不踢（行还在 = token 仍有效 = 状态诚实，不制造复活窗口）。

**updatePassword：未动**——11-03 手写时它就是唯一全对的失效点（update && delete 成功后才 evict，且先查旧行拿 token 的顺序正确）。

### 1.3 `test/.../AdminTokenAuthCacheTest.java` —— @SpyBean → @MockitoSpyBean

import 与注解替换，与会员端（8f80848 迁移）对齐。测试逻辑**零改动**即绿，因为所有 verify 计数前都有 `clearInvocations(tokenMapper)`——不依赖 spy 的跨测试重置行为。

### 1.4 `pom.xml` —— Lombok 注解处理显式化（环境陷阱修复）

- **现象**：命令行 `mvn test` 编译报「找不到符号 getExpireTime()/getAdminUserId()/getToken()」，IDE 却一切正常（11-03 的测试就是这么跑绿的）。
- **原因**：Homebrew Maven 跑在 **JDK 26** 上，而 **JDK 23+ 默认关闭隐式注解处理**（JDK-8306819）——Lombok `@Data` 的 getter 根本没生成。IDE 走 IntelliJ 内置编译器 + Lombok 插件，不受此影响。
- **修复**：`maven-compiler-plugin` 显式声明 `annotationProcessorPaths`（lombok，`${lombok.version}` 由 Boot parent 管理）。任何 JDK 上的 mvn 都能正确生成 Lombok 代码。
- **教训**：教科书级「IDE 能跑、CI 挂」陷阱——编译必须在两条路径上都验证过才算验证。

### 1.5 `ARCHITECTURE.md` —— 地图回写

- 头部「最后更新」→ 2026-11-05
- §1 技术栈行纠偏：Java 17 / Boot 3.5.16 / springdoc / Redis（原行还写着 Java 8 / Boot 2.7.5 / Springfox，Boot 迁移刀欠的账）
- §2 JDK 指引：17+，本机 mvn 推荐 temurin-21，附注解处理说明
- §7① 新增 ④：B 顺序统一 + evict 双删/告警 + 已知接受的残余
- §7① 会员端测试行 @SpyBean → @MockitoSpyBean（同步 8f80848）
- §10.4：收口记录 + **遗留病灶**（见附录 A，下一刀候选）

---

## 2. 设计决策速记（面试可直接用）

- **为什么 B 顺序**：y 的窗口流量被饿死（稳态读全命中，miss 流量 ≈ 每管理员每 10 分钟 1 次）；A 的 ε 窗口把全量到达变成回填者，且 x⇒y 联动
- **为什么 1s**：两头夹——盖过读路径尾部（GC/网络抖动可拖到几百 ms，而尾部案例是唯一会发生的案例）与压住瞬时 z 窗口（第一脚失败时脏条目活到第二脚）的平衡点；第二脚失败/进程崩溃 = 无害退化回单删，TTL 兜底
- **为什么 warn 不 error 不抛**：主流程成功（DB 已删），这是卫生级异常；抛异常既删不掉条目、又制造「重试登出得到未登录」的半完成态困惑
- **为什么不上版本墓碑**：三因子（读 QPS / 爆炸半径 / 审计要求）均未触发，schema + Lua + 协议税不值
- **为什么 logout 里 `deleted &&` 才踢**：DB 删行失败 = token 仍有效 = 库与缓存一致（都活着），踢了反而制造 miss → 查库 → 行还在 → 回填的抖动

---

## 3. 验证

- 2026-11-05 20:05，`JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn test`：**14/14 绿，0 skip**
  （AdminTokenAuthCacheTest 4 + TokenAuthCacheTest 4 + NewBeeMallOrderServiceImplTest 6）
- 手工验证清单（可选）：`redis-cli MONITOR` 看登出触发两条间隔 1s 的 DEL；登出后立刻拿旧 token 请求应 401；停 Redis 主流程不陪葬（降级查库）

---

## 附录 A：变式题答案（原欠账，已同时挂到 ARCHITECTURE.md §10.4 遗留病灶）

**A（会员端 `updateUserInfo`）**：MallUser 快照按 token 缓存，updateUserInfo 只改 user 表、不踢缓存 → 注入的用户实体最长脏 min(剩余, 10 分钟)（昵称/签名）。**是否治理**：展示位数据、10 分钟窗口产品可容忍——可以不治理，但要写进注释让人知道是「有意识的接受」而非遗漏；若治理：`selectByPrimaryKey(userId)` 拿 token 行 → DB 更新成功后 `evict(token)`（B 顺序同款，约 4 行）。

**B（若 admin 缓存的是 AdminUser 而非 AdminUserToken）**：TTL 决策**不变**（min(剩余,10min) 由 token 寿命驱动，与缓存对象无关）；失效点清单**立刻 +1**（updateName 改昵称也得踢）；解析器冷启动查库 1→2（要拼快照就得查 admin_user）。——「缓存存什么，决定失效点有几个」的再次现身。

## 附录 B：自查四题（面试自查用，不强制）

1. Resolver 命中路径为何保留 expireTime 复验？TTL=min(剩余) 下它防的是什么，删掉会怎样？
2. put 两参签名为什么够用（会员端是三参）？什么时候必须显式传 expireTime？
3. 测试里 `clearInvocations(tokenMapper)` 删掉会污染什么计数？
4. login 传 MD5 密码的约定，从代码的哪两处确认？

---

## 提交建议（当前未提交，工作区留给你过目）

```
git add -A
git commit -m "admin token 缓存收口：三处失效统一 B 顺序；evict 内置 1s 双删+EVICT_FAILED 告警；测试迁移 @MockitoSpyBean；pom 显式 Lombok processor path（修 JDK23+ 命令行编译）；ARCHITECTURE.md 回写+技术栈纠偏"
```
