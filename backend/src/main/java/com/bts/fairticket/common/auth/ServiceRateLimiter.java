package com.bts.fairticket.common.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 서비스(서비스 키)별 요청 제한. 토큰 버킷: 초당 {@code perSecond}개씩 채워지고 최대 {@code burst}개까지 쌓인다.
 *
 * <ul>
 *   <li>서비스 키로 인증된 요청에만 적용한다. 한 서비스의 요청이 몰려도 다른 서비스의 처리량을 빼앗지 않게 하는 것이 목적이다.</li>
 *   <li>BTS 인스턴스 하나의 메모리에서 센다. 인스턴스를 여러 개 두면 각각 따로 센다.</li>
 *   <li>버킷은 설정에 등록된 서비스 수만큼만 생긴다(인증에 성공한 서비스 ID만 키가 된다).</li>
 *   <li>{@code perSecond}가 0이면 제한하지 않는다.</li>
 * </ul>
 */
public class ServiceRateLimiter {

	private final double perSecond;
	private final double burst;
	private final LongSupplier nanoTime;
	private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

	public ServiceRateLimiter(double perSecond, int burst) {
		this(perSecond, burst, System::nanoTime);
	}

	ServiceRateLimiter(double perSecond, int burst, LongSupplier nanoTime) {
		if (!(perSecond >= 0) || Double.isInfinite(perSecond)) {
			throw new IllegalStateException("BTS_RATE_LIMIT_PER_SECOND must be 0 (off) or a positive number.");
		}
		if (perSecond > 0 && burst < 1) {
			throw new IllegalStateException("BTS_RATE_LIMIT_BURST must be at least 1.");
		}
		this.perSecond = perSecond;
		this.burst = burst;
		this.nanoTime = nanoTime;
	}

	public boolean enabled() {
		return perSecond > 0;
	}

	/** @return 0이면 허용. 0보다 크면 거절이고, 다음 요청이 허용될 때까지의 초(올림, 최소 1) */
	public long tryAcquire(String serviceId) {
		if (!enabled()) {
			return 0;
		}
		return buckets.computeIfAbsent(serviceId, id -> new Bucket(burst, nanoTime.getAsLong())).take();
	}

	private final class Bucket {
		private double tokens;
		private long updatedAt;

		Bucket(double tokens, long now) {
			this.tokens = tokens;
			this.updatedAt = now;
		}

		synchronized long take() {
			long now = nanoTime.getAsLong();
			tokens = Math.min(burst, tokens + (now - updatedAt) / 1e9 * perSecond);
			updatedAt = now;
			if (tokens >= 1) {
				tokens -= 1;
				return 0;
			}
			return Math.max(1, (long) Math.ceil((1 - tokens) / perSecond));
		}
	}
}
