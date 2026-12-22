package com.wendao.controller;

import cn.hutool.log.StaticLog;
import com.wendao.config.PayProConfig;
import com.wendao.entity.Order;
import com.wendao.exception.ApiException;
import com.wendao.model.ResponseVO;
import com.wendao.common.utils.*;
import com.wendao.enums.OrderStatesEnum;
import com.wendao.model.req.GetOrderListReq;
import com.wendao.model.req.OpenApiOrderReq;
import com.wendao.model.req.OrderReq;
import com.wendao.model.req.ConfirmPaidReq;
import com.wendao.model.resp.PaymentConfirmationResp;
import com.wendao.service.PaymentConfirmationService;
import com.wendao.model.resp.AddOrderResp;
import com.wendao.model.resp.OpenApiOrderResp;
import com.wendao.service.OrderService;
import com.baomidou.mybatisplus.core.metadata.IPage;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheConfig;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.concurrent.TimeUnit;

/**
 */
@Controller
@Api(tags = "开放接口",description = "订单管理")
@CacheConfig(cacheNames = "order")
public class OrderController {

    private static final Logger log= LoggerFactory.getLogger(OrderController.class);

    @Autowired
    private OrderService orderService;

    @Autowired
    private PaymentConfirmationService paymentConfirmationService;

    @PostMapping("/order/confirm-paid")
    @ResponseBody
    public ResponseVO<PaymentConfirmationResp> confirmPaid(@RequestBody @Validated ConfirmPaidReq request) {
        return ResponseVO.successResponse(paymentConfirmationService.confirm(request));
    }

    @GetMapping("/order/payment-confirmation")
    @ResponseBody
    public ResponseVO<PaymentConfirmationResp> paymentConfirmation(@RequestParam String orderId,
            @RequestHeader(value = "X-Payment-Confirm-Token", required = false) String token) {
        return ResponseVO.successResponse(paymentConfirmationService.status(orderId, token));
    }

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private EmailUtils emailUtils;

    @Autowired
    PayProConfig payProConfig;

    private static boolean matchesSecret(String provided, String expected) {
        if (StringUtils.isBlank(provided) || StringUtils.isBlank(expected)) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8)
        );
    }

    private String configuredAdminToken() {
        return payProConfig != null && payProConfig.getToken() != null
                ? payProConfig.getToken().getValue()
                : null;
    }

    @RequestMapping(value = "/order/list")
    @ApiOperation(value = "获取支付数据列表")
    @ResponseBody
    public ResponseVO<IPage<Order>> getOrderList(@RequestBody GetOrderListReq req){
        IPage<Order> ipage = orderService.list(req);
        return ResponseVO.successResponse(ipage);
    }

    @RequestMapping(value = "/order/state/{id}",method = RequestMethod.GET)
    @ApiOperation(value = "获取支付状态")
    @ResponseBody
    public ResponseVO getOrderState(@PathVariable String id){
        Order order=null;
        try {
            order = orderService.getOrderById(id);
        }catch (Exception e){
            return ResponseVO.errorResponse("获取支付数据失败");
        }
        if (order == null) {
            return ResponseVO.errorResponse(404, "订单不存在");
        }

        // 检查订单是否已过期
        if (order.getPaymentConfirmedAt() == null && order.getExpireTime() != null
                && order.getExpireTime().before(new Date())
                && (Integer.valueOf(0).equals(order.getState()) || Integer.valueOf(4).equals(order.getState()))) {
            // 如果订单状态是待支付，则更新为已过期
            if (order.getState().equals(OrderStatesEnum.WAIT_PAY.getState())) {
                order.setState(OrderStatesEnum.EXPIRED.getState());
                orderService.updateOrder(order);
            }
            return ResponseVO.successResponse(OrderStatesEnum.EXPIRED.getState());
        }

        return ResponseVO.successResponse(order.getState());
    }

    @RequestMapping(value = "/order/{id}",method = RequestMethod.GET)
    @ApiOperation(value = "获取支付数据")
    @ResponseBody
    public ResponseVO<Object> getPayData(@PathVariable String id,
                                     @RequestParam String token){

        /** 比对连接上的token和redis中的是否一致*/
        String temp = redisTemplate.opsForValue().get(id);
        if (!matchesSecret(token, temp)) {
            return ResponseVO.errorResponse("无效的Token或链接");
        }
        Order order = null;
        try {
            order = orderService.getOrderById(getOrderId(id));
        }catch (Exception e){
            StaticLog.error(e);
            return ResponseVO.errorResponse("获取支付数据失败");
        }
        if (order == null) {
            return ResponseVO.errorResponse(404, "订单不存在");
        }
        return ResponseVO.successResponse(order);
    }

    @RequestMapping(value = "/order/add",method = RequestMethod.POST)
    @ApiOperation(value = "添加支付订单")
    @ResponseBody
    public ResponseVO<AddOrderResp> addOrder(@RequestBody @Validated OrderReq orderReq, HttpServletRequest request){
        String agent = request.getHeader("user-agent");
        orderReq.setDevice(agent);
        return orderService.addOrder(orderReq, request);
    }

    @RequestMapping(value = "/order/edit",method = RequestMethod.POST)
    @ApiOperation(value = "编辑支付订单")
    @ResponseBody
    @CacheEvict(key = "#id")
    public ResponseVO editOrder(@ModelAttribute Order order,
                                  @RequestParam String id,
                                  @RequestParam String token){

        String temp = redisTemplate.opsForValue().get(id);
        if (!matchesSecret(token, temp)) {
            return ResponseVO.errorResponse("无效的Token或链接");
        }

        try {
            // Strictly update the token-verified order id and only allow-listed editable fields
            Order existing = orderService.getOrderById(getOrderId(id));
            if (existing == null) {
                return ResponseVO.errorResponse(404, "订单不存在");
            }
            if (order.getNickName() != null) {
                existing.setNickName(order.getNickName());
            }
            if (order.getMoney() != null) {
                existing.setMoney(order.getMoney());
            }
            if (StringUtils.isNotBlank(order.getPayType())) {
                existing.setPayType(order.getPayType());
            }
            if (order.getDescription() != null) {
                existing.setDescription(order.getDescription());
            }
            if (order.getEmail() != null) {
                existing.setEmail(order.getEmail());
            }
            if (StringUtils.isNotBlank(order.getTime())) {
                existing.setCreateTime(StringUtils.getDate(order.getTime()));
            }
            orderService.updateOrder(existing);
        }catch (Exception e){
            return ResponseVO.errorResponse("编辑支付订单失败");
        }
        return ResponseVO.successResponse();
    }

    /**
     * @description 审核通过。
     * @param id, token, myToken, model
     * @return java.lang.String
    */
    @RequestMapping(value = "/order/pass",method = RequestMethod.GET)
    @ApiOperation(value = "审核通过支付订单")
    @CacheEvict(key = "#id")
    public String pass(@RequestParam String id,
                         @RequestParam String token,
                         @RequestParam String myToken,
                         Model model){

        String temp = redisTemplate.opsForValue().get(id);
        if (!matchesSecret(token, temp)) {
            model.addAttribute("errorMsg", "无效的Token或链接");
            return "error";
        }
        if (!matchesSecret(myToken, configuredAdminToken())) {
            model.addAttribute("errorMsg", "您未通过二次验证");
            return "error";
        }
        try {
            //通知回调
            orderService.pass(id);
            StaticLog.info("通过了{}",id);
        }catch (Exception e){
            model.addAttribute("errorMsg","处理数据出错");
            return "error";
        }
        return "redirect:/success";
    }

    @RequestMapping(value = "/order/back",method = RequestMethod.GET)
    @ApiOperation(value = "审核驳回支付订单")
    @CacheEvict(key = "#id")
    public String backPay(@RequestParam String id,
                          @RequestParam String token,
                          @RequestParam String myToken,
                          Model model){

        String temp = redisTemplate.opsForValue().get(id);
        if (!matchesSecret(token, temp)) {
            model.addAttribute("errorMsg", "无效的Token或链接");
            return "error";
        }
        if (!matchesSecret(myToken, configuredAdminToken())) {
            model.addAttribute("errorMsg", "您未通过二次验证");
            return "error";
        }
        try {
            Order order = orderService.getOrderById(getOrderId(id));
            if (order == null) {
                model.addAttribute("errorMsg", "订单不存在");
                return "error";
            }
            orderService.changeOrderState(getOrderId(id), OrderStatesEnum.FAIL_PAY.getState());
            if (StringUtils.isNotBlank(order.getEmail()) && EmailUtils.checkEmail(order.getEmail())) {
                emailUtils.sendTemplateMail(payProConfig.getEmail().getSender(), order.getEmail(), "【" + payProConfig.getTitle() + "】支付失败通知", "order-fail", order);
            }
        }catch (Exception e){
            model.addAttribute("errorMsg","处理数据出错");
            return "error";
        }
        return "redirect:/success";
    }

    @RequestMapping(value = "/order/del",method = RequestMethod.GET)
    @ApiOperation(value = "删除支付订单")
    @ResponseBody
    @CacheEvict(key = "#id")
    public ResponseVO<Object> dePay(@RequestParam String id,
                                 @RequestParam String token){

        String temp = redisTemplate.opsForValue().get(id);
        if (!matchesSecret(token, temp)) {
            return ResponseVO.errorResponse("无效的Token或链接");
        }
        try {
            Order order = orderService.getOrderById(getOrderId(id));
            if (order == null) {
                return ResponseVO.errorResponse(404, "订单不存在");
            }
            orderService.delOrder(getOrderId(id));
        }catch (Exception e){
            log.error(e.getMessage());
            return ResponseVO.errorResponse("删除支付订单失败");
        }
        return ResponseVO.successResponse();
    }

    /**
     * 数据统计
     * @return
     */
    @RequestMapping(value = "/order/statistic",method = RequestMethod.POST)
    @ResponseBody
    public ResponseVO<Object> statistic(@RequestParam Integer type,
                                    @RequestParam(required = false) String start,
                                    @RequestParam(required = false) String end,
                                    @RequestParam String myToken){

        if (!matchesSecret(myToken, configuredAdminToken())) {
            return ResponseVO.errorResponse("二次密码验证不正确");
        }
        return ResponseVO.successResponse(orderService.statistic(type, start, end));
    }

    public String getOrderId(String id){
        return id;
    }

    @PostMapping("/api/openapi/add")
    @ApiOperation(value = "创建OpenApi订单", notes = "OpenApi通过此接口创建支付订单")
    @ResponseBody
    public ResponseVO<OpenApiOrderResp> createOpenApiOrder(@RequestBody @Validated OpenApiOrderReq req) {
        try {
            log.info("收到OpenApi订单创建请求 - 订单号: {}, 金额: {}, 支付方式: {}",
                    req.getOrderNo(), req.getAmount(), req.getPayType());

            OpenApiOrderResp resp = orderService.createOpenApiOrder(req);

            log.info("OpenApi订单创建成功 - 订单ID: {}, 订单号: {}", resp.getOrderId(), resp.getOrderNo());

            return new ResponseVO<>(ApiException.ErrorCode.SUCCESS, "success", resp);
        } catch (ApiException e) {
            log.warn("OpenApi订单创建失败 - 错误码: {}, 错误信息: {}", e.getCode(), e.getMessage());
            return new ResponseVO<>(e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("OpenApi订单创建系统异常", e);
            return new ResponseVO<>(ApiException.ErrorCode.SYSTEM_ERROR, "系统内部异常");
        }
    }

    @PostMapping("/getPayMethods")
    @ApiOperation(value = "获取支付信息配置", notes = "获取支付信息配置")
    @ResponseBody
    public ResponseVO<PayProConfig.PayMethod> getPayMethods() {
        return ResponseVO.successResponse(payProConfig.getPayMethods());
    }
}
