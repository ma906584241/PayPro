package com.wendao.utils;

import cn.hutool.crypto.SecureUtil;
import com.wendao.model.req.OpenApiOrderReq;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Component
public class OpenApiSignUtil {

    private static final Logger log = LoggerFactory.getLogger(OpenApiSignUtil.class);

    @Value("${paypro.openapi.secret:}")
    private String secretKey;

    public String generateSign(Map<String, Object> params) {
        if (!StringUtils.hasText(secretKey)) {
            throw new IllegalStateException("paypro.openapi.secret 未配置");
        }
        List<String> keys = new ArrayList<>(params.keySet());
        Collections.sort(keys);

        StringBuilder sb = new StringBuilder();
        for (String key : keys) {
            Object value = params.get(key);
            if (value != null && !"".equals(value) && !"sign".equals(key)) {
                String valueStr;
                if (value instanceof BigDecimal) {
                    valueStr = ((BigDecimal) value).setScale(2, RoundingMode.HALF_UP).toPlainString();
                } else {
                    valueStr = value.toString();
                }
                sb.append(key).append("=").append(valueStr).append("&");
            }
        }
        sb.append("key=").append(secretKey);

        return SecureUtil.md5(sb.toString()).toUpperCase(Locale.ROOT);
    }

    public boolean verifySign(OpenApiOrderReq req) {
        if (req == null || !StringUtils.hasText(req.getSign()) || !StringUtils.hasText(secretKey)) {
            return false;
        }
        Map<String, Object> params = new TreeMap<>();
        params.put("orderNo", req.getOrderNo());
        params.put("amount", req.getAmount());
        params.put("payType", req.getPayType());
        params.put("nickName", req.getNickName());
        params.put("description", req.getDescription());
        params.put("email", req.getEmail());
        params.put("notifyUrl", req.getNotifyUrl());
        params.put("userId", req.getUserId());
        params.put("productId", req.getProductId());
        params.put("timestamp", req.getTimestamp());
        params.put("expireSeconds", req.getExpireSeconds());

        String calculatedSign = generateSign(params);
        String providedSign = req.getSign().trim().toUpperCase(Locale.ROOT);
        boolean isValid = MessageDigest.isEqual(
                calculatedSign.getBytes(StandardCharsets.US_ASCII),
                providedSign.getBytes(StandardCharsets.US_ASCII)
        );

        if (!isValid) {
            log.warn("OpenAPI 签名验证失败 - orderNo={}", req.getOrderNo());
        }

        return isValid;
    }

    public boolean verifyTimestamp(Long timestamp) {
        if (timestamp == null) {
            return false;
        }
        long currentTime = System.currentTimeMillis();
        long diff = Math.abs(currentTime - timestamp);
        long maxDiff = 5 * 60 * 1000;

        if (diff > maxDiff) {
            log.warn("时间戳验证失败 - 差值: {}ms", diff);
            return false;
        }
        return true;
    }
}
