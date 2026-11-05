package ltd.newbee.mall.cache;

import ltd.newbee.mall.common.NewBeeMallException;
import ltd.newbee.mall.common.ServiceResultEnum;
import ltd.newbee.mall.config.annotation.TokenToAdminUser;
import ltd.newbee.mall.config.handler.TokenToAdminUserMethodArgumentResolver;
import ltd.newbee.mall.dao.NewBeeAdminUserTokenMapper;
import ltd.newbee.mall.entity.AdminUserToken;
import ltd.newbee.mall.service.AdminUserService;
import ltd.newbee.mall.util.SystemUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.ServletWebRequest;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 管理端 token 缓存链路测试（10.4 admin 刀）
 *
 * 与前台 TokenAuthCacheTest 的差异（对应 admin 鉴权三处不同）：
 * 1. 缓存对象是 AdminUserToken（解析器只查一张表）而非 MallUser；
 * 2. 失效点多一个：updatePassword 改密即作废登录态（前台无此机制）；
 * 3. admin 解析器无 locked 校验（表里有 locked 列但没人查），测试4改为改密失效。
 */
@SpringBootTest
class AdminTokenAuthCacheTest {

    @Autowired
    private TokenToAdminUserMethodArgumentResolver resolver;
    @Autowired
    private AdminUserService adminUserService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoSpyBean
    private NewBeeAdminUserTokenMapper tokenMapper;

    private Long adminUserId;
    private String loginUserName;
    private String storedPasswordMd5;
    private final Set<String> usedTokens = new HashSet<>();

    private static final String KEY_PREFIX = "admin:token:";
    private static final String NEW_PASSWORD_MD5 = "3d4f2bf07dc1be38b20cd6e469d9f74b"; // "654321"

    @BeforeEach
    void setUp() {
        jdbcTemplate.query(
                "select admin_user_id, login_user_name, login_password from tb_newbee_mall_admin_user where locked = 0 order by admin_user_id limit 1",
                rs -> {
                    adminUserId = rs.getLong("admin_user_id");
                    loginUserName = rs.getString("login_user_name");
                    storedPasswordMd5 = rs.getString("login_password");
                });
        assertNotNull(adminUserId, "库里必须至少有一个未锁定管理员（检查 schema 是否导入）");
    }

    @AfterEach
    void cleanup() {
        // 改密测试可能动了管理员密码——无条件还原
        jdbcTemplate.update(
                "update tb_newbee_mall_admin_user set login_password = ? where admin_user_id = ?",
                storedPasswordMd5, adminUserId);
        jdbcTemplate.update("delete from tb_newbee_mall_admin_user_token where admin_user_id = ?", adminUserId);
        for (String token : usedTokens) {
            redisTemplate.delete(KEY_PREFIX + token);
        }
        usedTokens.clear();
    }

    // ==================================================================
    // 测试1：缓存命中 —— 第二次 resolve 0 次查库
    // ==================================================================
    @Test
    void secondResolve_hitsCache_noMoreDbQueries() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));

        AdminUserToken first = resolve(token);
        assertNotNull(first);
        clearInvocations(tokenMapper);
        AdminUserToken second = resolve(token);
        assertEquals(first.getAdminUserId(), second.getAdminUserId());
        verify(tokenMapper, times(0)).selectByToken(anyString()); // ← 缓存命中，0次查库
    }

    // ==================================================================
    // 测试2：登出 —— DB行删除 + 缓存踢除，旧token当场失效（不能复活）
    // ==================================================================
    @Test
    void logout_evictsCache_oldTokenDiesImmediately() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        resolve(token); // 预热缓存
        clearInvocations(tokenMapper);

        assertEquals(Boolean.TRUE, adminUserService.logout(adminUserId));
        assertNull(redisTemplate.opsForValue().get(KEY_PREFIX + token), "登出必须同步踢缓存");

        NewBeeMallException ex = assertThrows(NewBeeMallException.class, () -> resolve(token));
        assertEquals(ServiceResultEnum.ADMIN_NOT_LOGIN_ERROR.getResult(), ex.getMessage());
        verify(tokenMapper, times(1)).selectByToken(anyString()); // 被迫查DB一次（缓存已踢）
    }

    // ==================================================================
    // 测试3：重新登录 —— 换发新token时旧token必须同步作废（含缓存踢除）
    // ==================================================================
    @Test
    void relogin_killsOldToken_evenIfItWasCached() throws Exception {
        String oldToken = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        resolve(oldToken); // 旧token进缓存

        // 真实重登（服务方约定：传的是MD5后的密码，与库中login_password等值匹配）
        String newToken = adminUserService.login(loginUserName, storedPasswordMd5);
        assertNotNull(newToken);
        assertNotEquals(oldToken, newToken);
        usedTokens.add(newToken);

        // 旧token尽管曾入缓存，也必须死掉
        assertThrows(NewBeeMallException.class, () -> resolve(oldToken));
        // 新token可用（走DB并回填缓存）
        AdminUserToken fresh = resolve(newToken);
        assertEquals(adminUserId, fresh.getAdminUserId());
    }

    // ==================================================================
    // 测试4：改密作废登录态 —— admin 特有的第三个失效点（DB删行 + 缓存踢除）
    // ==================================================================
    @Test
    void updatePassword_killsTokenAndCache() throws Exception {
        String token = insertTokenRow(TimeUnit.HOURS.toSeconds(48));
        resolve(token); // 预热缓存
        clearInvocations(tokenMapper);

        // 改密（原密码传MD5值、新密码传新MD5值——服务层明文等值比较）
        assertEquals(Boolean.TRUE,
                adminUserService.updatePassword(adminUserId, storedPasswordMd5, NEW_PASSWORD_MD5));

        assertNull(redisTemplate.opsForValue().get(KEY_PREFIX + token), "改密必须同步踢缓存");
        // DB行已删：任何路径都不会再认这个token
        NewBeeMallException ex = assertThrows(NewBeeMallException.class, () -> resolve(token));
        assertEquals(ServiceResultEnum.ADMIN_NOT_LOGIN_ERROR.getResult(), ex.getMessage());
    }

    // ======================== 脚手架 ========================

    /** 直接插一条 admin token 行（自愈：先清同管理员残留行，防跨测试/schema初始数据撞主键），返回 token */
    private String insertTokenRow(long ttlSeconds) {
        String token = SystemUtil.genToken(String.valueOf(System.nanoTime()));
        usedTokens.add(token);
        jdbcTemplate.update("delete from tb_newbee_mall_admin_user_token where admin_user_id = ?", adminUserId);
        jdbcTemplate.update(
                "insert into tb_newbee_mall_admin_user_token (admin_user_id, token, expire_time) " +
                        "values (?, ?, date_add(now(), interval ? second))",
                adminUserId, token, ttlSeconds);
        return token;
    }

    /** 模拟一次"带 token 头的请求过 admin 解析器" */
    private AdminUserToken resolve(String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("token", token);
        NativeWebRequest webRequest = new ServletWebRequest(request);
        Method dummy = getClass().getDeclaredMethod("annotated", AdminUserToken.class);
        org.springframework.core.MethodParameter parameter = new org.springframework.core.MethodParameter(dummy, 0);
        return (AdminUserToken) resolver.resolveArgument(parameter, null, webRequest, null);
    }

    @SuppressWarnings("unused")
    void annotated(@TokenToAdminUser AdminUserToken adminUserToken) {
    }
}
