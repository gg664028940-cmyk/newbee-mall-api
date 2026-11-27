# newbee-mall-api 架构地图（AI 协作专用文档）

> **这份文档的用途**：让 AI（或新人）在不通读源码的情况下，几分钟内建立对整个项目（V2 前后端分离版后端）的准确认知。
> AI 新会话时只需读本文件 + 按需查阅"关键文件索引"，即可高质量回答问题、改代码。
> 最后更新：2026-11-05（admin token 缓存收口：失效统一 B 顺序 + evict 双删/告警；技术栈行按 Boot 3.5 迁移纠偏。初版 2026-10-16 基于源码实测生成，对照《初始学习版本 ARCHITECTURE.md》）

---

## 1. 项目一句话总览

**newbee-mall-api（V2）**：newbee-mall 的**前后端分离版后端**，纯 REST API 服务（无任何页面渲染），对外提供两组 JSON 接口——前台商城 `/api/v1/**`、后台管理 `/manage-api/v1/**`，分别服务于本目录下的两个 Vue3 前端（`newbee-mall-vue3-app-main` 用户端、`vue3-admin-main` 管理端）。

- 技术栈：Java 17、Spring Boot 3.5.16（Web + Validation，jakarta.* 命名空间）、MyBatis（XML 写 SQL）、MySQL、Redis（starter-data-redis + StringRedisTemplate）、springdoc-openapi（Swagger3）
- 登录态从 **Session 改为 Token**（32 位随机串，存 MySQL，48h 过期）
- ~~无 Redis、无消息队列~~ **2026-10-24 起已引入 Redis**（仅 token 鉴权缓存，pom 已核实 starter-data-redis）；
  商品缓存/削峰/延迟任务仍留给后续改造。MQ 依旧无——这正是本仓库存在的意义
- 代码规模：121 个 Java 文件 / 约 7,731 行；13 张业务表

---

## 2. 本地运行清单（macOS）

1. **JDK**：**17+**（pom 按 Java 17 编译；「JDK 8/11、勿用 17+」是 V1 旧要求）。本机跑 mvn 推荐用 temurin-21；
   JDK 23+ 默认关隐式注解处理，pom 已为 Lombok 显式声明 annotationProcessorPaths（11-05，
   修复「IDE 能编译、命令行 mvn 报找不到符号 getXxx()」的环境陷阱）。
2. **MySQL**：执行 `src/main/resources/newbee_mall_db_v2_schema.sql`。**注意：SQL 里没有 CREATE DATABASE**，需先手动 `CREATE DATABASE newbee_mall_db_v2;` 再导入（库名与 V1 的 `newbee_mall_db` 不同，两者可共存）。
3. **配置** `src/main/resources/application.properties`：端口 **28019**（V1 是 28089），账号 `root`/`123456`，HikariCP 连接池已显式配置。
4. **上传目录**：`common/Constants.java` 的 `FILE_UPLOAD_DIC` 按本机环境修改（仓库默认 `/opt/newbee/upload/`，仍需 `mkdir -p`）。该目录映射为 `/upload/**` 和 `/goods-img/**`；`resources/upload.zip` 内是商品图片素材。
5. **验证**：启动后打开 Swagger 文档 `http://localhost:28019/swagger-ui/index.html`，能列出两组 API 即成功。
6. **前端联调**：同级目录 `newbee-mall-vue3-app-main` / `vue3-admin-main` 各自 `npm install && npm run dev`，注意确认前端代码里的接口基地址指向 `localhost:28019`。后端 CORS 已全放开（`addCorsMappings` 允许任意 origin + credentials），无需额外处理跨域。
7. 管理端默认账号仍是 `admin` / `123456`（MD5 存于 `tb_newbee_mall_admin_user`）。

---

## 3. V1 → V2 差异对比总表（转型核心，改代码前必读）

| 维度 | V1（初始学习版） | V2（本仓库） | 影响哪类代码 |
|---|---|---|---|
| 整体形态 | Thymeleaf 服务端渲染单体 | **纯 REST API**，页面全部移交给 Vue3 | Controller 层整体重写 |
| 端口 / 库名 | 28089 / `newbee_mall_db` | **28019 / `newbee_mall_db_v2`** | 运行配置 |
| 数据库表 | 9 张 | **13 张**（新增 `user_address`、`order_address`、`user_token`、`admin_user_token`） | 收货地址、登录态 |
| 登录认证 | Session（`spring-session`）+ 3 个拦截器 | **Header Token**（32 位，DB 存 48h）+ 2 个参数解析器 | 所有鉴权逻辑 |
| 购物车角标 | `CartNumberInterceptor` 每请求查库 | **服务端无此逻辑**，前端自行调购物车 API 计算 | V1 拦截器在 V2 消失 |
| 验证码登录 | Hutool 验证码 + Session 校验 | **已移除**（pom 无 Hutool，登录只需账号+MD5 密码） | 登录流程简化 |
| 页面/静态资源 | templates/ + static/ | **无**（resources 仅 properties/mapper/SQL/图片包） | 视图层 |
| 返回方式 | 页面 `ModelAndView` + 后台 AJAX `Result` 混用 | 全部 `@RestController` 统一 `Result` JSON | Controller 全部 |
| DTO 分层 | `controller/vo/` 单层 VO | **`api/{admin,mall}/param/`（入参）+ `vo/`（出参）三层**，入参带 `@Valid` 校验 | 接口出入参 |
| 收货地址 | 下单时临时填字符串，存订单表字段 | **独立地址簿**（`user_address` CRUD + 下单引用 + `order_address` 快照） | 订单链路多一个实体 |
| 全局异常处理器 | `controller/common/NewBeeMallExceptionHandler` | `config/NewBeeMallExceptionHandler`（搬家） | 位置变了 |
| API 文档 | 无 | **Swagger3**（`config/Swagger3Config`） | 调试方式 |
| Service 层 | 8 组 | **10 组**（新增 `NewBeeMallUserAddressService`、`AdminUserService`） | 业务层微增 |
| 代码规模 | 88 文件 / ~7,600 行 | 121 文件 / ~7,731 行（行数几乎不变，多的是 DTO） | — |
| Redis / MQ | 无 | **仍然无**（留给你改造） | 后续阶段 |

**一句话总结**：V2 = V1 换掉"外壳"（接口形态 + 认证方式），**Service/DAO/Entity 业务内核基本原样保留**。你精读过的 `saveOrder` 等主链知识全部复用。

---

## 4. 分层架构与一次请求的生命周期

```
Vue3 SPA（用户端 / 管理端）
  │  HTTP + 请求头 token: xxxxx（32 位）
  ▼
HandlerMethodArgumentResolver（2 个参数解析器，替代 V1 的 3 个拦截器）
  │  @TokenToMallUser / @TokenToAdminUser 注解的参数被注入登录实体
  ▼
API 层（api/mall/* 前台 7 个、api/admin/* 后台 8 个，@RestController）
  │  @Valid 校验 param/ → 调 Service → vo/ 组装返回
  ▼
Service / ServiceImpl（与 V1 几乎相同，业务逻辑、@Transactional 事务）
  │  entity ↔ VO 转换（BeanUtil.copyProperties）
  ▼
DAO（13 个 Mapper 接口，@MapperScan 自动扫描）
  ▼
resources/mapper/*Mapper.xml（手写 SQL，与 V1 基本一致）→ MySQL(newbee_mall_db_v2)
  │
  ▼
统一返回 util.Result JSON（无任何页面渲染）
```

**与 V1 的两处结构本质差异**：
- **认证位置前移**：V1 用拦截器"检查 + 重定向"，V2 用参数解析器"解析 + 注入"——没有登录页可跳，未认证一律抛异常返回 JSON 错误码
- **入参出参分离**：V1 的 `controller/vo` 一个包干，V2 拆成 `param`（前端提交）与 `vo`（后端返回），配合 `@Valid` 做入口校验

---

## 5. 包结构地图

```
ltd.newbee.mall
├── NewBeeMallAPIApplication   启动类，@MapperScan("ltd.newbee.mall.dao")
├── cache/                     ★ 10.4 新增：MallUserTokenCache（token→用户 Redis 缓存，挂了自动退化查库）
├── api/                       ★ 替代 V1 的 controller/
│   ├── admin/                 后台 8 个 API（登录/轮播/分类/商品/首页配置/订单/用户/上传）
│   │   └── param/             后台入参 DTO（AdminLoginParam、GoodsAddParam...）
│   └── mall/                  前台 7 个 API（首页/商品/分类/购物车/订单/地址/个人中心）
│       ├── param/             前台入参 DTO（MallUserLoginParam、SaveOrderParam...）
│       └── vo/                前台出参 VO（IndexInfoVO、NewBeeMallOrderListVO...）
├── common/                    常量与枚举（与 V1 同款：Constants / ServiceResultEnum /
│                              NewBeeMallException / NewBeeMallOrderStatusEnum 等）
├── config/                    ★ V1 的 interceptor/ 消失，本包扩容
│   ├── NeeBeeMallWebMvcConfigurer   注册参数解析器 + 静态资源映射 + **CORS 全放开**
│   ├── NewBeeMallExceptionHandler   全局异常 → Result JSON
│   ├── Swagger3Config               接口文档
│   ├── annotation/            @TokenToMallUser、@TokenToAdminUser（标记哪个参数要登录态）
│   └── handler/               两个 TokenTo*MethodArgumentResolver（真正查库解析 token）
├── dao/                       13 个 Mapper 接口（新增 2 个 Token Mapper、2 个地址 Mapper）
├── entity/                    13 个表实体 + StockNumDTO（新增 MallUserAddress、
│                              MallUserOrderAddress、MallUserToken、AdminUserToken）
├── service/ + impl/           10 组业务接口/实现（业务内核与 V1 几乎一致）
└── util/                      Result、ResultGenerator、PageResult、PageQueryUtil、
                               BeanUtil、MD5Util、NumberUtil、SystemUtil(★生成token)、NewBeeMallUtils
```

---

## 6. 数据库模型（13 张表，★ = V2 新增）

```
tb_newbee_mall_user             商城用户（MD5 密码，无验证码字段）
tb_newbee_mall_admin_user       后台管理员（默认 admin/123456）
★ tb_newbee_mall_user_token       前台用户登录态（token 32位 + expireTime 48h）
★ tb_newbee_mall_admin_user_token 后台管理员登录态（同上）
tb_newbee_mall_goods_info       商品（原价/售价/库存/上下架/分类外键）
tb_newbee_mall_goods_category   三级分类（与 V1 相同）
tb_newbee_mall_carousel         首页轮播
tb_newbee_mall_index_config     首页配置项（热卖/新品/推荐）
tb_newbee_mall_shopping_cart_item  购物车项
tb_newbee_mall_order            订单主表
★ tb_newbee_mall_order_address   订单收货地址快照（下单时从地址簿复制，V1 是订单表内联字段）
tb_newbee_mall_order_item       订单项快照
★ tb_newbee_mall_user_address    用户地址簿（下单前先维护，V1 无此概念）
```

关系新增：`user 1—N user_address`；`order 1—1 order_address`。删除仍是逻辑删除（`is_deleted`）。

---

## 7. 核心机制速查（改代码前必读）

**① Token 认证全链路（V2 最重要的新机制，面试高频）**

```
登录 POST /api/v1/user/login
  → NewBeeMallUserServiceImpl: 校验账号密码(MD5)
  → SystemUtil.genToken 生成 32 位随机 token
  → 写 tb_newbee_mall_user_token（expireTime = now + 48h；已有有效 token 则续期，不重复发）
  → Result 返回 token，前端存起来
此后每个请求：
  → 前端放请求头 token: xxxx
  → API 方法参数上标 @TokenToMallUser MallUser loginMallUser
  → TokenToMallUserMethodArgumentResolver.resolveArgument:
      ① Redis 缓存先行（cache/MallUserTokenCache，key=mall:token:xxx，TTL=min(剩余有效期,10分钟)）
        命中 → 直接注入（lockedFlag 校验在缓存路径也保留）；未命中/Redis故障 → ②
      ② 长度校验(=Constants.TOKEN_LENGTH 32) → 查 token 表 → 校验 expireTime
        → 再查 user 表 → 回填缓存 → 把用户实体注入方法参数
      （稳态 0 次查库；冷启动 2 次；换发/登出时显式 evict 防"死token靠缓存复活"）
  → 过期/不存在抛 NewBeeMallException（TOKEN_EXPIRE_ERROR / USER_NULL_ERROR）
```

配套测试：`src/test/java/ltd/newbee/mall/cache/TokenAuthCacheTest.java`（4 个：缓存命中免查库 / 登出踢缓存 / 重登杀旧token / 缓存路径保留封号校验，@MockitoSpyBean 数查库次数实证）。

后台管理端同理（**10.4 admin 刀已完成**）：`@TokenToAdminUser` + `tb_newbee_mall_admin_user_token`
+ `cache/AdminUserTokenCache`（key=admin:token:xxx）。与前台三处结构差异：
① 缓存对象是 AdminUserToken 记录本身（解析器只查一张表，前台是 MallUser 用户快照、查两张）；
② 失效点多一个：`updatePassword` 改密即作废登录态（DB删行+缓存踢除），前台无此机制；
③ 无 locked 校验（表有 locked 列但解析器不查），错误码为 ADMIN_NOT_LOGIN_ERROR / ADMIN_TOKEN_EXPIRE_ERROR；
④ 11-05 收口：三处失效（login 换发 / logout / updatePassword）统一 **B 顺序**——先动 DB 断源头、成功后再 evict 清缓存；
  evict 内置 1s 延迟双删 + 失败 EVICT_FAILED 告警日志（Redis 不进成败判定圈）。
  已知接受的残余：ε 窗口内缓存命中放行（=吊销延迟，亚毫秒级）；in-flight 迟到回填由双删 + TTL 兜底。
配套测试：`src/test/java/ltd/newbee/mall/cache/AdminTokenAuthCacheTest.java`（4 个，含改密失效；@MockitoSpyBean 数查库次数）。
登录入口 `POST /manage-api/v1/adminUser/login`。

**② 拦截器去哪了**：V1 的 3 个拦截器中，`AdminLoginInterceptor`、`NewBeeMallLoginInterceptor` 的职责被"参数解析器"取代；`CartNumberInterceptor`（购物车角标）在服务端**整体消失**，由 Vue 前端在布局层调购物车 API 自行计算。

**③ 统一返回与异常**（与 V1 同款，位置移动）：
- `util.Result<T>`（`ResultGenerator` 生成）+ `PageResult`/`PageQueryUtil` 后台分页三件套，用法不变
- Service 层仍返回 `ServiceResultEnum` 文案；失败 `NewBeeMallException.fail(...)` 抛出，由 `config/NewBeeMallExceptionHandler` 兜底成 JSON

**④ CORS**：`NeeBeeMallWebMvcConfigurer.addCorsMappings` 对 `/**` 放开全部来源与方法（`allowCredentials(true)`），供两个不同端口的 Vue3 应用调用。改架构时别误删。

**⑤ 业务常量**：`Constants`（购物车上限 13 件、单商品 5 件、TOKEN_LENGTH 等），常量值与 V1 基本一致。

---

## 8. 关键业务链路

**下单主链路（`api/mall/NewBeeMallOrderAPI` → `NewBeeMallOrderServiceImpl.saveOrder`，仍在单个 @Transactional 内）**

与 V1 的差异只有两处，其余步骤照旧：
1. 入参变了：`saveOrder(MallUser loginMallUser, MallUserAddress address, List<NewBeeMallShoppingCartItemVO> items)`——**收货地址由前端从地址簿传入**（V1 是下单页临时填写）
2. 多写一张表：订单落库后同步写 `tb_newbee_mall_order_address` 快照
3. 其余不变，但库存防护已加固（2026-10-23 并由测试锁定）：
   - SQL 层本身**一向就有**乐观锁条件（`updateStockNum` 的 `where ... and stock_num >= goodsCount`，V1/V2 同款），
     条件更新在行锁下是原子的，同商品并发抢购天然"exactly-one-wins"（race 测试覆盖）
   - 真正的洞曾在 **Java 层**：`saveOrder` 原为 `result < 1` —— 多件商品"部分扣库成功"（2件只扣到1件）
     会被放行建单 → 超卖。已改为 `result < stockNumDTOS.size()`，部分成功 = 整单失败回滚
     （partial 测试用 SpyBean 定点模拟"2件只回1"，red→green 修复路径已验证）
   - 遗留病灶（**尚未修**，下一次改造候选）：`recoverStockNum` 仍是 `< 1` 判空，
     且 `closeOrder` 返回文案不抛异常 —— 关单时若部分恢复库存失败，不会回滚已改的订单状态

**订单状态机**：与 V1 完全相同（0 待支付 →1 →2 →3 →4；-1/-2/-3 关闭态并 `recoverStockNum` 回滚库存）。

**模拟支付**：`/api/v1/paySuccess` 仍由前端按钮触发改状态，未接真实支付。

**后台配货/出库/关闭**：`/manage-api/v1/orders/checkDone|checkOut|close`（PUT），规则同 V1。

---

## 9. URL 路由地图（主要，均已实测核对）

| 前台 `/api/v1`（NewBeeMall*API） | 后台 `/manage-api/v1`（NewBeeAdmin*API） |
|---|---|
| `POST /user/login` `/user/register`、`GET /user/logout` 登录态 | `POST /adminUser/login`、`POST /adminUser/name` `/adminUser/password` |
| `GET /index-infos` 首页聚合（轮播+分类+三组商品） | `GET /carousels` 等轮播/分类/商品/首页配置 CRUD |
| `GET /goods/search` `GET /goods/detail/{id}` | `PUT /goods` `POST /goods`（上下架/增改） |
| 购物车 `POST /shop-cart` `PUT /shop-cart` `DELETE /shop-cart` | `PUT /orders/checkDone` 配货、`PUT /orders/checkOut` 出库、`PUT /orders/close` 关闭 |
| `POST /saveOrder` `GET /orders` `GET /orders/{orderNo}` `PUT /orders/{orderNo}/finish` | `GET /users` 会员管理 |
| 地址簿 `GET/POST/PUT/DELETE /address`（V2 新增能力） | `POST /upload/file` `POST /upload/files` 图片上传 |
| `GET /categories` 三级分类联动 | `GET /upload/**` `/goods-img/**` 文件回显 |

完整以 Swagger 文档为准：`http://localhost:28019/swagger-ui/index.html`。

---

## 10. 建议改造路线（承接 V1 阶段，向"混合架构"演进）

1. **差异验收（3~5 天）**：按 §2 跑通三件套联调；Swagger 逐个对照 V1 同名接口；白板复述 §7① 的 token 链路与"拦截器去向"
2. **先补测试，再谈重构**：给 `saveOrder` / `ShoppingCartServiceImpl` 写单测与集成测试（当前全项目 0 测试），作为后续一切改造的安全网
3. **订单/库存重构**：~~解决 §8 指出的"扣库存无锁"问题~~ **已完成（2026-10-23）**：
   核实 SQL 条件更新早已存在，真正漏洞是 Java 层 `< 1` 的部分成功放行，已改 `size()` 总量校验
   并配 6 个集成测试（含 SpyBean 模拟部分扣库与两线程竞态）。下一刀：`recoverStockNum` 同源病灶（§8）
4. **Redis 改造**：~~token 缓存~~ **前台+管理端双刀已完成（2026-10-24 前台 / 11-03 管理端，11-05 admin 收口）**：
   MallUserTokenCache + AdminUserTokenCache 组件、两个解析器缓存先行、login/logout/updatePassword 显式失效，
   稳态 0 查库（详见 §7① 与 TokenAuthCacheTest / AdminTokenAuthCacheTest，共 8 个鉴权测试）。
   admin 侧收口内容：失效统一 B 顺序 + evict 双删/告警（§7①④）。
   遗留病灶（**尚未修**，下一刀候选，admin 收口时判定）：前台 login/logout 仍是 A 顺序（evict 先行，ε 窗口内 DB 放行
   会联动回填、复活到 TTL）；`updateUserInfo` 改昵称/签名不踢缓存（MallUser 快照最长脏 min(剩余,10分钟)）。
   待做：首页/商品详情缓存、分布式锁（第二层，抑制 DB 压力而非防超卖——总量校验已堵超卖）
5. **MQ 改造**：延迟消息做订单超时关闭（替代轮询）、削峰、消费幂等（第三层）
6. **Agent 模块（最后）**：把有测试覆盖的 Service 方法注册为工具（Spring AI Function Calling / LangChain4j），复用 Redis 做会话记忆、MQ 做长任务；安全规则参考 LunaCode 的 permission 设计

---

## 11. 关键文件索引（AI 按需精读）

| 要干什么 | 读这些（不必全项目扫） |
|---|---|
| 理解认证/跨域/资源映射 | config/NeeBeeMallWebMvcConfigurer.java、config/handler/TokenToMallUserMethodArgumentResolver.java |
| 讲解 token 生成与续期 | service/impl/NewBeeMallUserServiceImpl.java（login 方法）、util/SystemUtil.java |
| 讲解下单/订单 | service/impl/NewBeeMallOrderServiceImpl.java、api/mall/NewBeeMallOrderAPI.java |
| 购物车 | api/mall/NewBeeMallShoppingCartAPI.java、service/impl/NewBeeMallShoppingCartServiceImpl.java |
| 后台 CRUD 模板 | api/admin/NewBeeAdminGoodsInfoAPI.java + 对应 param/、resources/mapper/NewBeeMallGoodsMapper.xml |
| 地址簿（V2 新能力） | api/mall/NewBeeMallUserAddressAPI.java、service/impl/NewBeeMallUserAddressServiceImpl.java |
| 表结构/初始数据 | resources/newbee_mall_db_v2_schema.sql |
| 全局常量/枚举 | common/Constants.java、common/NewBeeMallOrderStatusEnum.java |
| 工具类 | util/ 下 Result、ResultGenerator、PageResult、PageQueryUtil、BeanUtil |
| V1 对照 | ../初始学习版本/newbee-mall-master/ARCHITECTURE.md |

## 12. AI 协作提示（新会话开场白模板）

```
请先阅读项目根目录的 ARCHITECTURE.md（必要时对照 ../初始学习版本 的同名文件），
然后基于它回答/编码，只在需要细节时再精读第 11 节列出的对应文件，不要全项目扫描。
我的问题/任务是：……
```

> 维护提示：如果改动涉及架构（加缓存层、引入 MQ、改认证方式、新增表），记得让 AI 同步更新本文件，保持"地图"不过期。
