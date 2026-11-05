package ltd.newbee.mall.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.newbee.mall.entity.AdminUserToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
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
 * 5. evict 收口（11-05 新增，前台暂无）：立即删 + 1s 延迟双删 + 失败 EVICT_FAILED 告警日志，
 *    不抛异常——Redis 只是加速器，不进成败判定圈。
 */
@Component
public class AdminUserTokenCache {

    private static final Logger log = LoggerFactory.getLogger(AdminUserTokenCache.class);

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

    /**
     * 显式失效（登出/换发/改密三处调用）。丐版双删：立即删 + 1s 后补删。
     * 第一脚失败 log.warn 不抛（EVICT_FAILED 可挂日志报警，人工 DEL 能截断 TTL 窗口）；
     * 第二脚收两样东西——in-flight 读的迟到回填（y）、第一脚的瞬时失败（z）。
     * 1s = 盖过读路径尾部（GC/网络抖动可拖到几百毫秒）与压住瞬时 z 窗口的平衡点；
     * 第二脚失败或进程在 1s 内崩溃，都只是退化回单删（有 TTL 兜底），不会更糟。
     */
    public void evict(String token) {
        if (token == null) {
            return;
        }
        String key = KEY_PREFIX + token;
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("EVICT_FAILED key={}", key, e);
        }
        CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> {
            try {
                redisTemplate.delete(key);
            } catch (Exception e) {
                log.warn("EVICT_RETRY_FAILED key={}", key, e);
            }
        });
    }
}
