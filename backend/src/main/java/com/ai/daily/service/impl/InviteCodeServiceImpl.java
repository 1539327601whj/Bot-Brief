package com.ai.daily.service.impl;

import com.ai.daily.entity.InviteCode;
import com.ai.daily.mapper.InviteCodeMapper;
import com.ai.daily.service.InviteCodeService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
public class InviteCodeServiceImpl extends ServiceImpl<InviteCodeMapper, InviteCode> implements InviteCodeService {

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private static final SecureRandom RNG = new SecureRandom();
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // 去掉容易混淆字符

    @Override
    public List<InviteCode> generate(Long adminUserId, int count) {
        if (count <= 0 || count > 100) throw new IllegalArgumentException("count 必须在 1-100");
        List<InviteCode> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            InviteCode ic = new InviteCode();
            ic.setCode(randomCode(10));
            ic.setCreatedBy(adminUserId);
            this.save(ic);
            out.add(ic);
        }
        log.info("邀请码生成 admin={} count={}", adminUserId, out.size());
        return out;
    }

    @Override
    public InviteCode findByCode(String code) {
        if (code == null) return null;
        LambdaQueryWrapper<InviteCode> w = new LambdaQueryWrapper<>();
        w.eq(InviteCode::getCode, code.trim()).last("LIMIT 1");
        return this.getOne(w);
    }

    @Override
    public boolean markUsed(String code, Long userId) {
        LocalDateTime now = LocalDateTime.now(BEIJING);
        LambdaUpdateWrapper<InviteCode> u = new LambdaUpdateWrapper<>();
        u.eq(InviteCode::getCode, code)
                .isNull(InviteCode::getUsedBy) // 原子核销：只有未使用且未过期的才 update
                .and(w -> w.isNull(InviteCode::getExpiresAt).or().ge(InviteCode::getExpiresAt, now))
                .set(InviteCode::getUsedBy, userId)
                .set(InviteCode::getUsedAt, now);
        boolean updated = this.update(u);
        if (updated) {
            log.info("邀请码核销 user={}", userId);
        } else {
            log.warn("邀请码核销竞争失败或已过期 user={}", userId);
        }
        return updated;
    }

    private String randomCode(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(ALPHABET.charAt(RNG.nextInt(ALPHABET.length())));
        return sb.toString();
    }
}
