package ltd.newbee.mall.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.newbee.mall.entity.AdminUserToken;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 管理端 token → AdminUserToken 的 Redis 缓存。
 *
 * 与前台 MallUserTokenCache 的对应与差异（改造对照点）：
 * 1. 缓存对象不同：前台解析器返回 MallUser（缓存"用户快照"），后台解析器返回
 *    AdminUserToken 本身（缓存"token 记录"）。缓存什么 = 缓存解析器最贵的那一查。
 * 2. key 前缀隔离：admin:token: 与 mall:token: 互不可见，防两端 token 混用。
 * 3. TTL 策略相同：min(token剩余有效期, 10分钟)，给"改密/登出"留失效窗口。
 * 4. 兜底策略相同：Redis 故障一律当未命中，退化回查库。
 */
@Component
public class AdminUserTokenCache {

    private static final String KEY_PREFIX = "admin:token:";
    private static final long MAX_TTL_SECONDS = 10 * 60;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public AdminUserTokenCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public AdminUserToken get(String token) {
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + token);
            if (json == null) {
                return null;
            }
            return objectMapper.readValue(json, AdminUserToken.class);
        } catch (Exception e) {
            return null;
        }
    }

    public void put(String token, AdminUserToken adminUserToken) {
        try {
            long remainingSeconds =
                    (adminUserToken.getExpireTime().getTime() - System.currentTimeMillis()) / 1000;
            if (remainingSeconds <= 0) {
                return;
            }
            long ttl = Math.min(remainingSeconds, MAX_TTL_SECONDS);
            redisTemplate.opsForValue().set(KEY_PREFIX + token,
                    objectMapper.writeValueAsString(adminUserToken), ttl, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    public void evict(String token) {
        try {
            if (token != null) {
                redisTemplate.delete(KEY_PREFIX + token);
            }
        } catch (Exception ignored) {
        }
    }
}
