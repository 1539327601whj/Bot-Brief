package com.ai.daily.premarket;

import com.ai.daily.entity.User;
import com.ai.daily.premarket.PreMarketEtfDTO.AuctionCheckResponse;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightSnapshot;
import com.ai.daily.premarket.PreMarketEtfDTO.OvernightWindow;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketBriefingView;
import com.ai.daily.premarket.PreMarketEtfDTO.PreMarketPushResponse;
import com.ai.daily.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 盘前 ETF 作战简报控制器权限边界测试（管理员 / 公开 Demo / 普通用户隔离）。
 */
class PreMarketEtfControllerTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void enforcesReadWriteAndDemoBoundaries() {
        PreMarketEtfService service = mock(PreMarketEtfService.class);
        OvernightSnapshot emptyOv = new OvernightSnapshot(
                new OvernightWindow("2026-12-21", "2026-12-21 15:00", "2026-12-22 08:40", "2026-12-21 15:00 → 2026-12-22 08:40"),
                List.of(), null, List.of());
        PreMarketBriefingView dummy = new PreMarketBriefingView(
                "2026-12-22", true, "summary", emptyOv, 1, 1, 1, 0, 2,
                List.of(), List.of(), "md", false, false, null, false,
                "2026-12-22 08:40", List.of(), null, PreMarketEtfDTO.DISCLAIMER);
        when(service.getBriefing(any(), any(), anyBoolean())).thenReturn(dummy);
        when(service.generate(any(), any(), eq(true))).thenReturn(dummy);
        when(service.runAuctionCheck(any(), eq(false))).thenReturn(
                new AuctionCheckResponse("2026-12-22", "2026-12-22 09:26", 2, 0, 1, 1, List.of(), "ok"));
        when(service.pushNow(any(), any())).thenReturn(
                new PreMarketPushResponse(1, 0, "title", "sum", "md"));

        PreMarketEtfController controller = new PreMarketEtfController(service);

        // 1. 普通非管理员不可访问公开盘前简报
        setPrincipal(10L, "USER", User.ACCOUNT_NORMAL);
        assertThat(controller.latest(null).getCode()).isEqualTo(403);
        assertThat(controller.generate(null).getCode()).isEqualTo(403);

        // 2. 公开 Demo 只读可见，写/竞价/推送全部拦截 403
        setPrincipal(20L, "USER", User.ACCOUNT_DEMO);
        assertThat(controller.latest(null).getCode()).isEqualTo(200);
        assertThat(controller.generate(null).getCode()).isEqualTo(403);
        assertThat(controller.auctionCheck(null).getCode()).isEqualTo(403);
        assertThat(controller.push(null).getCode()).isEqualTo(403);

        // 3. 管理员全功能可用
        setPrincipal(1L, "ADMIN", User.ACCOUNT_NORMAL);
        assertThat(controller.latest(null).getCode()).isEqualTo(200);
        assertThat(controller.generate(null).getCode()).isEqualTo(200);
        assertThat(controller.auctionCheck(null).getCode()).isEqualTo(200);
        assertThat(controller.push(null).getCode()).isEqualTo(200);
    }

    private static void setPrincipal(Long userId, String role, String accountType) {
        UserPrincipal principal = new UserPrincipal(
                userId, "test@example.com", role, accountType, "", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}
