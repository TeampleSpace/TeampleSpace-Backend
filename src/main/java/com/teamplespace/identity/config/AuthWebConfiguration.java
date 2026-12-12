package com.teamplespace.identity.config;

import java.util.Set;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.teamplespace.identity.service.AuthService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Configuration
public class AuthWebConfiguration implements WebMvcConfigurer {

	private final AuthService auth;
	private final AuthSettings settings;

	public AuthWebConfiguration(AuthService auth, AuthSettings settings) { this.auth=auth; this.settings=settings; }

	@Override
	public void addCorsMappings(CorsRegistry registry) {
		if (settings.configured()) registry.addMapping("/v1/**").allowedOrigins(settings.origin())
			.allowedMethods("GET","HEAD","POST","PATCH","PUT","DELETE","OPTIONS")
			.allowedHeaders("Content-Type","X-CSRF-Token","Idempotency-Key","Last-Event-ID")
			.exposedHeaders("X-Request-Id","Retry-After").allowCredentials(true).maxAge(600);
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new HandlerInterceptor() {
			@Override
			public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler) {
				res.setHeader("Cache-Control","no-store");res.setHeader("Referrer-Policy","no-referrer");
				res.setHeader("X-Content-Type-Options","nosniff");
				// 파일 전송은 서명한 주소와 세션으로, 결제 웹훅은 토스 서명으로 확인하고 CSRF 헤더를 받지 않는다
				String uri=req.getRequestURI();
				if(!Set.of("GET","HEAD","OPTIONS").contains(req.getMethod())&&!uri.startsWith("/v1/storage/uploads/")&&!uri.equals("/v1/billing/webhooks/toss")) auth.checkWrite(req);
				return true;
			}
		}).addPathPatterns("/v1/**");
	}
}
