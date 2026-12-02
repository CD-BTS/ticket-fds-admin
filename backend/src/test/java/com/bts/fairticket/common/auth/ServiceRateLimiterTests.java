package com.bts.fairticket.common.auth;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.user.ApiKeyTestSupport;

import static org.junit.jupiter.api.Assertions.*;

class ServiceRateLimiterTests {

	private final AtomicLong now = new AtomicLong();

	private void advanceMillis(long millis) {
		now.addAndGet(millis * 1_000_000);
	}

	@Test
	void allowsBurstThenRefillsAtConfiguredRate() {
		var limiter = new ServiceRateLimiter(2, 3, now::get);
		for (int i = 0; i < 3; i++) {
			assertEquals(0, limiter.tryAcquire("a"), "burst 안의 요청 " + i);
		}
		assertEquals(1, limiter.tryAcquire("a"), "토큰이 없으면 다음 토큰까지 남은 초(올림)");
		advanceMillis(499);
		assertTrue(limiter.tryAcquire("a") > 0);
		advanceMillis(1);
		assertEquals(0, limiter.tryAcquire("a"), "초당 2개: 0.5초 뒤 1개 허용");
		advanceMillis(60_000);
		for (int i = 0; i < 3; i++) {
			assertEquals(0, limiter.tryAcquire("a"), "오래 쉬어도 burst까지만 쌓인다");
		}
		assertTrue(limiter.tryAcquire("a") > 0);
	}

	@Test
	void servicesHaveSeparateBuckets() {
		var limiter = new ServiceRateLimiter(1, 1, now::get);
		assertEquals(0, limiter.tryAcquire("a"));
		assertTrue(limiter.tryAcquire("a") > 0);
		assertEquals(0, limiter.tryAcquire("b"), "한 서비스가 한도를 써도 다른 서비스는 영향 없음");
	}

	@Test
	void retryAfterRoundsUpForSlowRates() {
		var limiter = new ServiceRateLimiter(0.1, 1, now::get);
		assertEquals(0, limiter.tryAcquire("a"));
		assertEquals(10, limiter.tryAcquire("a"));
	}

	@Test
	void zeroDisablesAndInvalidSettingsFailFast() {
		var off = new ServiceRateLimiter(0, 0, now::get);
		assertFalse(off.enabled());
		for (int i = 0; i < 1000; i++) {
			assertEquals(0, off.tryAcquire("a"));
		}
		assertThrows(IllegalStateException.class, () -> new ServiceRateLimiter(-1, 10));
		assertThrows(IllegalStateException.class, () -> new ServiceRateLimiter(Double.NaN, 10));
		assertThrows(IllegalStateException.class, () -> new ServiceRateLimiter(10, 0));
	}

	@Test
	void filterAnswers429WithRetryAfterOnlyForAuthenticatedServiceRequests() throws Exception {
		String serviceKey = ApiKeyTestSupport.randomKey();
		String adminKey = ApiKeyTestSupport.randomKey();
		String services = ApiKeyTestSupport.configuration(Map.of("svc", serviceKey));
		String admins = "[{\"hash\":\"" + ApiKeyTestSupport.hash(adminKey) + "\",\"allServices\":true,\"services\":[]}]";
		var filter = new ApiKeyFilter(new ApiKeyAuthenticator(services), new AdminApiKeyAuthenticator(admins, services),
				JsonMapper.builder().build(), new ServiceRateLimiter(1, 1, now::get));

		assertEquals(200, call(filter, "/api/v1/events", serviceKey).getStatus());
		MockHttpServletResponse limited = call(filter, "/api/v1/events", serviceKey);
		assertEquals(429, limited.getStatus());
		assertEquals("1", limited.getHeader("Retry-After"));
		assertTrue(limited.getContentAsString().contains("\"code\":\"TOO_MANY_REQUESTS\""), limited.getContentAsString());

		// 인증 실패와 관리자 요청은 서비스 한도를 쓰지도, 한도에 막히지도 않는다.
		assertEquals(401, call(filter, "/api/v1/events", "wrong").getStatus());
		assertEquals(200, call(filter, "/api/v1/admin/summary", adminKey).getStatus());
		advanceMillis(1000);
		assertEquals(200, call(filter, "/api/v1/events", serviceKey).getStatus());
	}

	private static MockHttpServletResponse call(ApiKeyFilter filter, String path, String key) throws Exception {
		var request = new MockHttpServletRequest("POST", path);
		request.addHeader("X-API-Key", key);
		var response = new MockHttpServletResponse();
		filter.doFilter(request, response, new MockFilterChain());
		return response;
	}
}
