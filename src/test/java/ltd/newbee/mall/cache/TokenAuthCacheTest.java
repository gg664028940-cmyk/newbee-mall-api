package ltd.newbee.mall.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.newbee.mall.common.NewBeeMallException;
import ltd.newbee.mall.common.ServiceResultEnum;
import ltd.newbee.mall.config.annotation.TokenToMallUser;
import ltd.newbee.mall.config.handler.TokenToMallUserMethodArgumentResolver;
import ltd.newbee.mall.dao.MallUserMapper;
import ltd.newbee.mall.dao.NewBeeMallUserTokenMapper;
import ltd.newbee.mall.entity.MallUser;
import ltd.newbee.mall.entity.MallUserToken;
import ltd.newbee.mall.service.NewBeeMallUserService;
import ltd.newbee.mall.util.SystemUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.ServletWebRequest;

import java.lang.reflect.Method;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Token 缓存链路测试（10.4 Redis 改造）
 *
 * 核心命题：缓存命中时"查库次数不增长"；缓存失效时"已死token不能靠缓存复活"。
 * 统计 DB 查询次数靠 @MockitoSpyBean + Mockito verify —— 不 print 日志、不靠猜。
 */
@SpringBootTest
class TokenAuthCacheTest {

    @Autowired
    private TokenToMallUserMethodArgumentResolver resolver;
    @Autowired
    private NewBeeMallUserService userService;
    @Autowired
    private MallUserTokenCache tokenCache;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private NewBeeMallUserTokenMapper tokenMapper;
    @MockitoSpyBean
    private MallUserMapper mallUserMapper;

    private Long userId;
    private String loginName;
    private String storedPasswordMd5;
    private final Set<String> usedTokens = new java.util.HashSet<>();

    private static final String KEY_PREFIX = "mall:token:";

    @BeforeEach
    void setUp() {
        // 自愈式开局：清掉上次运行可能残留的 token 行，避免"首跑撞残留"
        jdbcTemplate.update("delete from tb_newbee_mall_user_token where user_id = ?",
                firstUnlockedUser().id);
        MapRow user = firstUnlockedUser();
        userId = user.id;
        loginName = user.loginName;
        storedPasswordMd5 = user.passwordMd5;
        // 每个测试用全新 token + 相对计数（关键段前 clearInvocations），
        // 不依赖 Mockito 对 @MockitoSpyBean 的跨测试重置行为
    }

    @AfterEach
    void cleanup() {
        // 测试期间产生的 DB token 行与 Redis key 全部清掉
        jdbcTemplate.update("delete from tb_newbee_mall_user_token where user_id = ?", userId);
        for (String token : usedTokens) {
            redisTemplate.delete(KEY_PREFIX + token);
        }
        usedTokens.clear();
    }

    // ==================================================================
    // 测试1：缓存命中 —— 第二次 resolve 0 次查库（改造的意义所在）
    // ==================================================================
    @Test
    void secondResolve_hitsCache_noMoreDbQueries() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));

        // 预热：首次 resolve 走DB并回填缓存
        MallUser first = resolve(token);
        assertNotNull(first);
        // 关键段：清零计数 → 第二次 resolve 必须 0 次查库
        clearInvocations(tokenMapper, mallUserMapper);
        MallUser second = resolve(token);
        assertEquals(first.getUserId(), second.getUserId());
        verify(tokenMapper, times(0)).selectByToken(anyString()); // ← 缓存命中，token表0次
        verify(mallUserMapper, times(0)).selectByPrimaryKey(userId); // ← 用户表也0次
    }

    // ==================================================================
    // 测试2：登出 —— DB行删除 + 缓存踢除，旧token当场失效（不能复活）
    // ==================================================================
    @Test
    void logout_evictsCache_oldTokenDiesImmediately() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        resolve(token); // 预热缓存
        clearInvocations(tokenMapper, mallUserMapper); // 相对计数：只看此后新增的查库

        Boolean logoutResult = userService.logout(userId);
        assertEquals(Boolean.TRUE, logoutResult);
        // DB行已删 + Redis key 已踢
        org.junit.jupiter.api.Assertions.assertNull(redisTemplate.opsForValue().get(KEY_PREFIX + token));

        // 再拿旧token请求 → 业务异常（非静默通过）
        NewBeeMallException ex = assertThrows(NewBeeMallException.class, () -> resolve(token));
        assertEquals(ServiceResultEnum.TOKEN_EXPIRE_ERROR.getResult(), ex.getMessage());
        verify(tokenMapper, times(1)).selectByToken(anyString()); // 被迫查DB一次（缓存已踢）
    }

    // ==================================================================
    // 测试3：重新登录 —— 换发新token时旧token必须同步作废（含缓存踢除）
    // ==================================================================
    @Test
    void relogin_killsOldToken_evenIfItWasCached() throws Exception {
        String oldToken = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        resolve(oldToken); // 旧token进缓存

        // 真实重登（DB换发新token）
        String newToken = userService.login(loginName, storedPasswordMd5);
        assertNotNull(newToken);
        usedTokens.add(newToken);
        org.junit.jupiter.api.Assertions.assertNotEquals(oldToken, newToken);

        // 旧token尽管曾入缓存，也必须死掉
        assertThrows(NewBeeMallException.class, () -> resolve(oldToken));
        // 新token可用（走DB并回填缓存）
        MallUser user = resolve(newToken);
        assertEquals(userId, user.getUserId());
    }

    // ==================================================================
    // 测试4：缓存路径保留封号校验 —— 缓存快照里 lockedFlag=1 也拦
    // ==================================================================
    @Test
    void cachePath_stillBlocksLockedUser() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        // 手工造一个"被封号"的缓存快照（模拟用户在缓存有效期内被管理员封号）
        MallUser lockedUser = resolve(token);
        lockedUser.setLockedFlag((byte) 1);
        tokenCache.put(token, lockedUser, new Date(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)));

        NewBeeMallException ex = assertThrows(NewBeeMallException.class, () -> resolve(token));
        assertEquals(ServiceResultEnum.LOGIN_USER_LOCKED_ERROR.getResult(), ex.getMessage());
    }

    // ======================== 脚手架 ========================

    private static class MapRow {
        Long id;
        String loginName;
        String passwordMd5;
    }

    private MapRow firstUnlockedUser() {
        MapRow row = new MapRow();
        jdbcTemplate.query(
                "select user_id, login_name, password_md5 from tb_newbee_mall_user where locked_flag = 0 order by user_id limit 1",
                rs -> {
                    row.id = rs.getLong("user_id");
                    row.loginName = rs.getString("login_name");
                    row.passwordMd5 = rs.getString("password_md5");
                });
        assertNotNull(row.id, "库里必须至少有一个未锁定用户（检查 schema 是否导入）");
        return row;
    }

    /** 直接插一条 token 行（绕开登录密码，专注测缓存链路），返回token */
    private String insertTokenRow(long ttlSeconds) {
        String token = SystemUtil.genToken(String.valueOf(System.nanoTime()));
        usedTokens.add(token);
        jdbcTemplate.update(
                "insert into tb_newbee_mall_user_token (user_id, token, expire_time) " +
                        "values (?, ?, date_add(now(), interval ? second))",
                userId, token, ttlSeconds);
        return token;
    }

    /** 模拟一次"带着token头的请求过解析器"（MVC 解析阶段的等价直调） */
    private MallUser resolve(String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("token", token);
        NativeWebRequest webRequest = new ServletWebRequest(request);
        Method dummy = getClass().getDeclaredMethod("annotated", MallUser.class);
        org.springframework.core.MethodParameter parameter = new org.springframework.core.MethodParameter(dummy, 0);
        return (MallUser) resolver.resolveArgument(parameter, null, webRequest, null);
    }

    /** 供 MethodParameter 反射读取 @TokenToMallUser 注解的假方法 */
    @SuppressWarnings("unused")
    void annotated(@TokenToMallUser MallUser user) {
    }
}
