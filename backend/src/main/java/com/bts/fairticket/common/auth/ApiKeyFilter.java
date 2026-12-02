package com.bts.fairticket.common.auth;

import java.io.IOException;
import java.util.Collections;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.common.exception.ApiException;
import com.bts.fairticket.common.response.ApiResponse;
import com.bts.fairticket.common.response.ResponseCode;

@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyFilter extends OncePerRequestFilter {

	public static final String SERVICE_ATTRIBUTE = "com.bts.fairticket.authenticatedService";
	public static final String ADMIN_ATTRIBUTE = "com.bts.fairticket.adminScope";
	private final AdminApiKeyAuthenticator adminAuthenticator;
	private final ApiKeyAuthenticator authenticator;
	private final JsonMapper jsonMapper;
	private final ServiceRateLimiter rateLimiter;

	public ApiKeyFilter(ApiKeyAuthenticator authenticator, AdminApiKeyAuthenticator adminAuthenticator, JsonMapper jsonMapper,
			ServiceRateLimiter rateLimiter) {
		this.authenticator = authenticator;
		this.adminAuthenticator = adminAuthenticator;
		this.jsonMapper = jsonMapper;
		this.rateLimiter = rateLimiter;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = new UrlPathHelper().getPathWithinApplication(request);

		// Credit 조회(/users/{id}/credit, /credit-history)도 다른 사용자 API와 같이 서비스 키로 인증한다 (#67).
		return !path.equals("/api/v1/users") && !path.startsWith("/api/v1/users/")
				&& !path.equals("/api/v1/concerts") && !path.startsWith("/api/v1/concerts/")
				&& !path.equals("/api/v1/events") && !path.startsWith("/api/v1/events/")
				&& !path.equals("/api/v1/policy-applications")
				&& !isAdminPath(path);
	}

	private boolean isAdminPath(String path) {
		return path.equals("/api/v1/admin") || path.startsWith("/api/v1/admin/");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
			FilterChain filterChain) throws ServletException, IOException {
		String service;
		try {
			if (Collections.list(request.getHeaders("X-API-Key")).size() != 1) {
				throw new ApiException(ResponseCode.UNAUTHORIZED);
			}
			String key = request.getHeader("X-API-Key");
			AdminScope admin = adminAuthenticator.authenticate(key);
			boolean adminPath = isAdminPath(new UrlPathHelper().getPathWithinApplication(request));
			if (admin != null) {
				if (!adminPath) throw new ApiException(ResponseCode.FORBIDDEN);
				request.setAttribute(ADMIN_ATTRIBUTE, admin);
				service = null;
			} else {
				service = authenticator.authenticate(key);
				if (adminPath) throw new ApiException(ResponseCode.FORBIDDEN);
				// 서비스별 요청 제한. 인증에 성공한 서비스 요청만 센다(관리자 요청과 인증 실패는 세지 않음).
				long retryAfter = rateLimiter.tryAcquire(service);
				if (retryAfter > 0) {
					response.setHeader("Retry-After", Long.toString(retryAfter));
					throw new ApiException(ResponseCode.TOO_MANY_REQUESTS);
				}
			}
		} catch (ApiException exception) {
			ResponseCode code = exception.getResponseCode();
			response.setStatus(code.getStatus().value());
			response.setContentType(MediaType.APPLICATION_JSON_VALUE);
			response.setCharacterEncoding("UTF-8");
			jsonMapper.writeValue(response.getWriter(), ApiResponse.failure(code, null));
			return;
		}
		request.setAttribute(SERVICE_ATTRIBUTE, service);
		filterChain.doFilter(request, response);
	}
}
