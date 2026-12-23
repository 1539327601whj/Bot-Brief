package com.ai.daily.security;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.expression.WebExpressionAuthorizationManager;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.RegexRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * JWT 无状态鉴权及集中式 API 授权规则。
 */
@Configuration
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final SecurityErrorHandlers securityErrorHandlers;

    @Value("${allowed-origins:*}")
    private String allowedOrigins;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(reg -> reg
                        .requestMatchers(org.springframework.http.HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,
                                "/api/auth/login", "/api/auth/register", "/api/auth/demo").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,
                                "/api/reports/ingest", "/api/reports/sections/ingest",
                                "/api/reports/poller-heartbeat", "/api/reports/dispatch-due",
                                "/api/reports/record-delivery",
                                "/api/reports/generation-status",
                                "/api/market-valuations/ingest", "/api/market-valuations/ingest-batch",
                                "/api/etf-prices/ingest",
                                "/api/market-pulse/ingest-daily").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/api/reports/subscribed-topics", "/api/reports/due-generations").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/api/market-valuations/*/latest", "/api/etf-prices/*/latest",
                                "/api/index-pool", "/api/health").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,
                                "/api/push/wechat", "/api/reports").denyAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/api/auth/me", "/api/reports", "/api/reports/latest", "/api/stats/dashboard").authenticated()
                        .requestMatchers(new RegexRequestMatcher("^/api/reports/\\d+$", "GET")).authenticated()
                        .requestMatchers(new RegexRequestMatcher("^/api/reports/\\d+/navigation$", "GET")).authenticated()
                        // 「低估精选」：管理员与公开 Demo 可见（与「市场观察」同一可见范围）。
                        // 只有登录还不够，具体边界在 StockScreenerController 里再次判定。
                        .requestMatchers("/api/stock-screener", "/api/stock-screener/**").authenticated()
                        // 「代码查询」：与「低估精选」同一可见范围。这里同样只要求登录，
                        // 边界在 CodeLookupController 里判——放进路径规则会掉进 Spring 的通用 403，
                        // 丢掉那句能直接给用户看的中文提示。
                        .requestMatchers("/api/code-lookup", "/api/code-lookup/**").authenticated()
                        // 「市场观察 · 大盘与 ETF 消息面看板」：管理员与公开 Demo 可见，细粒度写操作在 Controller 内判定。
                        .requestMatchers("/api/market-pulse", "/api/market-pulse/**").authenticated()
                        // 「市场行情与全站通用 K 线看盘」：已登录用户均可访问（含我的持仓与行情终端）。
                        .requestMatchers("/api/market-quotes", "/api/market-quotes/**").authenticated()
                        // 「交易日盘前 ETF 作战简报」：管理员与公开 Demo 可读归档与复盘账本，实时重算/竞价核验/推送在 Controller 内限定仅管理员。
                        .requestMatchers("/api/pre-market", "/api/pre-market/**").authenticated()
                        // 「交易日盘中实时 ETF 作战简报（09:00-15:00）」：管理员与公开 Demo 可读，实时重算与推送在 Controller 内限定仅管理员。
                        .requestMatchers("/api/intraday-briefing", "/api/intraday-briefing/**").authenticated()
                        // 「成交与资金流账本」：管理员与公开 Demo 可读历史账本，手动同步与回补在 Controller 内限定仅管理员。
                        .requestMatchers("/api/market-flow", "/api/market-flow/**").authenticated()
                        // 「策略回测实验室」：管理员与公开 Demo 可读预置模板/演示，代码执行与写操作在 Controller 内限定仅管理员。
                        .requestMatchers("/api/strategy-backtest", "/api/strategy-backtest/**").authenticated()
                        // 「个人实盘持仓监控」：已登录用户可访问；公开 Demo 只读静态示例，写操作/导入/推送在 Controller 内拦截。
                        .requestMatchers("/api/portfolio", "/api/portfolio/**").authenticated()
                        // 「实时资讯雷达」：已登录用户及公开 Demo 可浏览筛选；手动爬取写操作在 Controller 内拦截 Demo。
                        .requestMatchers("/api/news-radar", "/api/news-radar/**").authenticated()
                        .requestMatchers("/api/subscription", "/api/subscription/**", "/api/channels", "/api/channels/**")
                                .access(new WebExpressionAuthorizationManager(
                                        "isAuthenticated() and (hasAuthority('ACCOUNT_NORMAL') or hasRole('ADMIN'))"))
                        .requestMatchers("/api/admin/**")
                                .access(new WebExpressionAuthorizationManager("hasRole('ADMIN') and hasAuthority('ACCOUNT_NORMAL')"))
                        .anyRequest().hasAuthority("ACCOUNT_NORMAL")
                )
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint(securityErrorHandlers)
                        .accessDeniedHandler(securityErrorHandlers)
                )
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration cfg = new CorsConfiguration();
        List<String> patterns = (allowedOrigins == null || allowedOrigins.isBlank())
                ? List.of("*")
                : java.util.Arrays.stream(allowedOrigins.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
        cfg.setAllowedOriginPatterns(patterns.isEmpty() ? List.of("*") : patterns);
        cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cfg.setAllowedHeaders(List.of("*"));
        cfg.setExposedHeaders(List.of("Authorization"));
        cfg.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);
        return source;
    }
}
