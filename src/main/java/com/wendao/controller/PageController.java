package com.wendao.controller;

import com.wendao.common.utils.StringUtils;
import com.wendao.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;


/**
 */
@Controller
public class PageController {

    private static final Logger log = LoggerFactory.getLogger(PageController.class);

    /** Strict view-name allowlist prevents Thymeleaf view manipulation and internal email template exposure. */
    private static final Set<String> ALLOWED_PAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "index", "home", "recharge", "payment", "history", "help",
            "openAlipay", "success", "error", "statistic", "order-edit", "order-del"
    )));

    @Autowired
    private OrderService orderService;

    @RequestMapping("/")
    public String index(Model model){
        return "index";
    }

    @RequestMapping("/{page}")
    public String showPage(@PathVariable String page,
                           HttpServletRequest request){
        String viewName = page;
        if (viewName != null && viewName.endsWith(".html")) {
            viewName = viewName.substring(0, viewName.length() - 5);
        }
        if (viewName == null || !ALLOWED_PAGES.contains(viewName)) {
            return "index";
        }
        String id = request.getParameter("id");
        if ("openAlipay".equals(viewName) && StringUtils.isNotBlank(id)) {
            // 仅将待支付(0)订单原子更新为已扫码(4)，禁止覆盖已支付/已失败/已过期订单，也不再清空 Redis 锁
            try {
                orderService.markOrderScanned(id);
            } catch (Exception e) {
                log.warn("更新订单扫码状态失败: id={}", id, e);
            }
        }
        return viewName;
    }

    /**
     * 图标
     */
    @GetMapping({"favicon.ico", "favicon"})
    @ResponseBody
    public void favicon() {
    }
}
