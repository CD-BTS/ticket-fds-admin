package com.bts.fairticket.user;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.bts.fairticket.user.dto.UserQuery;
import com.bts.fairticket.user.dto.UserResponse;
import com.bts.fairticket.user.repository.UserQueryRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 공연 참여 사용자 조건(#89). 생성 칼럼(meta_concert_id, meta_stage, meta_status)으로 바꾼 조건이
 * 수정 전 조건(metadata 원문 JSON 비교 + hex 비교)과 같은 사용자를 고르는지 확인한다.
 * 실행할 때마다 만든 임의 서비스 · 공연의 데이터만 만들고 지운다.
 */
@Tag("mysql")
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
class ConcertUserFilterMySqlTests {
	private static final String SERVICE = "cu-" + UUID.randomUUID();
	private static final String OTHER = "cu-" + UUID.randomUUID();
	/** 다른 테스트 · 기존 데이터와 겹치지 않는 공연 ID(38자, 최대 50자). 대문자 변형이 항상 다르도록 소문자로 시작한다. */
	private static final String CONCERT = "c-" + UUID.randomUUID();

	/** 수정 전 조건 그대로: 사용자마다 그 사용자의 이벤트 metadata를 열어 확인한다. */
	private static final String LEGACY = """
			select u.user_id from user_account u where exists (select 1 from behavior_event e
			  where e.user_id = u.user_id and e.service_id = u.service_id and hex(e.service_id) = hex(u.service_id)
			    and e.event_type = 'BOOKING_ATTEMPT'
			    and JSON_UNQUOTE(JSON_EXTRACT(e.metadata, '$.concertId')) = ?
			    and hex(JSON_UNQUOTE(JSON_EXTRACT(e.metadata, '$.concertId'))) = hex(?)
			    and JSON_UNQUOTE(JSON_EXTRACT(e.metadata, '$.stage')) = 'STARTED'
			    and JSON_UNQUOTE(JSON_EXTRACT(e.metadata, '$.status')) = 'ENTERED')
			""";

	@Autowired private JdbcTemplate jdbc;
	@Autowired private JsonMapper mapper;
	@Autowired private UserQueryRepository users;

	@AfterEach
	void cleanOnlyOwnRandomServiceFixtures() {
		jdbc.update("DELETE FROM behavior_event WHERE service_id IN (?, ?)", SERVICE, OTHER);
		jdbc.update("DELETE FROM user_credit WHERE user_id IN (SELECT user_id FROM user_account WHERE service_id IN (?, ?))",
				SERVICE, OTHER);
		jdbc.update("DELETE FROM user_account WHERE service_id IN (?, ?)", SERVICE, OTHER);
	}

	@Test
	void onlyUsersWhoStartedAnAttemptForThisConcertInTheirOwnServiceAreIncluded() {
		String once = user(SERVICE), twice = user(SERVICE), otherService = user(OTHER);
		attempt(once, SERVICE, CONCERT, "STARTED", "ENTERED");
		attempt(twice, SERVICE, CONCERT, "STARTED", "ENTERED");
		attempt(twice, SERVICE, CONCERT, "STARTED", "ENTERED"); // 시도가 여러 번이어도 한 번만 나온다
		attempt(twice, SERVICE, CONCERT, "PAYMENT", "ENTERED");
		attempt(otherService, OTHER, CONCERT, "STARTED", "ENTERED"); // 다른 서비스의 같은 공연 ID

		// 아래 사용자는 모두 빠져야 한다.
		user(SERVICE); // 이벤트 없음
		attempt(user(SERVICE), SERVICE, "other-" + CONCERT, "STARTED", "ENTERED"); // 다른 공연
		attempt(user(SERVICE), SERVICE, CONCERT.toUpperCase(), "STARTED", "ENTERED"); // 대소문자만 다른 공연
		attempt(user(SERVICE), SERVICE, CONCERT + " ", "STARTED", "ENTERED"); // 끝 공백만 다른 공연
		attempt(user(SERVICE), SERVICE, CONCERT + "-2", "STARTED", "ENTERED"); // 이 공연 ID로 시작하는 다른 공연
		attempt(user(SERVICE), SERVICE, CONCERT, "PAYMENT", "ENTERED"); // STARTED가 아닌 단계
		attempt(user(SERVICE), SERVICE, CONCERT, "started", "ENTERED");
		attempt(user(SERVICE), SERVICE, CONCERT, "STARTED", "COMPLETED"); // ENTERED가 아닌 상태
		attempt(user(SERVICE), SERVICE, CONCERT, "STARTED", "entered");
		event(user(SERVICE), SERVICE, "BOOKING", metadata(CONCERT, "STARTED", "ENTERED")); // 예매 시도가 아닌 이벤트
		var noStage = metadata(CONCERT, "STARTED", "ENTERED");
		noStage.remove("stage");
		event(user(SERVICE), SERVICE, "BOOKING_ATTEMPT", noStage); // 단계 없음
		// 이벤트의 서비스가 사용자의 서비스와 다르다(잘못 연결된 이벤트).
		attempt(user(OTHER), SERVICE, CONCERT, "STARTED", "ENTERED");

		assertEquals(Set.of(once, twice), find(Set.of(SERVICE), CONCERT));
		assertEquals(legacy(Set.of(SERVICE), CONCERT), find(Set.of(SERVICE), CONCERT));

		assertEquals(Set.of(otherService), find(Set.of(OTHER), CONCERT));
		assertEquals(legacy(Set.of(OTHER), CONCERT), find(Set.of(OTHER), CONCERT));

		// 전체 서비스 범위(전역 관리자 키). 공연 ID가 이 실행에서만 쓰는 값이라 다른 데이터는 걸리지 않는다.
		assertEquals(Set.of(once, twice, otherService), find(null, CONCERT));
		assertEquals(legacy(null, CONCERT), find(null, CONCERT));

		// 변형된 공연 ID로 찾으면 그 공연의 사용자만 나온다.
		for (String variant : new String[]{CONCERT.toUpperCase(), CONCERT + " ", CONCERT + "-2", "other-" + CONCERT}) {
			var found = find(Set.of(SERVICE), variant);
			assertEquals(1, found.size(), variant);
			assertEquals(legacy(Set.of(SERVICE), variant), found, variant);
		}
		assertEquals(Set.of(), find(Set.of(SERVICE), "none-" + CONCERT));
	}

	@Test
	void pagingCountsEachParticipantOnce() {
		for (int i = 0; i < 5; i++) {
			String id = user(SERVICE);
			for (int n = 0; n <= i; n++) attempt(id, SERVICE, CONCERT, "STARTED", "ENTERED");
		}
		user(SERVICE);
		var page = users.find(query(0, 2), Set.of(SERVICE), CONCERT);
		assertEquals(5, page.totalElements());
		assertEquals(2, page.content().size());
		var all = new java.util.ArrayList<String>();
		for (int p = 0; p < 3; p++) {
			users.find(query(p, 2), Set.of(SERVICE), CONCERT).content().forEach(user -> all.add(user.userId()));
		}
		assertEquals(5, all.size());
		assertEquals(legacy(Set.of(SERVICE), CONCERT), Set.copyOf(all));
	}

	private Set<String> find(Set<String> services, String concertId) {
		var page = users.find(query(0, 100), services, concertId);
		var ids = page.content().stream().map(UserResponse::userId).collect(Collectors.toSet());
		assertEquals(ids.size(), page.content().size(), "같은 사용자가 두 번 나오지 않는다");
		assertEquals(ids.size(), page.totalElements());
		return ids;
	}

	private Set<String> legacy(Set<String> services, String concertId) {
		if (services == null) return Set.copyOf(jdbc.queryForList(LEGACY, String.class, concertId, concertId));
		String service = services.iterator().next();
		return Set.copyOf(jdbc.queryForList(LEGACY + " and u.service_id = ? and hex(u.service_id) = hex(?)", String.class,
				concertId, concertId, service, service));
	}

	private static UserQuery query(int page, int size) {
		return new UserQuery(page, size, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
	}

	private String user(String service) {
		String id = UUID.randomUUID().toString();
		jdbc.update("INSERT INTO user_account(user_id, service_id, external_user_id) VALUES (?,?,?)", id, service, id);
		jdbc.update("INSERT INTO user_credit(user_id, credit_score) VALUES (?, 50)", id);
		return id;
	}

	private void attempt(String user, String service, String concertId, String stage, String status) {
		event(user, service, "BOOKING_ATTEMPT", metadata(concertId, stage, status));
	}

	private static Map<String, Object> metadata(String concertId, String stage, String status) {
		return new LinkedHashMap<>(Map.of("attemptId", UUID.randomUUID().toString(), "concertId", concertId,
				"stage", stage, "status", status, "sequence", 1));
	}

	private void event(String user, String service, String type, Map<String, Object> metadata) {
		jdbc.update("INSERT INTO behavior_event(user_id, service_id, external_event_id, event_type, booking_id, occurred_at, metadata)"
				+ " VALUES (?,?,?,?,?,'2026-11-20 12:00:00.000',?)", user, service, UUID.randomUUID().toString(), type,
				"BOOKING".equals(type) ? UUID.randomUUID().toString() : null, mapper.writeValueAsString(metadata));
	}
}
