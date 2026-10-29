package ltd.newbee.mall.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.newbee.mall.entity.MallUser;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.concurrent.TimeUnit;

/**
 * 前台用户 token → MallUser 的 Redis 缓存。
 *
 * 设计取舍（改造时留的三个决策点，改前想清楚）：
 * 1. 只缓存"用户快照"——所有写操作都不经这里，缓存只服务鉴权读；
 * 2. TTL = min(token剩余有效期, 10分钟)——剩余有效期防"缓存比token活得久"，
 *    10分钟上限给"封号/改密"类变更一个可接受的失效窗口（换取读路径免查库）；
 * 3. 所有 Redis 操作 try/catch 兜底——缓存是加速器，不是依赖品，
 *    Redis 挂了自动退化回"每请求查库"的老路径，主流程不能陪葬。
 */
@Component
public class MallUserTokenCache {

    private static final String KEY_PREFIX = "mall:token:";
    private static final long MAX_TTL_SECONDS = 10 * 60;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public MallUserTokenCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /** 未命中/过期/Redis故障 一律返回 null，由调用方走 DB 兜底 */
    public MallUser get(String token) {
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + token);
            if (json == null) {
                return null;
            }
            return objectMapper.readValue(json, MallUser.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** put 失败只丢一次缓存机会，不影响主流程 */
    public void put(String token, MallUser user, Date tokenExpireTime) {
        try {
            long remainingSeconds = (tokenExpireTime.getTime() - System.currentTimeMillis()) / 1000;
            if (remainingSeconds <= 0) {
                return; // 已过期的不入库
            }
            long ttl = Math.min(remainingSeconds, MAX_TTL_SECONDS);
            redisTemplate.opsForValue().set(KEY_PREFIX + token,
                    objectMapper.writeValueAsString(user), ttl, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    /** 登出/换发新token时的显式失效——不删就会造成"已失效token靠缓存复活" */
    public void evict(String token) {
        try {
            if (token != null) {
                redisTemplate.delete(KEY_PREFIX + token);
            }
        } catch (Exception ignored) {
        }
    }
}
