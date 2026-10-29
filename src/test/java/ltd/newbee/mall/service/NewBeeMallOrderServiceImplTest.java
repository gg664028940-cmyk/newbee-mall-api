package ltd.newbee.mall.service;

import ltd.newbee.mall.api.mall.vo.NewBeeMallShoppingCartItemVO;
import ltd.newbee.mall.common.Constants;
import ltd.newbee.mall.common.NewBeeMallException;
import ltd.newbee.mall.common.ServiceResultEnum;
import ltd.newbee.mall.dao.MallUserMapper;
import ltd.newbee.mall.dao.NewBeeMallGoodsMapper;
import ltd.newbee.mall.dao.NewBeeMallOrderItemMapper;
import ltd.newbee.mall.entity.MallUser;
import ltd.newbee.mall.entity.MallUserAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;

/**
 * 下单主链路集成测试（真库 newbee_mall_db_v2）
 *
 * 三个测试对应 saveOrder 的三种命运：
 * 1. 成功：订单 + 订单项 + 地址快照落库，扣库存，清购物车
 * 2. 库存不足：校验先行，任何写库都没有发生
 * 3. 写到一半失败（订单项落库失败）：事务回滚，前几步的写库全部抵消
 */
@SpringBootTest
class NewBeeMallOrderServiceImplTest {

    @Autowired
    private NewBeeMallOrderService orderService;
    @Autowired
    private NewBeeMallShoppingCartService shoppingCartService;
    @Autowired
    private MallUserMapper mallUserMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 只有测试3需要：把"订单项落库"伪装成失败（返回0），
     * 模拟真实世界里第4张表写不进去的场景，用于验证事务回滚。
     */
    @MockitoSpyBean
    private NewBeeMallOrderItemMapper orderItemMapper;

    /**
     * 测试4b使用：把"批量扣库存"伪装成部分成功（2件商品只扣了1件，返回1），
     * 模拟并发世界里另一笔订单在你涉及第二件商品前抢先扣走的形态。
     */
    @MockitoSpyBean
    private NewBeeMallGoodsMapper goodsMapper;

    private Long userId;
    private long baseMaxOrderId;

    private static final String TEST_GOODS_NAME_PREFIX = "TEST-";
    private static final String TEST_ADDRESS_DETAIL = "测试地址-下单集成测试";

    @BeforeEach
    void setUp() {
        // 动态找一个未锁定的真实用户，避免依赖写死的主键
        userId = jdbcTemplate.queryForObject(
                "select user_id from tb_newbee_mall_user where locked_flag = 0 order by user_id limit 1",
                Long.class);
        assertNotNull(userId, "库里必须至少有一个未锁定用户（检查 schema 是否导入）");
        // 记录该用户现有最大订单号，用于测试后只清理"本次新增"的订单
        baseMaxOrderId = jdbcTemplate.queryForObject(
                "select coalesce(max(order_id), 0) from tb_newbee_mall_order where user_id = ?",
                Long.class, userId);
    }

    @AfterEach
    void cleanupTestRows() {
        // 1) 删除本次测试新增的订单及其从表（订单项、地址快照）
        jdbcTemplate.update(
                "delete from tb_newbee_mall_order_item where order_id in " +
                        "(select order_id from (select order_id from tb_newbee_mall_order where user_id = ? and order_id > ?) t)",
                userId, baseMaxOrderId);
        jdbcTemplate.update(
                "delete from tb_newbee_mall_order_address where order_id in " +
                        "(select order_id from (select order_id from tb_newbee_mall_order where user_id = ? and order_id > ?) t)",
                userId, baseMaxOrderId);
        jdbcTemplate.update(
                "delete from tb_newbee_mall_order where user_id = ? and order_id > ?",
                userId, baseMaxOrderId);
        // 2) 删除测试商品及其购物项（物理删除，不留垃圾）
        List<Long> testGoodsIds = jdbcTemplate.queryForList(
                "select goods_id from tb_newbee_mall_goods_info where goods_name like ?",
                Long.class, TEST_GOODS_NAME_PREFIX + "%");
        for (Long goodsId : testGoodsIds) {
            jdbcTemplate.update("delete from tb_newbee_mall_shopping_cart_item where goods_id = ?", goodsId);
            jdbcTemplate.update("delete from tb_newbee_mall_goods_info where goods_id = ?", goodsId);
        }
    }

    // ==================================================================
    // 测试1：成功下单 —— 四张表各就各位
    // ==================================================================
    @Test
    @Transactional
    void saveOrder_success_allSideEffectsPresent() {
        // 给定：一个库存50的在售商品，购物车里放了3件
        Long goodsId = insertTestGoods("success", 50);
        Long cartItemId = insertCartItem(goodsId, 3);
        List<NewBeeMallShoppingCartItemVO> items = settleItems(cartItemId);
        assertEquals(1, items.size(), "结算购物项应恰有1条");

        // 当：下单
        String orderNo = orderService.saveOrder(loginMallUser(), anyAddress(), items);

        // 则：返回订单号，且订单头/订单项/地址快照/库存/购物车 五处全部正确
        assertNotNull(orderNo);
        Map<String, Object> order = jdbcTemplate.queryForMap(
                "select order_id, user_id, total_price, order_status from tb_newbee_mall_order where order_no = ?",
                orderNo);
        long orderId = ((Number) order.get("order_id")).longValue();
        assertEquals(userId.longValue(), ((Number) order.get("user_id")).longValue());
        // 测试商品 selling_price=100，3件 → 总价300（单位：分）
        assertEquals(300L, ((Number) order.get("total_price")).longValue());
        assertEquals(0, ((Number) order.get("order_status")).intValue(), "新订单应为待支付(0)");

        // 订单项快照：1行，goods_id/orderId 挂对
        assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_order_item where order_id = ? and goods_id = ? and goods_count = 3",
                Integer.class, orderId, goodsId));

        // 地址快照：1行，地址内容从入参复制
        assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_order_address where order_id = ? and detail_address = ?",
                Integer.class, orderId, TEST_ADDRESS_DETAIL));

        // 库存扣减：50 → 47
        assertEquals(47L, queryStock(goodsId));

        // 购物车：V2 改为软删除（deleteBatch = update is_deleted=1），物理行仍在，
        // 但所有购物车查询都过滤 is_deleted=0，对用户而言等于"已移除"
        assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_shopping_cart_item where cart_item_id = ? and is_deleted = 1",
                Integer.class, cartItemId), "应被软删除标记 is_deleted=1");
    }

    // ==================================================================
    // 测试2：库存不足 —— 校验先行，一个字都没写进库
    // ==================================================================
    @Test
    @Transactional
    void saveOrder_insufficientStock_throwsBeforeAnyWrite() {
        Long goodsId = insertTestGoods("nostock", 5);
        Long cartItemId = insertCartItem(goodsId, 9999); // 买9999件，远超库存5
        List<NewBeeMallShoppingCartItemVO> items = settleItems(cartItemId);
        long ordersBefore = countOrders();

        // 当：下单 → 抛"库存不足！"，且这是在校验阶段，未执行任何写库
        NewBeeMallException ex = assertThrows(NewBeeMallException.class,
                () -> orderService.saveOrder(loginMallUser(), anyAddress(), items));
        assertEquals(ServiceResultEnum.SHOPPING_ITEM_COUNT_ERROR.getResult(), ex.getMessage());

        // 则：三个"没发生"——库存没扣、购物车没删、订单没生成
        assertEquals(5L, queryStock(goodsId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_shopping_cart_item where cart_item_id = ?",
                Integer.class, cartItemId));
        assertEquals(ordersBefore, countOrders());
    }

    // ==================================================================
    // 测试3：写到一半失败 —— 事务回滚，前功尽弃才是 @Transactional 的意义
    // ==================================================================
    @Test
    void saveOrder_dbFailureMidway_rollsBackEverything() {
        Long goodsId = insertTestGoods("rollback", 50);
        Long cartItemId = insertCartItem(goodsId, 1);
        List<NewBeeMallShoppingCartItemVO> items = settleItems(cartItemId);
        long stockBefore = queryStock(goodsId);
        long ordersBefore = countOrders();

        // 模拟订单项落库失败（insertBatch 返回0，等于DB写入0行）
        doReturn(0).when(orderItemMapper).insertBatch(anyList());

        // 当：下单 → 走到"订单项落库"这一步失败抛异常
        NewBeeMallException ex = assertThrows(NewBeeMallException.class,
                () -> orderService.saveOrder(loginMallUser(), anyAddress(), items));
        // 失败发生在最后的 insertBatch 环节，此时前面的写库已经执行：
        // 删购物车 → 扣库存 → 插订单头，然后订单项插不进去 → fail()
        assertNotNull(ex.getMessage());

        // 则：事务回滚，三步写库全部抵消（用全新连接查询 = 只看已提交的数据）
        assertEquals(stockBefore, queryStock(goodsId), "库存应回滚到50");
        assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_shopping_cart_item where cart_item_id = ? and is_deleted = 0",
                Integer.class, cartItemId), "购物车项应回滚回来(is_deleted 回到0)");
        assertEquals(ordersBefore, countOrders(), "订单不应落库");
    }

    // ==================================================================
    // 测试4：多件商品购物车，一件够库存一件不够 → 必须整体失败（防部分扣库=超卖）
    // ==================================================================
    @Test
    @Transactional
    void saveOrder_partialStockInsufficient_wholeOrderFails_regardlessOfItemPosition() {
        long ordersBefore = countOrders();
        for (boolean insufficientFirst : new boolean[]{true, false}) {
            // 每轮造新商品（名字不同），goods A 库存充足、goods B 库存不足
            Long enoughId = insertTestGoods("enough" + (insufficientFirst ? "-first" : "-second"), 50);
            Long insufficientId = insertTestGoods("insufficient" + (insufficientFirst ? "-first" : "-second"), 1);
            Long cartEnough = insertCartItem(enoughId, 1);
            Long cartInsuff = insertCartItem(insufficientId, 3);

            // 按位置组装：先加不足的或先加足够的，覆盖两种顺序
            List<NewBeeMallShoppingCartItemVO> items = new ArrayList<>();
            if (insufficientFirst) {
                items.addAll(settleItems(cartInsuff));
                items.addAll(settleItems(cartEnough));
            } else {
                items.addAll(settleItems(cartEnough));
                items.addAll(settleItems(cartInsuff));
            }
            String step = insufficientFirst ? "[不足在前]" : "[足够在前]";

            // 当:下单（形态A：数量3 > 库存1 → 校验阶段即抛"库存不足！"，整单回滚。
            // "校验全过、扣库才因并发失败"的形态由测试5的行锁时序覆盖）
            try {
                orderService.saveOrder(loginMallUser(), anyAddress(), items);
            } catch (NewBeeMallException expected) {
                // 预期路径
            }
            assertEquals(ordersBefore, countOrders(), step + " 任一件不足，整单都不能落库");
            assertEquals(50L, queryStock(enoughId), step + " 够库存商品的库存不该被扣");
            assertEquals(1L, queryStock(insufficientId), step + " 不足库存商品保持原样");
            assertEquals(2, jdbcTemplate.queryForObject(
                    "select count(*) from tb_newbee_mall_shopping_cart_item where cart_item_id in (?, ?) and is_deleted = 0",
                    Integer.class, cartEnough, cartInsuff), step + " 两件购物项都应保留");
        }
    }

    // ==================================================================
    // 测试4b：批量扣库"部分成功"(2件只扣了1件) → 必须整体失败，不允许放行
    // 这是并发世界的真实形态，单线程造不出 —— 用 SpyBean 定点模拟。
    // 注意：验证"回滚后"的世界必须用真实服务事务（不能套测试级 @Transactional，
    // 否则 Service 抛异常只会把测试事务标记 rollback-only，断言看到的是脏现场）
    // ==================================================================
    @Test
    void saveOrder_partialStockUpdateDetected_wholeOrderFails() {
        // 两件商品库存都足够（否则校验先挂，测不到扣库环节）
        Long goodsA = insertTestGoods("partialA", 10);
        Long goodsB = insertTestGoods("partialB", 10);
        Long cartA = insertCartItem(goodsA, 2);
        Long cartB = insertCartItem(goodsB, 3);
        List<NewBeeMallShoppingCartItemVO> items = new ArrayList<>();
        items.addAll(settleItems(cartA));
        items.addAll(settleItems(cartB));
        long ordersBefore = countOrders();

        // 数据库"部分成功"：两件只扣到一件（受影响行数=1）
        doReturn(1).when(goodsMapper).updateStockNum(anyList());

        // 当：下单
        // 改造前：result=1, `1 < 1`=false → 放行继续建单 → 超卖漏洞
        // 改造后：result=1 < size=2 → 抛"库存不足！" → 整体回滚
        NewBeeMallException ex = assertThrows(NewBeeMallException.class,
                () -> orderService.saveOrder(loginMallUser(), anyAddress(), items),
                "部分扣库成功(1<2)必须被判定为整体失败");
        assertEquals(ServiceResultEnum.SHOPPING_ITEM_COUNT_ERROR.getResult(), ex.getMessage());

        // 则：整单回滚 —— 两件购物项都在、无订单落库
        assertEquals(2, jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_shopping_cart_item where cart_item_id in (?, ?) and is_deleted = 0",
                Integer.class, cartA, cartB));
        assertEquals(ordersBefore, countOrders(), "部分扣库不允许落订单");
    }

    // ==================================================================
    // 测试5：并发竞态 —— 最后10件，两个"用户"各买10件 → 恰好一单成功、库存清零不穿
    // ==================================================================
    @Test
    void saveOrder_race_lastStockExactlyOneWins() throws Exception {
        Long goodsId = insertTestGoods("race", 10);
        Long cartItemId = insertCartItem(goodsId, 10);
        // 主线程先取好购物项VO（两线程共享同一只读列表）
        final List<NewBeeMallShoppingCartItemVO> items = settleItems(cartItemId);
        long stockBefore = queryStock(goodsId);
        long ordersBefore = countOrders();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        List<String> successes = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        Runnable task = () -> {
            try {
                barrier.await(5, TimeUnit.SECONDS); // 两个线程同时冲线
                String orderNo = orderService.saveOrder(loginMallUser(), anyAddress(), items);
                successes.add(orderNo);
            } catch (Exception e) {
                failures.add(e);
            }
        };
        pool.submit(task);
        pool.submit(task);
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "并发下单应在30秒内结束");

        // 则：exactly-one-wins + 失败方是干净的业务异常（而非SQL报错）+ 库存恰为0不穿底
        assertEquals(1, successes.size(), "只有一个线程能成功下单");
        assertEquals(1, failures.size(), "另一个线程应失败");
        assertTrue(failures.get(0) instanceof NewBeeMallException,
                "失败应是业务异常(库存不足)，而不是数据库报错，实际: " + failures.get(0));
        assertEquals(ServiceResultEnum.SHOPPING_ITEM_COUNT_ERROR.getResult(), failures.get(0).getMessage());
        assertEquals(stockBefore - 10, queryStock(goodsId), "库存恰好扣到0，不能为负/超卖");
        assertEquals(ordersBefore + 1, countOrders(), "只能落库一单");
    }

    // ======================== 测试脚手架 ========================
    /** 克隆库里任意一行商品作为测试商品（不碰原数据），显式指定库存，状态=上架 */
    private Long insertTestGoods(String suffix, int stock) {
        Long categoryId = jdbcTemplate.queryForObject(
                "select goods_category_id from tb_newbee_mall_goods_info where goods_category_id > 0 order by goods_id limit 1",
                Long.class);
        String name = TEST_GOODS_NAME_PREFIX + suffix;
        jdbcTemplate.update(
                "insert into tb_newbee_mall_goods_info " +
                        "(goods_name, goods_intro, goods_category_id, goods_cover_img, goods_carousel, " +
                        "goods_detail_content, original_price, selling_price, stock_num, tag, goods_sell_status) " +
                        "values (?, ?, ?, ?, ?, ?, 100, 100, ?, 'test', ?)",
                name, "集成测试商品", categoryId, "/admin/dist/img/no-img.png",
                "/admin/dist/img/no-img.png", "test-content", stock, Constants.SELL_STATUS_UP);
        return jdbcTemplate.queryForObject(
                "select goods_id from tb_newbee_mall_goods_info where goods_name = ?",
                Long.class, name);
    }

    /** 给测试用户加一条购物车记录，返回 cart_item_id */
    private Long insertCartItem(Long goodsId, int count) {
        jdbcTemplate.update(
                "insert into tb_newbee_mall_shopping_cart_item (user_id, goods_id, goods_count) values (?, ?, ?)",
                userId, goodsId, count);
        return jdbcTemplate.queryForObject(
                "select cart_item_id from tb_newbee_mall_shopping_cart_item where user_id = ? and goods_id = ? order by cart_item_id desc limit 1",
                Long.class, userId, goodsId);
    }

    /** 走真实取数路径：Controller 结算时就是调 getCartItemsForSettle 拿购物项VO */
    private List<NewBeeMallShoppingCartItemVO> settleItems(Long cartItemId) {
        return shoppingCartService.getCartItemsForSettle(Collections.singletonList(cartItemId), userId);
    }

    private MallUser loginMallUser() {
        MallUser user = mallUserMapper.selectByPrimaryKey(userId);
        assertNotNull(user, "测试用户必须能查出来");
        return user;
    }

    private MallUserAddress anyAddress() {
        MallUserAddress address = new MallUserAddress();
        address.setUserId(userId);
        address.setUserName("测试收货人");
        address.setUserPhone("13000000000");
        address.setProvinceName("浙江省");
        address.setCityName("杭州市");
        address.setRegionName("西湖区");
        address.setDetailAddress(TEST_ADDRESS_DETAIL);
        address.setDefaultFlag((byte) 0);
        return address;
    }

    private long queryStock(Long goodsId) {
        return jdbcTemplate.queryForObject(
                "select stock_num from tb_newbee_mall_goods_info where goods_id = ?",
                Long.class, goodsId);
    }

    private long countOrders() {
        return jdbcTemplate.queryForObject(
                "select count(*) from tb_newbee_mall_order", Long.class);
    }
}
