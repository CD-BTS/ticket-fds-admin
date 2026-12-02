package com.bts.fairticket.behavior.service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MetadataPseudonymizerTests {

	private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
	private final MetadataPseudonymizer pseudonymizer = new MetadataPseudonymizer(Base64.getEncoder().encodeToString(KEY));

	@Test
	void tokenIsKeyedHmacOfServiceFieldAndTrimmedValue() throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
		String expected = "ps1:" + HexFormat.of().formatHex(
				mac.doFinal("4:svc1:ipAddress:203.0.113.7".getBytes(StandardCharsets.UTF_8)));
		assertEquals(expected, pseudonymizer.token("svc1", "ipAddress", " \t203.0.113.7\r\n"));
		assertEquals(68, expected.length());
	}

	@Test
	void sameValueSameTokenOnlyWithinServiceAndField() {
		String a = pseudonymizer.token("svc", "ipAddress", "10.0.0.1");
		assertEquals(a, pseudonymizer.token("svc", "ipAddress", "10.0.0.1"));
		assertNotEquals(a, pseudonymizer.token("other", "ipAddress", "10.0.0.1"));
		assertNotEquals(a, pseudonymizer.token("svc", "paymentIdentifier", "10.0.0.1"));
		assertNotEquals(a, pseudonymizer.token("svc", "ipAddress", "10.0.0.2"));
		// serviceId 길이를 앞에 붙여 ':'로 경계를 옮겨도 같은 입력 문자열이 되지 않는다.
		assertNotEquals(pseudonymizer.token("a:b", "ipAddress", "c"), pseudonymizer.token("a", "ipAddress", "b:c"));
	}

	@Test
	void appliesOnlyToStringFieldsAndKeepsOtherMetadata() {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("paymentIdentifier", "card-1");
		metadata.put("ipAddress", "198.51.100.1");
		metadata.put("concertId", "c1");
		metadata.put("ticketIds", java.util.List.of("t1"));
		Map<String, Object> result = pseudonymizer.apply("svc", metadata);
		assertNotSame(metadata, result);
		assertTrue(((String) result.get("paymentIdentifier")).startsWith("ps1:"));
		assertTrue(((String) result.get("ipAddress")).startsWith("ps1:"));
		assertEquals("c1", result.get("concertId"));
		assertEquals(java.util.List.of("t1"), result.get("ticketIds"));
		assertEquals("card-1", metadata.get("paymentIdentifier"), "원본 metadata는 바꾸지 않는다");
	}

	@Test
	void leavesNonApplicableValuesUnchanged() {
		Map<String, Object> metadata = Map.of("concertId", "c1");
		assertSame(metadata, pseudonymizer.apply("svc", metadata));
		assertNull(pseudonymizer.apply("svc", null));
		assertNull(pseudonymizer.token("svc", "ipAddress", 12));
		assertNull(pseudonymizer.token("svc", "ipAddress", " \t "));
		assertNull(pseudonymizer.token("svc", "ipAddress", null));
		String token = pseudonymizer.token("svc", "ipAddress", "10.0.0.1");
		assertNull(pseudonymizer.token("svc", "ipAddress", token), "이미 토큰이면 다시 바꾸지 않는다");
		Map<String, Object> blank = Map.of("ipAddress", " ", "paymentIdentifier", 5);
		assertSame(blank, pseudonymizer.apply("svc", blank));
	}

	@Test
	void disabledWithoutKeyStoresAsReceived() {
		var disabled = new MetadataPseudonymizer("");
		assertFalse(disabled.enabled());
		Map<String, Object> metadata = Map.of("ipAddress", "10.0.0.1");
		assertSame(metadata, disabled.apply("svc", metadata));
	}

	@Test
	void rejectsInvalidKeysWithoutEchoingThem() {
		String shortKey = Base64.getEncoder().encodeToString(new byte[31]);
		var tooShort = assertThrows(IllegalStateException.class, () -> new MetadataPseudonymizer(shortKey));
		assertFalse(tooShort.getMessage().contains(shortKey));
		var notBase64 = assertThrows(IllegalStateException.class, () -> new MetadataPseudonymizer("not base64 !!"));
		assertFalse(notBase64.getMessage().contains("not base64"));
	}
}
