package com.wendao.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wendao.config.PayProConfig;
import com.wendao.controller.OrderController;
import com.wendao.controller.PageController;
import com.wendao.entity.Order;
import com.wendao.exception.ApiException;
import com.wendao.mapper.OrderMapper;
import com.wendao.model.ResponseVO;
import com.wendao.model.req.GetOrderListReq;
import com.wendao.model.req.OpenApiOrderReq;
import com.wendao.service.impl.OrderServiceImpl;
import com.wendao.utils.OpenApiSignUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SecurityAndCallbackFixTest {

    private OpenApiSignUtil signUtil;

    @BeforeEach
    void setup() {
        signUtil = new OpenApiSignUtil();
        ReflectionTestUtils.setField(signUtil, "secretKey", "super_secret_test_key_999");
    }

    @AfterEach
    void cleanup() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void openApiCallbackSerializesAmountAsTwoDecimalStringMatchingSignatureAndRunsAfterCommit() {
        List<String> sentPayloads = new ArrayList<>();
        OrderServiceImpl service = new OrderServiceImpl() {
            @Override
            protected CallbackHttpResult sendCallbackHttp(String notifyUrl, String payload) {
                sentPayloads.add(payload);
                return new CallbackHttpResult(200, "success");
            }
        };
        OrderMapper mapper = mock(OrderMapper.class);
        ReflectionTestUtils.setField(service, "orderMapper", mapper);
        ReflectionTestUtils.setField(service, "openApiSignUtil", signUtil);

        Order order = new Order();
        order.setId("CN20261222TEST");
        order.setMoney(new BigDecimal("9.90"));
        order.setPayNum("7431");
        order.setState(0);
        order.setOrderSource("OPENAPI");
        order.setNotifyUrl("https://www.aioperis.com/api/pay/notify");
        when(mapper.selectById("CN20261222TEST")).thenReturn(order);
        when(mapper.approveOrder("CN20261222TEST")).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        assertEquals(1, service.pass("CN20261222TEST"));
        // Must NOT invoke outbound HTTP before DB commit
        assertTrue(sentPayloads.isEmpty());

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        assertEquals(1, sentPayloads.size());
        JSONObject parsed = JSONObject.parseObject(sentPayloads.get(0));
        // Wire JSON must contain "9.90" as exact 2-decimal string so all languages verify identically
        assertEquals("9.90", parsed.get("amount"));
        assertEquals("CN20261222TEST", parsed.getString("orderNo"));
        assertEquals("7431", parsed.getString("payNum"));

        Map<String, Object> verifyParams = new TreeMap<>();
        verifyParams.put("amount", parsed.getString("amount"));
        verifyParams.put("orderNo", parsed.getString("orderNo"));
        verifyParams.put("payNum", parsed.getString("payNum"));
        assertEquals(signUtil.generateSign(verifyParams), parsed.getString("sign"));
    }

    @Test
    void openApiCallbackFailureDoesNotThrowOrRollBackApprovalAndRetriesOnce() {
        List<Integer> attempts = new ArrayList<>();
        OrderServiceImpl service = new OrderServiceImpl() {
            @Override
            protected CallbackHttpResult sendCallbackHttp(String notifyUrl, String payload) {
                attempts.add(1);
                throw new RuntimeException("simulated network timeout");
            }
        };
        ReflectionTestUtils.setField(service, "openApiSignUtil", signUtil);

        assertDoesNotThrow(() -> service.callbackFaka("https://example.com/notify", "ORD-1", new BigDecimal("9.90"), "1234"));
        assertEquals(2, attempts.size());
    }

    @Test
    void openApiCallbackRejectsNonHttpSchemes() {
        List<String> calledUrls = new ArrayList<>();
        OrderServiceImpl service = new OrderServiceImpl() {
            @Override
            protected CallbackHttpResult sendCallbackHttp(String notifyUrl, String payload) {
                calledUrls.add(notifyUrl);
                return new CallbackHttpResult(200, "success");
            }
        };
        ReflectionTestUtils.setField(service, "openApiSignUtil", signUtil);

        service.callbackFaka("file:///etc/passwd", "ORD-2", new BigDecimal("9.90"), "1234");
        service.callbackFaka("", "ORD-3", new BigDecimal("9.90"), "1234");
        assertTrue(calledUrls.isEmpty());
    }

    @Test
    void openApiSignFailsClosedWhenSecretUnconfigured() {
        OpenApiSignUtil unconfigured = new OpenApiSignUtil();
        ReflectionTestUtils.setField(unconfigured, "secretKey", "");
        OpenApiOrderReq req = new OpenApiOrderReq();
        req.setOrderNo("ORD-1");
        req.setAmount(new BigDecimal("9.90"));
        req.setPayType("wechat");
        req.setSign("ANY");
        assertFalse(unconfigured.verifySign(req));
        assertThrows(IllegalStateException.class, () -> unconfigured.generateSign(Collections.singletonMap("a", "1")));
    }

    @Test
    void pageControllerAllowlistsViewsAndUsesAtomicScanTransitionWithoutWipingRedis() {
        PageController controller = new PageController();
        OrderService orderService = mock(OrderService.class);
        ReflectionTestUtils.setField(controller, "orderService", orderService);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("id", "PAID-ORDER-1");

        // Internal email templates and Thymeleaf injection payloads must be rejected back to index
        assertEquals("index", controller.showPage("payment-review", req));
        assertEquals("index", controller.showPage("order-success", req));
        assertEquals("index", controller.showPage("order-fail", req));
        assertEquals("index", controller.showPage("__${T(java.lang.Runtime).getRuntime()}__::.x", req));

        // Legitimate openAlipay calls markOrderScanned (atomic state 0 -> 4), never changeOrderState
        assertEquals("openAlipay", controller.showPage("openAlipay", req));
        verify(orderService, times(1)).markOrderScanned("PAID-ORDER-1");
        verify(orderService, never()).changeOrderState(anyString(), anyInt());

        // .html suffix routes remain supported
        assertEquals("payment", controller.showPage("payment.html", new MockHttpServletRequest()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void editOrderPreventsMassAssignmentAndIdMismatch() {
        OrderController controller = new OrderController();
        OrderService orderService = mock(OrderService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("ORD-REAL")).thenReturn("valid-redis-token");
        ReflectionTestUtils.setField(controller, "orderService", orderService);
        ReflectionTestUtils.setField(controller, "redisTemplate", redis);

        Order stored = new Order();
        stored.setId("ORD-REAL");
        stored.setState(0);
        stored.setNotifyUrl("https://trusted.example/notify");
        stored.setOrderSource("OPENAPI");
        stored.setPayNum("7431");
        when(orderService.getOrderById("ORD-REAL")).thenReturn(stored);

        // Attacker tries to overwrite id, state, notifyUrl, orderSource, payNum via form params
        Order injected = new Order();
        injected.setId("ORD-OTHER");
        injected.setState(1);
        injected.setNotifyUrl("https://evil.example/steal");
        injected.setOrderSource("OTHER");
        injected.setPayNum("0000");
        injected.setNickName("合法更新昵称");

        ResponseVO resp = controller.editOrder(injected, "ORD-REAL", "valid-redis-token");
        assertEquals(200, resp.getCode());

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderService).updateOrder(captor.capture());
        Order saved = captor.getValue();
        assertEquals("ORD-REAL", saved.getId());
        assertEquals(0, saved.getState());
        assertEquals("https://trusted.example/notify", saved.getNotifyUrl());
        assertEquals("OPENAPI", saved.getOrderSource());
        assertEquals("7431", saved.getPayNum());
        assertEquals("合法更新昵称", saved.getNickName());
    }

    @Test
    @SuppressWarnings("unchecked")
    void publicOrderListScrubsSensitiveFieldsAndCapsPageSize() {
        OrderServiceImpl service = new OrderServiceImpl();
        OrderMapper mapper = mock(OrderMapper.class);
        ReflectionTestUtils.setField(service, "orderMapper", mapper);

        Order sensitive = new Order();
        sensitive.setId("CN20261222SECRET");
        sensitive.setNickName("张三|wx_private_id");
        sensitive.setEmail("secret@example.com");
        sensitive.setDescription("内部备注");
        sensitive.setNotifyUrl("https://internal.example/webhook");
        sensitive.setUserId("U999");
        sensitive.setPayNum("8888");
        sensitive.setMoney(new BigDecimal("9.90"));
        sensitive.setState(1);
        sensitive.setCreateTime(new Date());

        Page<Order> fakePage = new Page<>(1, 50);
        fakePage.setRecords(Collections.singletonList(sensitive));
        when(mapper.selectPage(any(Page.class), any())).thenReturn(fakePage);

        GetOrderListReq req = new GetOrderListReq();
        req.setPageIndex(0);
        req.setPageSize(99999);
        req.setStates(Arrays.asList(0, 1, 2, 4));
        req.setKeyword("secret@example.com");

        service.list(req);

        ArgumentCaptor<Page<Order>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(mapper).selectPage(pageCaptor.capture(), any());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(50L, pageCaptor.getValue().getSize());

        assertEquals("", sensitive.getId());
        assertEquals("", sensitive.getEmail());
        assertEquals("", sensitive.getNickName());
        assertEquals("", sensitive.getDescription());
        assertNull(sensitive.getNotifyUrl());
        assertNull(sensitive.getUserId());
        assertNull(sensitive.getPayNum());
        assertEquals(new BigDecimal("9.90"), sensitive.getMoney());
    }

    @Test
    void getOrderStateHandlesMissingOrderWithoutNpe() {
        OrderController controller = new OrderController();
        OrderService orderService = mock(OrderService.class);
        when(orderService.getOrderById("MISSING")).thenReturn(null);
        ReflectionTestUtils.setField(controller, "orderService", orderService);

        ResponseVO resp = controller.getOrderState("MISSING");
        assertEquals(404, resp.getCode());
    }

    @Test
    void openApiRejectsNonHttpNotifyUrl() {
        OrderServiceImpl service = new OrderServiceImpl();
        ReflectionTestUtils.setField(service, "openApiSignUtil", signUtil);

        OpenApiOrderReq req = new OpenApiOrderReq();
        req.setOrderNo("ORD-SSRF");
        req.setAmount(new BigDecimal("9.90"));
        req.setPayType("wechat");
        req.setNotifyUrl("file:///etc/passwd");
        req.setTimestamp(System.currentTimeMillis());

        Map<String, Object> params = new TreeMap<>();
        params.put("orderNo", req.getOrderNo());
        params.put("amount", req.getAmount());
        params.put("payType", req.getPayType());
        params.put("notifyUrl", req.getNotifyUrl());
        params.put("timestamp", req.getTimestamp());
        req.setSign(signUtil.generateSign(params));

        ApiException ex = assertThrows(ApiException.class, () -> service.createOpenApiOrder(req));
        assertEquals(ApiException.ErrorCode.INVALID_PARAM, ex.getCode());
    }
}
