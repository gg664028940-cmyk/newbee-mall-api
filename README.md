# newbee-mall-api · 学习演进版

![Java](https://img.shields.io/badge/Java-17-orange) ![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-green) ![MySQL](https://img.shields.io/badge/MySQL-8.0-blue) ![Redis](https://img.shields.io/badge/Redis-7-red)

> 一个前后端分离电商后端（REST API 服务，对接 Vue3 用户端与管理端）。
> 基于开源项目 [newbee-mall-api](https://github.com/newbee-ltd/newbee-mall-api)（作者 [newbee-ltd](https://github.com/newbee-ltd)）学习并**深度改造**：
> 在原版"Session → Token 鉴权"的基础上，自主完成了 **Redis 鉴权缓存、缓存失效链路加固、并发超卖缺陷修复、14 个测试用例安全网** 四轮工程化改造。

配套前端（原作者仓库）：[newbee-mall-vue3-app](https://github.com/newbee-ltd/newbee-mall-vue3-app)（用户端） / [vue3-admin](https://github.com/newbee-ltd/vue3-admin)（管理端）

---

## 这不是一个"跑通的教程"，而是一条改造记录

我的学习路径是：**精读单体版**（Spring Boot 2.7 + Thymeleaf，Session 鉴权，9 张表）→ **对照前后端分离版**（本仓库：Token 鉴权 + 参数解析器 + 纯 REST）→ **在业务内核上动手改造**。每一轮改造都遵循同一个流程：**先定位问题 → 改代码 → 用测试锁定效果**。下面是四轮改造的完整记录。

## 核心改造亮点

### 1. Token 鉴权接入 Redis 缓存 —— 稳态 0 次查库

**问题**：原版每次请求都要查库两次（token 表校验 + user 表查用户），鉴权是所有接口的热路径。

**方案**：
- 新增 `MallUserTokenCache` / `AdminUserTokenCache` 组件（StringRedisTemplate）；
- 两个参数解析器改为**缓存先行**：命中直接注入登录态；未命中或 Redis 故障时自动退化查库并回填；
- 缓存 TTL 取 **min(token 剩余有效期, 10min)**——这个设计保证了已被 DB 吊销的 token 最多只能在缓存里"存活"10 分钟，天然限制脏窗口。

```mermaid
sequenceDiagram
    participant C as Vue3 前端
    participant R as 参数解析器(@TokenToMallUser)
    participant RC as MallUserTokenCache(Redis)
    participant DB as MySQL
    C->>R: 请求头 token: xxxx
    R->>RC: get(mall:token:xxxx)
    alt 缓存命中
        RC-->>R: MallUser 用户快照
    else 未命中 / Redis 故障
        R->>DB: 查 token 表(校验 48h 过期) → 查 user 表
        DB-->>R: 用户实体
        R->>RC: 回填缓存(TTL = min(剩余有效期, 10min))
    end
    R-->>C: 登录态注入，继续业务
```

**效果**：稳态下鉴权 0 次查库（冷启动 2 次），由测试用例用 `@MockitoSpyBean` 统计查库次数实证。

### 2. 缓存失效链路加固（管理端已收口）

**问题**：加了缓存之后，"让一个登录态立刻失效"变难了——登出、换发、改密只改 DB 不踢缓存，失效 token 会被缓存复活。

**方案**（admin 端）：
- 三个失效点（login 换发 / logout / updatePassword）统一为 **B 顺序：先改 DB 断源头，成功后再 evict 清缓存**；
- evict 内置 **1s 延迟双删**，对冲并发请求的"迟到回填"；
- evict 失败打 `EVICT_FAILED` 告警日志，**Redis 不进成败判定圈**——缓存层故障不影响业务正确性（退化为查库）。

**接受的残余风险**：ε 窗口内的缓存命中（亚毫秒级吊销延迟）；in-flight 迟到回填由双删 + TTL 兜底。这是缓存一致性与复杂度之间的显式取舍，详见[已知问题](#已知问题与设计取舍)。

### 3. 并发下单超卖缺陷修复

**定位**：SQL 层 `updateStockNum` 本就带条件更新（`where stock_num >= n`，行锁下原子，并发下 exactly-one-wins）；真正的洞在 **Java 层**——`saveOrder` 判定 `result < 1` 才算失败，多件商品"部分扣减成功"（2 件只扣到 1 件）也会被放行建单 → **超卖**。

**修复**：改为 `result < 商品数` 总量校验，任一扣减失败 → **整单失败回滚**。

**验证**：6 个集成测试，含用 `@MockitoSpyBean` 定点模拟"2 件只回 1"的部分扣库场景（red → green），以及两线程并发抢购的竞态测试。

### 4. 测试安全网

| 测试套件 | 数量 | 锁定的行为 |
|---|---|---|
| TokenAuthCacheTest | 4 | 缓存命中免查库 / 登出踢缓存 / 重登杀旧 token / 缓存路径保留封号校验 |
| AdminTokenAuthCacheTest | 4 | 管理端同上 + 改密即失效登录态 |
| 库存集成测试 | 6 | 部分扣库整单回滚（SpyBean 模拟）/ 两线程并发抢购竞态 |

```bash
mvn test
```

## 架构

```mermaid
graph LR
    A[Vue3 用户端] -->|REST /api/v1| B[Spring Boot 3.5 后端]
    D[Vue3 管理端] -->|REST /manage-api/v1| B
    B --> E[参数解析器 + Token 解析]
    E --> H[(Redis 鉴权缓存)]
    E -->|未命中回源| G[(MySQL 13 张表)]
    B --> F[Service 层 @Transactional]
    F --> G
```

- **认证位置前移**：不用拦截器"检查 + 重定向"，而是用自定义注解 `@TokenToMallUser` / `@TokenToAdminUser` + `HandlerMethodArgumentResolver` 做"解析 + 注入"，未认证统一抛全局异常返回 JSON 错误码。
- **入参出参分离**：`param/`（前端提交，`@Valid` 校验）与 `vo/`（后端返回）三层 DTO。
- 业务内核（订单状态机、事务链路）与单体版一致：`saveOrder` 单事务内完成校验库存 → 扣减 → 建单 → 写订单项快照。

## 技术栈

| 分类 | 选型 |
|---|---|
| 语言 / 框架 | Java 17 · Spring Boot 3.5（Web + Validation，jakarta 命名空间） |
| 数据访问 | MyBatis（XML 手写 SQL） |
| 存储 | MySQL 8（13 张表）· Redis（StringRedisTemplate） |
| 文档 / 测试 | springdoc-openapi（Swagger3）· JUnit5 · Mockito（@MockitoSpyBean / SpyBean） |
| 构建工具 | Maven |

## 快速开始

1. **环境**：JDK 17+、MySQL 8.0、Redis；
2. **建库**：手动 `CREATE DATABASE newbee_mall_db_v2;` 后导入 `src/main/resources/newbee_mall_db_v2_schema.sql`（SQL 内无建库语句）；
3. **配置**：`src/main/resources/application.properties` 改数据库/Redis 连接（端口 28019）；图片上传目录在 `common/Constants.FILE_UPLOAD_DIC`，按本机路径修改并确保目录存在；
4. **启动**：运行 `NewBeeMallAPIApplication`，打开 Swagger 文档 `http://localhost:28019/swagger-ui/index.html`；
5. **联调**（可选）：启动上面两个 Vue3 前端仓库，接口基地址指向 `localhost:28019`（后端已放开 CORS）；
6. 管理端默认账号 `admin / 123456`。

> Redis 未启动时鉴权自动退化为查库，功能不受影响，仅失去缓存收益。

## 改造日志

- **2026-10-23** 修复库存超卖：Java 层部分扣减成功放行 → 总量校验整单回滚，补 6 个集成测试
- **2026-10-24** 前台 Token 鉴权接入 Redis 缓存（MallUserTokenCache，稳态 0 次查库），补 4 个测试
- **2026-11-03** 管理端同款改造（AdminUserTokenCache），补 4 个测试
- **2026-11-05** admin 失效链路收口：三处失效统一 B 顺序 + evict 延迟双删 + 失败告警

## Roadmap

- [ ] 修复 `recoverStockNum` 同源病灶（关单时部分回补失败不回滚订单状态）
- [ ] 前台失效链路统一为 B 顺序；`updateUserInfo` 改昵称/签名时踢缓存
- [ ] 商品 / 首页数据缓存 + 分布式锁
- [ ] MQ 改造：延迟消息做订单超时关闭、削峰、消费幂等
- [ ] Agent 模块：Spring AI / LangChain4j 把有测试覆盖的 Service 注册为 Function Calling 工具，Redis 做会话记忆

## 已知问题与设计取舍

改造过程中有意接受的取舍，供 review 参考：

1. **ε 窗口内的吊销延迟**（admin 端）：先改库后删缓存之间，缓存可能命中旧登录态，窗口亚毫秒级；in-flight 迟到回填由 1s 双删 + TTL 兜底。
2. **前台失效链路仍是 A 顺序**（evict 先于 DB）：ε 窗口内 DB 放行会联动回填，旧 token 最多"复活"至 TTL（≤10min）。admin 端已收口为 B 顺序，前台待统一（见 Roadmap）。
3. **`updateUserInfo` 不踢缓存**：改昵称/签名后，用户快照最长脏 min(剩余有效期, 10min)。
4. **`recoverStockNum` 判定仍是 `result < 1`**：关单时若部分回补失败，不会回滚已修改的订单状态——与本次修复的超卖病灶同源，是下一个改造目标。

## 致谢与声明

- 本项目基于 [newbee-ltd/newbee-mall-api](https://github.com/newbee-ltd/newbee-mall-api) 及其单体版 [newbee-ltd/newbee-mall](https://github.com/newbee-ltd/newbee-mall) 学习改造，业务内核与设计归原作者所有，感谢开源。
- 原仓库协议以原仓库 LICENSE 为准，本仓库保留原版权声明。
- 鉴权缓存、失效链路加固、库存修复、测试用例为本仓库改造内容，详见[改造日志](#改造日志)。
