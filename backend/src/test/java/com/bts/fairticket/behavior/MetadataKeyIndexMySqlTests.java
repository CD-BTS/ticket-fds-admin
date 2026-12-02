package com.bts.fairticket.behavior;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.admin.repository.AdminStatisticsRepository;
import com.bts.fairticket.behavior.repository.BehaviorEventRepository;
import com.bts.fairticket.behavior.service.AttemptQueryService;

import static org.junit.jupiter.api.Assertions.*;

/**
 * metadata 조회 키(생성 칼럼 meta_*, 인덱스 behavior_event_index_19~21, #81).
 * 키는 앞 128자만 담으므로 128자가 같고 뒤가 다른 값, 대소문자만 다른 값이 섞이지 않는지 확인한다.
 * 실행할 때마다 만든 임의 서비스의 데이터만 만들고 지운다.
 */
@Tag("mysql")
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
class MetadataKeyIndexMySqlTests {
	private static final String SERVICE = "mk-" + UUID.randomUUID();
	private static final LocalDateTime T = LocalDateTime.of(2026, 11, 20, 12, 0);
	private static final String PREFIX = "x".repeat(128);

	@Autowired private JdbcTemplate jdbc;
	@Autowired private JsonMapper mapper;
	@Autowired private BehaviorEventRepository events;
	@Autowired private AdminStatisticsRepository statistics;
	@Autowired private AttemptQueryService attempts;

	@AfterEach
	void cleanOnlyOwnRandomServiceFixtures() {
		jdbc.update("DELETE FROM behavior_event WHERE service_id = ?", SERVICE);
		jdbc.update("DELETE FROM user_account WHERE service_id = ?", SERVICE);
	}

	@Test
	void generatedKeysHoldTheFirst128CharactersAndAreNullWithoutTheField() {
		String user = user();
		insert(user, "BOOKING", T, Map.of("paymentIdentifier", PREFIX + "-tail", "ipAddress", "203.0.113.7", "concertId", "가" + "나".repeat(200)));
		insert(user, "CHECK_IN", T, Map.of("deviceChanged", false));
		var rows = jdbc.queryForList("SELECT meta_payment_identifier p, meta_ip_address i, meta_concert_id c FROM behavior_event"
				+ " WHERE service_id = ? ORDER BY event_id", SERVICE);
		assertEquals(PREFIX, rows.get(0).get("p"));
		assertEquals("203.0.113.7", rows.get(0).get("i"));
		assertEquals("가" + "나".repeat(127), rows.get(0).get("c"), "문자 단위 128자");
		assertNull(rows.get(1).get("p"));
		assertNull(rows.get(1).get("c"));
	}

	@Test
	void cardAndIpCountsMatchOnlyTheFullValue() {
		String a = user(), b = user(), c = user(), d = user();
		String card = PREFIX + "-A", ip = PREFIX + "-ip";
		insert(a, "BOOKING", T, Map.of("paymentIdentifier", card, "ipAddress", ip));
		insert(b, "BOOKING", T, Map.of("paymentIdentifier", card, "ipAddress", ip));
		// 앞 128자가 같고 뒤만 다르다(같은 조회 키).
		insert(c, "BOOKING", T, Map.of("paymentIdentifier", PREFIX + "-B", "ipAddress", PREFIX + "-other"));
		// 대소문자만 다르다.
		insert(d, "BOOKING", T, Map.of("paymentIdentifier", card.toUpperCase(), "ipAddress", ip.toUpperCase()));
		// 다른 이벤트 종류와 구간 밖은 세지 않는다.
		insert(c, "BOOKING_ATTEMPT", T, attempt("p1", "c1", "STARTED", 1, Map.of("paymentIdentifier", card, "ipAddress", ip)));
		insert(d, "BOOKING", T.minusDays(40), Map.of("paymentIdentifier", card, "ipAddress", ip));

		var from = T.minusDays(30);
		assertEquals(2, events.countDistinctUsersByPaymentIdentifier(SERVICE, card, from, T));
		assertEquals(1, events.countDistinctUsersByPaymentIdentifier(SERVICE, PREFIX + "-B", from, T));
		assertEquals(0, events.countDistinctUsersByPaymentIdentifier(SERVICE, PREFIX, from, T));
		assertEquals(2, events.countDistinctUsersByIpAddress(SERVICE, ip, from, T));
		assertEquals(1, events.countDistinctUsersByIpAddress(SERVICE, ip.toUpperCase(), from, T));
		assertEquals(0, events.countDistinctUsersByPaymentIdentifier("other-" + SERVICE, card, from, T));
	}

	@Test
	void recentIpAttemptsJoinOnTheFullIp() {
		String me = user(), same = user(), lookalike = user();
		String ip = PREFIX + "-mine";
		insert(me, "BOOKING_ATTEMPT", T, attempt("m1", "c1", "STARTED", 1, Map.of("ipAddress", ip)));
		insert(me, "BOOKING_ATTEMPT", T, attempt("m1", "c1", "QUEUE", 2, Map.of("ipAddress", ip)));
		insert(same, "BOOKING_ATTEMPT", T, attempt("s1", "c1", "STARTED", 1, Map.of("ipAddress", ip)));
		insert(same, "BOOKING_ATTEMPT", T, attempt("s2", "c1", "STARTED", 1, Map.of("ipAddress", ip)));
		for (int i = 0; i < 5; i++) {
			insert(lookalike, "BOOKING_ATTEMPT", T, attempt("l" + i, "c1", "STARTED", 1, Map.of("ipAddress", PREFIX + "-else")));
		}
		assertEquals(3, events.maxRecentAttemptsFromUserIps(me, T.minusMinutes(10), T));
		assertNull(events.maxRecentAttemptsFromUserIps(me, T, T.plusMinutes(10)));
	}

	@Test
	void concertStatisticsMatchOnlyTheFullConcertId() {
		String a = user(), b = user();
		String concert = PREFIX + "-c", lookalike = PREFIX + "-d";
		insert(a, "BOOKING", T, Map.of("concertId", concert));
		insert(b, "BOOKING", T, Map.of("concertId", concert));
		insert(b, "BOOKING", T, Map.of("concertId", lookalike));
		insert(a, "BOOKING", T, Map.of("concertId", concert.toUpperCase()));
		insert(a, "BOOKING_ATTEMPT", T, attempt("a1", concert, "STARTED", 1, Map.of()));
		insert(b, "BOOKING_ATTEMPT", T, attempt("b1", lookalike, "STARTED", 1, Map.of()));
		assertEquals(2, statistics.distinctBookings(SERVICE, concert, "BOOKING"));
		assertEquals(1, statistics.distinctBookings(SERVICE, lookalike, "BOOKING"));
		assertEquals(1, attempts.count(SERVICE, concert, null));
		assertEquals(1, attempts.count(SERVICE, lookalike, null));
		assertEquals(2, attempts.count(SERVICE, null, null));
	}

	@Test
	void theQueriesCanUseTheNewIndexes() {
		assertTrue(possibleKeys("""
				select count(distinct e.user_id) from behavior_event e where e.service_id = 's' and e.event_type = 'BOOKING'
				  and e.occurred_at between '2026-11-01' and '2026-12-01' and e.meta_payment_identifier = left('p', 128)
				""").contains("behavior_event_index_19"));
		assertTrue(possibleKeys("""
				select count(distinct e.user_id) from behavior_event e where e.service_id = 's' and e.event_type = 'BOOKING'
				  and e.occurred_at between '2026-11-01' and '2026-12-01' and e.meta_ip_address = left('i', 128)
				""").contains("behavior_event_index_20"));
		assertTrue(possibleKeys("""
				select count(*) from behavior_event e where e.service_id = 's' and e.event_type = 'BOOKING_ATTEMPT'
				  and e.meta_concert_id = left('c', 128)
				""").contains("behavior_event_index_21"));
	}

	private String possibleKeys(String sql) {
		return jdbc.queryForList("EXPLAIN " + sql).stream().map(row -> String.valueOf(row.get("possible_keys")))
				.reduce("", String::concat);
	}

	private String user() {
		String id = UUID.randomUUID().toString();
		jdbc.update("INSERT INTO user_account(user_id, service_id, external_user_id) VALUES (?,?,?)", id, SERVICE, id);
		return id;
	}

	private static Map<String, Object> attempt(String attemptId, String concertId, String stage, int sequence,
			Map<String, Object> extra) {
		var metadata = new java.util.LinkedHashMap<String, Object>(Map.of("attemptId", attemptId, "concertId", concertId,
				"stage", stage, "status", "ENTERED", "sequence", sequence));
		metadata.putAll(extra);
		return metadata;
	}

	private void insert(String user, String type, LocalDateTime at, Map<String, Object> metadata) {
		jdbc.update("INSERT INTO behavior_event(user_id, service_id, external_event_id, event_type, booking_id, occurred_at, metadata)"
				+ " VALUES (?,?,?,?,?,?,?)", user, SERVICE, UUID.randomUUID().toString(), type,
				List.of("BOOKING", "CANCEL").contains(type) ? UUID.randomUUID().toString() : null,
				BehaviorEventRepository.UTC_TEXT.format(at), mapper.writeValueAsString(metadata));
	}
}
