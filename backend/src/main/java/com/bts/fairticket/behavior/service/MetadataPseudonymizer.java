package com.bts.fairticket.behavior.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 행동 이벤트 metadata의 개인정보(결제 식별자, IP)를 저장 전에 가명 토큰으로 바꾼다.
 *
 * <p>토큰 = {@value #PREFIX} + HMAC-SHA256(BTS_PSEUDONYM_KEY,
 * "{serviceId의 UTF-8 바이트 수}:{serviceId}:{필드 이름}:{값}")의 소문자 16진수 64자.
 * <ul>
 *   <li>BTS는 이 두 값을 같은 서비스 안에서 <b>일치 비교</b>(카드 공유, IP 밀집도, 최근 IP 시도 수)에만 쓴다.
 *       같은 값은 항상 같은 토큰이 되므로 Feature와 룰 감점은 원문일 때와 같게 계산된다.</li>
 *   <li>키가 있는 HMAC이라 IPv4처럼 값의 범위가 작아도 키 없이 원문을 되찾을 수 없다(단순 SHA-256은 전수 대입으로 복원된다).</li>
 *   <li>serviceId와 필드 이름이 입력에 들어가 서비스 간, 결제 식별자와 IP 간에 토큰이 섞이지 않는다.</li>
 *   <li>값은 앞뒤의 공백·탭·CR·LF를 떼어낸 뒤 변환한다(user_card 카드 해시와 같은 규칙). 비거나 문자열이 아니면 그대로 둔다.</li>
 *   <li>이미 {@value #PREFIX}로 시작하는 값은 다시 바꾸지 않는다. 기존 데이터 변환({@link PseudonymBackfill})을 반복 실행해도 같다.</li>
 * </ul>
 *
 * <p>키를 설정하지 않으면 지금까지처럼 원문을 저장하고 기동 시 경고를 남긴다(개발·테스트 환경 호환).
 * 키를 바꾸면 이전 토큰과 새 토큰이 일치하지 않으므로 운영 중에는 바꾸지 않는다.
 */
@Component
public class MetadataPseudonymizer {

	public static final String PREFIX = "ps1:";
	public static final List<String> FIELDS = List.of("paymentIdentifier", "ipAddress");
	static final int MIN_KEY_BYTES = 32;
	private static final Pattern EDGE_WHITESPACE = Pattern.compile("^[ \\t\\r\\n]+|[ \\t\\r\\n]+$");
	private static final Logger log = LoggerFactory.getLogger(MetadataPseudonymizer.class);

	private final SecretKeySpec key;

	public MetadataPseudonymizer(@Value("${bts.pseudonym.key:}") String base64Key) {
		this.key = parseKey(base64Key);
		if (key == null) {
			log.warn("BTS_PSEUDONYM_KEY is not set: payment identifiers and IP addresses in event metadata are stored "
					+ "as received. Set it in production.");
		}
	}

	private static SecretKeySpec parseKey(String base64Key) {
		if (base64Key == null || base64Key.isBlank()) {
			return null;
		}
		byte[] bytes;
		try {
			bytes = Base64.getDecoder().decode(base64Key.strip());
		} catch (IllegalArgumentException exception) {
			// 예외 메시지에 키 원문을 넣지 않는다.
			throw new IllegalStateException("BTS_PSEUDONYM_KEY must be Base64.");
		}
		if (bytes.length < MIN_KEY_BYTES) {
			throw new IllegalStateException("BTS_PSEUDONYM_KEY must decode to at least " + MIN_KEY_BYTES + " bytes.");
		}
		return new SecretKeySpec(bytes, "HmacSHA256");
	}

	public boolean enabled() {
		return key != null;
	}

	/**
	 * metadata의 결제 식별자와 IP를 토큰으로 바꾼 사본을 돌려준다. 바꿀 것이 없으면(키 없음, 해당 필드 없음) 원본을 그대로 돌려준다.
	 */
	public Map<String, Object> apply(String serviceId, Map<String, Object> metadata) {
		if (key == null || metadata == null || serviceId == null) {
			return metadata;
		}
		Map<String, Object> copy = null;
		for (String field : FIELDS) {
			String token = token(serviceId, field, metadata.get(field));
			if (token != null) {
				if (copy == null) {
					copy = new LinkedHashMap<>(metadata);
				}
				copy.put(field, token);
			}
		}
		return copy == null ? metadata : copy;
	}

	/** @return 바꿀 값이면 토큰, 아니면 null (키 없음, 문자열 아님, 빈 값, 이미 토큰) */
	public String token(String serviceId, String field, Object value) {
		if (key == null || !(value instanceof String raw) || raw.startsWith(PREFIX)) {
			return null;
		}
		String normalized = EDGE_WHITESPACE.matcher(raw).replaceAll("");
		if (normalized.isEmpty()) {
			return null;
		}
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(key);
			int serviceIdBytes = serviceId.getBytes(StandardCharsets.UTF_8).length;
			byte[] digest = mac.doFinal((serviceIdBytes + ":" + serviceId + ":" + field + ":" + normalized)
					.getBytes(StandardCharsets.UTF_8));
			return PREFIX + HexFormat.of().formatHex(digest);
		} catch (GeneralSecurityException exception) {
			throw new IllegalStateException("HmacSHA256 is not available.");
		}
	}
}
