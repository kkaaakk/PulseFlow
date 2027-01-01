package com.pulseflow.boot.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.router.SaRouter;
import cn.dev33.satoken.stp.StpUtil;
import com.pulseflow.boot.agenttools.McpClients;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class SaTokenConfig implements WebMvcConfigurer {

    /**
     * 对业务 API 注册登录校验，排除公共事件接入和登录入口，内部 Tool API 由独立令牌过滤器保护。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Never allow an ambient Web session (including cookies) to upgrade an MCP call.
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (request.getHeader(McpClients.HEADER) == null) return true;
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return false;
            }
        }).addPathPatterns("/api/**");
        registry.addInterceptor(new SaInterceptor(handle -> {
                    var request = cn.dev33.satoken.context.SaHolder.getRequest();
                    if ("/api/events".equals(request.getRequestPath()) && "POST".equals(request.getMethod())) return;
                    SaRouter.match("/api/**", r -> StpUtil.checkLogin());
                }))
                .addPathPatterns("/**")
                // /api/events : public event ingestion endpoint
                // /api/auth/login and /api/auth/dev-login are public login entry points.
                // The latter remains opt-in and is only intended for the existing demo script.
                .excludePathPatterns("/api/auth/login", "/api/auth/dev-login");
    }
}
