package com.bts.fairticket.common.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.common.exception.ApiException;
import com.bts.fairticket.common.response.ResponseCode;

/**
 * 서비스 API Key 인증. 설정({@code BTS_API_KEY_HASHES})은 서비스 ID → 키 SHA-256 해시의 JSON 객체다.
 * 키를 교체할 수 있도록 서비스마다 해시를 최대 {@value #MAX_KEYS_PER_SERVICE}개까지 둘 수 있다:
 * {@code {"demo-ticketing":"<hex>"}} 또는 {@code {"demo-ticketing":["<새 키 hex>","<이전 키 hex>"]}}.
 * 새 키를 추가해 재시작 → 클라이언트가 새 키로 전환 → 이전 키를 지우고 재시작하면 중단 없이 교체된다.
 */
public class ApiKeyAuthenticator {

	public static final int MAX_KEYS_PER_SERVICE = 2;

	private final Map<String, List<byte[]>> serviceHashes;

	public ApiKeyAuthenticator(String configuration) {
		Map<String, List<String>> configured = parseServiceHashes(configuration);
		Map<String, List<byte[]>> hashes = new LinkedHashMap<>();
		configured.forEach((serviceId, list) ->
				hashes.put(serviceId, list.stream().map(hash -> HexFormat.of().parseHex(hash)).toList()));
		serviceHashes = Map.copyOf(hashes);
	}

	/**
	 * 서비스 키 설정을 검증해 서비스 ID → 소문자 16진수 해시 목록으로 돌려준다. 관리자 키 설정 검증도 이 결과를 쓴다.
	 * 예외 메시지에는 설정 원문을 넣지 않는다(키 원문이 잘못 들어 있을 수 있다).
	 */
	public static Map<String, List<String>> parseServiceHashes(String configuration) {
		JsonNode root;
		try {
			root = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
					.readTree(configuration);
		} catch (RuntimeException exception) {
			throw new IllegalStateException("API Key 해시 설정은 서비스 ID와 SHA-256 해시의 JSON 객체여야 합니다.");
		}
		if (root == null || !root.isObject()) {
			throw new IllegalStateException("API Key 해시 설정은 JSON 객체여야 합니다.");
		}
		Map<String, List<String>> result = new LinkedHashMap<>();
		Set<String> uniqueHashes = new HashSet<>();
		for (String serviceId : root.propertyNames()) {
			if (serviceId == null || serviceId.isBlank() || serviceId.length() > 50
					|| !serviceId.equals(serviceId.strip())) {
				throw new IllegalStateException("API Key 해시 설정의 서비스 ID 형식이 잘못되었습니다.");
			}
			JsonNode value = root.get(serviceId);
			List<JsonNode> entries = new ArrayList<>();
			if (value.isArray()) {
				value.forEach(entries::add);
			} else {
				entries.add(value);
			}
			if (entries.isEmpty() || entries.size() > MAX_KEYS_PER_SERVICE) {
				throw new IllegalStateException("서비스마다 API Key 해시는 1~" + MAX_KEYS_PER_SERVICE + "개여야 합니다.");
			}
			List<String> hashes = new ArrayList<>();
			for (JsonNode entry : entries) {
				String hash = entry.isString() ? entry.asString() : null;
				if (hash == null || !hash.matches("[0-9a-fA-F]{64}")) {
					throw new IllegalStateException("API Key 해시 설정의 SHA-256 형식이 잘못되었습니다.");
				}
				String normalized = hash.toLowerCase(Locale.ROOT);
				if (!uniqueHashes.add(normalized)) {
					throw new IllegalStateException("같은 API Key를 두 번 등록할 수 없습니다(서비스 간, 같은 서비스 안 모두).");
				}
				hashes.add(normalized);
			}
			result.put(serviceId, List.copyOf(hashes));
		}
		return result;
	}

	public String authenticate(String apiKey) {
		if (apiKey == null || apiKey.isBlank()) {
			throw new ApiException(ResponseCode.UNAUTHORIZED);
		}
		byte[] presented = hash(apiKey);
		String authenticatedService = null;
		// 일치 여부와 관계없이 모든 해시를 비교한다(비교 횟수로 어느 서비스의 키인지 드러나지 않게).
		for (var entry : serviceHashes.entrySet()) {
			for (byte[] expected : entry.getValue()) {
				if (MessageDigest.isEqual(expected, presented)) {
					authenticatedService = entry.getKey();
				}
			}
		}
		if (authenticatedService == null) {
			throw new ApiException(ResponseCode.UNAUTHORIZED);
		}
		return authenticatedService;
	}

	private static byte[] hash(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 알고리즘을 사용할 수 없습니다.");
		}
	}
}
