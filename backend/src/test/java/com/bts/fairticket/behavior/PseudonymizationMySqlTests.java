package com.bts.fairticket.behavior;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.behavior.service.MetadataPseudonymizer;
import com.bts.fairticket.behavior.service.PseudonymBackfill;
import com.bts.fairticket.credit.service.BookingHistoryService;
import com.bts.fairticket.risk.service.FeatureAggregationService;
import com.bts.fairticket.user.ApiKeyTestSupport;
import com.bts.fairticket.user.dto.UserRegistrationRequest;
import com.bts.fairticket.user.service.UserService;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 결제 식별자·IP 가명화: 이벤트 API 저장, 재전송, 카드 기록, Feature 집계, 기존 데이터 변환(backfill).
 * 실행할 때마다 만든 임의 서비스의 데이터만 만들고 지운다.
 */
@Tag("mysql")
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureMockMvc
class PseudonymizationMySqlTests {
	private static final String SERVICE = "ps-" + UUID.randomUUID();
	private static final String KEY = ApiKeyTestSupport.randomKey();
	private static final String PSEUDONYM_KEY = Base64.getEncoder().encodeToString(UUID.randomUUID().toString()
			.concat(UUID.randomUUID().toString()).getBytes());
	private static final String CARD = "test-pay-shared-01";
	private static final String IP = "203.0.113.7";

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("BTS_API_KEY_HASHES", () -> ApiKeyTestSupport.configuration(Map.of(SERVICE, KEY)));
		registry.add("bts.pseudonym.key", () -> PSEUDONYM_KEY);
	}

	@Autowired private MockMvc mvc;
	@Autowired private JsonMapper mapper;
	@Autowired private JdbcTemplate jdbc;
	@Autowired private UserService userService;
	@Autowired private MetadataPseudonymizer pseudonymizer;
	@Autowired private FeatureAggregationService features;
	@Autowired private PlatformTransactionManager transactions;

	@AfterEach
	void cleanOnlyOwnRandomServiceFixtures() {
		String own = "(SELECT user_id FROM user_account WHERE service_id = ?)";
		for (String table : List.of("credit_history", "booking_history", "user_card", "behavior_event", "user_credit")) {
			jdbc.update("DELETE FROM " + table + " WHERE user_id IN " + own, SERVICE);
		}
		jdbc.update("DELETE FROM user_account WHERE service_id = ?", SERVICE);
	}

	@Test
	void storesTokensNotRawValuesAndKeepsMatchingAcrossAccounts() throws Exception {
		String a = newUser(), b = newUser();
		String body = booking(a, "e-" + UUID.randomUUID(), CARD, IP);
		mvc.perform(post("/api/v1/events").header("X-API-Key", KEY).contentType("application/json").content(body))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.metadata.paymentIdentifier").value(token("paymentIdentifier", CARD)))
				.andExpect(jsonPath("$.data.metadata.ipAddress").value(token("ipAddress", IP)))
				.andExpect(jsonPath("$.data.metadata.concertId").value("c1"));
		// 같은 요청 재전송은 같은 이벤트(200)이고 새 행을 만들지 않는다.
		mvc.perform(post("/api/v1/events").header("X-API-Key", KEY).contentType("application/json").content(body))
				.andExpect(status().isOk());
		mvc.perform(post("/api/v1/events").header("X-API-Key", KEY).contentType("application/json")
				.content(booking(b, "e-" + UUID.randomUUID(), " " + CARD + "\t", IP))).andExpect(status().isCreated());

		assertEquals(0, jdbc.queryForObject("""
				SELECT COUNT(*) FROM behavior_event WHERE service_id = ?
				  AND (JSON_UNQUOTE(JSON_EXTRACT(metadata,'$.paymentIdentifier')) LIKE '%pay%'
				    OR JSON_UNQUOTE(JSON_EXTRACT(metadata,'$.ipAddress')) = ?)""", Integer.class, SERVICE, IP),
				"원문이 DB에 남지 않는다");
		assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM behavior_event WHERE service_id = ?", Integer.class, SERVICE));
		// user_card는 토큰 기준 해시. 앞뒤 공백만 다른 식별자는 같은 카드다.
		String cardHash = BookingHistoryService.cardHash(SERVICE, Map.of("paymentIdentifier", token("paymentIdentifier", CARD)));
		assertEquals(2, jdbc.queryForObject("SELECT COUNT(DISTINCT user_id) FROM user_card WHERE card_hash = ?",
				Integer.class, cardHash));
		// 일치 비교만 하는 Feature는 원문일 때와 같다: 두 계정이 같은 카드·IP.
		var f = features.aggregateFeatures(a, LocalDateTime.of(2026, 10, 2, 0, 0));
		assertEquals(2, f.getCardReuseCount());
		assertEquals(2, f.getIpBookingDensity());
	}

	@Test
	void backfillConvertsLegacyRawRowsAndMovesOrMergesUserCards() throws Exception {
		String a = newUser(), b = newUser();
		String e1 = "e-" + UUID.randomUUID(), e2 = "e-" + UUID.randomUUID(), e3 = "e-" + UUID.randomUUID();
		for (var request : List.of(booking(a, e1, CARD, IP), booking(a, e2, CARD, IP), booking(b, e3, "other-card", "198.51.100.9"))) {
			mvc.perform(post("/api/v1/events").header("X-API-Key", KEY).contentType("application/json").content(request))
					.andExpect(status().isCreated());
		}
		// 가명화 도입 전 상태로 되돌린다: metadata는 원문, user_card는 원문 기준 해시.
		jdbc.update("UPDATE behavior_event SET metadata = JSON_SET(metadata, '$.paymentIdentifier', ?, '$.ipAddress', ?) "
				+ "WHERE service_id = ? AND external_event_id IN (?, ?)", CARD, IP, SERVICE, e1, e2);
		jdbc.update("UPDATE behavior_event SET metadata = JSON_SET(metadata, '$.paymentIdentifier', ?, '$.ipAddress', ?) "
				+ "WHERE service_id = ? AND external_event_id = ?", "other-card", "198.51.100.9", SERVICE, e3);
		String rawA = BookingHistoryService.cardHash(SERVICE, Map.of("paymentIdentifier", CARD));
		String rawB = BookingHistoryService.cardHash(SERVICE, Map.of("paymentIdentifier", "other-card"));
		String tokenA = BookingHistoryService.cardHash(SERVICE, Map.of("paymentIdentifier", token("paymentIdentifier", CARD)));
		String tokenB = BookingHistoryService.cardHash(SERVICE, Map.of("paymentIdentifier", token("paymentIdentifier", "other-card")));
		jdbc.update("UPDATE user_card SET card_hash = ? WHERE user_id = ?", rawB, b);
		// a는 원문 기준 행(더 늦게 사용)과 토큰 기준 행(더 이르게 사용)이 함께 있는 경우: 합쳐져야 한다.
		jdbc.update("UPDATE user_card SET last_used_at = '2026-09-01 00:00:00' WHERE user_id = ?", a);
		jdbc.update("INSERT INTO user_card (user_id, card_hash, last_used_at) VALUES (?, ?, '2026-10-01 09:00:00')", a, rawA);
		// 문자열이 아닌 값과 빈 값은 그대로 둔다.
		jdbc.update("UPDATE behavior_event SET metadata = JSON_SET(metadata, '$.ipAddress', ' ') WHERE service_id = ? "
				+ "AND external_event_id = ?", SERVICE, e2);

		var backfill = new PseudonymBackfill(jdbc, pseudonymizer, transactions, 1);
		var summary = backfill.backfill(SERVICE);
		assertEquals(3, summary.events());
		assertEquals(1, summary.cardsMoved());
		assertEquals(1, summary.cardsMerged());

		assertEquals(token("paymentIdentifier", CARD), meta(e1, "paymentIdentifier"));
		assertEquals(token("ipAddress", IP), meta(e1, "ipAddress"));
		assertEquals(" ", meta(e2, "ipAddress"));
		assertEquals(token("ipAddress", "198.51.100.9"), meta(e3, "ipAddress"));
		assertEquals(List.of(tokenA), cards(a));
		assertEquals("2026-10-01 09:00:00", jdbc.queryForObject(
				"SELECT DATE_FORMAT(last_used_at, '%Y-%m-%d %H:%i:%s') FROM user_card WHERE user_id = ?", String.class, a));
		assertEquals(List.of(tokenB), cards(b));

		// 다시 실행해도 바뀌는 것이 없다.
		assertEquals(new PseudonymBackfill.Summary(0, 0, 0), backfill.backfill(SERVICE));
		// 변환 전 원문으로 저장됐던 이벤트를 Demo가 원문 그대로 재전송해도 같은 이벤트다.
		mvc.perform(post("/api/v1/events").header("X-API-Key", KEY).contentType("application/json")
				.content(booking(a, e1, CARD, IP))).andExpect(status().isOk());
	}

	// ---------------------------------------------------------------- helpers

	private String newUser() {
		return userService.register(new UserRegistrationRequest(SERVICE, UUID.randomUUID().toString()), SERVICE)
				.user().userId();
	}

	private String token(String field, String value) {
		return pseudonymizer.token(SERVICE, field, value);
	}

	private String meta(String externalEventId, String field) {
		return jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(metadata, ?)) FROM behavior_event "
				+ "WHERE service_id = ? AND external_event_id = ?", String.class, "$." + field, SERVICE, externalEventId);
	}

	private List<String> cards(String userId) {
		return jdbc.queryForList("SELECT card_hash FROM user_card WHERE user_id = ? ORDER BY card_hash", String.class, userId);
	}

	private String booking(String userId, String externalEventId, String card, String ip) throws Exception {
		var metadata = new LinkedHashMap<String, Object>();
		metadata.put("concertId", "c1");
		metadata.put("paymentIdentifier", card);
		metadata.put("ipAddress", ip);
		var body = new LinkedHashMap<String, Object>();
		body.put("serviceId", SERVICE);
		body.put("externalEventId", externalEventId);
		body.put("userId", userId);
		body.put("eventType", "BOOKING");
		body.put("bookingId", "b-" + externalEventId);
		body.put("occurredAt", "2026-10-01T09:00:00Z");
		body.put("metadata", metadata);
		return mapper.writeValueAsString(body);
	}
}
