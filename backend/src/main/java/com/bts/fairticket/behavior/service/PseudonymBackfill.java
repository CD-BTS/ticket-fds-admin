package com.bts.fairticket.behavior.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.bts.fairticket.credit.service.BookingHistoryService;

/**
 * 가명화 도입 전에 원문으로 저장된 결제 식별자·IP를 가명 토큰으로 바꾼다 (BTS_PSEUDONYM_BACKFILL=true일 때 기동 시 1회).
 *
 * <ul>
 *   <li>{@code behavior_event.metadata}의 {@code paymentIdentifier}, {@code ipAddress}를 {@link MetadataPseudonymizer}와
 *       같은 규칙으로 바꾼다. 다른 metadata 키는 건드리지 않는다(JSON_SET).</li>
 *   <li>{@code user_card.card_hash}는 결제 식별자로 계산한 값이므로, 같은 결제수단이 토큰 기준 해시로 이어지도록 옮긴다.
 *       같은 사용자에게 토큰 기준 행이 이미 있으면 합치고(마지막 사용 시각은 큰 값) 원문 기준 행을 지운다.</li>
 *   <li>event_id 순서로 한 번 훑는다. 이미 토큰인 값은 건너뛰므로 다시 실행해도 결과가 같다.</li>
 *   <li>배치마다 해당 사용자들의 {@code user_account} 행을 잠근다. 이벤트 등록과 같은 잠금이라 운영 중에 실행해도
 *       같은 사용자의 이벤트 등록·카드 기록과 섞이지 않는다.</li>
 * </ul>
 * 변환이 끝나면 원문은 DB에 남지 않는다(백업 제외). 실행 전에 백업하고, 끝나면 이 설정을 다시 false로 둔다.
 */
@Component
@ConditionalOnProperty(name = "bts.pseudonym.backfill", havingValue = "true")
public class PseudonymBackfill implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(PseudonymBackfill.class);

	private final JdbcTemplate jdbc;
	private final MetadataPseudonymizer pseudonymizer;
	private final TransactionTemplate transaction;
	private final int batchSize;

	public PseudonymBackfill(JdbcTemplate jdbc, MetadataPseudonymizer pseudonymizer,
			PlatformTransactionManager transactions, @Value("${bts.pseudonym.backfill-batch-size:500}") int batchSize) {
		if (!pseudonymizer.enabled()) {
			throw new IllegalStateException("BTS_PSEUDONYM_BACKFILL requires BTS_PSEUDONYM_KEY.");
		}
		if (batchSize < 1 || batchSize > 5000) {
			throw new IllegalStateException("bts.pseudonym.backfill-batch-size must be between 1 and 5000.");
		}
		this.jdbc = jdbc;
		this.pseudonymizer = pseudonymizer;
		this.transaction = new TransactionTemplate(transactions);
		this.batchSize = batchSize;
	}

	public record Summary(int events, int cardsMoved, int cardsMerged) { }

	private record Row(long eventId, String userId, String serviceId, String eventType, String payment, String ip) { }

	@Override
	public void run(ApplicationArguments args) {
		Summary summary = backfill(null);
		log.info("Pseudonym backfill finished: events={}, user_card moved={}, merged={}. Set BTS_PSEUDONYM_BACKFILL=false.",
				summary.events(), summary.cardsMoved(), summary.cardsMerged());
	}

	/** @param onlyServiceId null이면 전체, 아니면 그 서비스의 이벤트만 (테스트가 자기 데이터만 건드리기 위한 것) */
	public Summary backfill(String onlyServiceId) {
		long lastId = 0;
		int events = 0, moved = 0, merged = 0;
		while (true) {
			List<Row> rows = candidates(lastId, onlyServiceId);
			if (rows.isEmpty()) {
				return new Summary(events, moved, merged);
			}
			lastId = rows.get(rows.size() - 1).eventId();
			int[] counts = transaction.execute(status -> apply(rows));
			events += counts[0];
			moved += counts[1];
			merged += counts[2];
		}
	}

	private List<Row> candidates(long afterId, String onlyServiceId) {
		// 문자열 값이고 아직 토큰이 아닌 행만 고른다. 빈 값 등 바꿀 수 없는 값은 apply에서 건너뛴다(event_id로 전진하므로 반복되지 않는다).
		return jdbc.query("""
				SELECT event_id, user_id, service_id, event_type,
				       CASE WHEN JSON_TYPE(JSON_EXTRACT(metadata, '$.paymentIdentifier')) = 'STRING'
				            THEN JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.paymentIdentifier')) END AS payment,
				       CASE WHEN JSON_TYPE(JSON_EXTRACT(metadata, '$.ipAddress')) = 'STRING'
				            THEN JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.ipAddress')) END AS ip
				FROM behavior_event
				WHERE event_id > ?
				  AND (? IS NULL OR service_id = ?)
				  AND ((JSON_TYPE(JSON_EXTRACT(metadata, '$.paymentIdentifier')) = 'STRING'
				        AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.paymentIdentifier')) NOT LIKE 'ps1:%')
				    OR (JSON_TYPE(JSON_EXTRACT(metadata, '$.ipAddress')) = 'STRING'
				        AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.ipAddress')) NOT LIKE 'ps1:%'))
				ORDER BY event_id
				LIMIT ?
				""", (rs, i) -> new Row(rs.getLong("event_id"), rs.getString("user_id"), rs.getString("service_id"),
						rs.getString("event_type"), rs.getString("payment"), rs.getString("ip")), afterId, onlyServiceId, onlyServiceId, batchSize);
	}

	private int[] apply(List<Row> rows) {
		// 이벤트 등록과 같은 순서(user_account 먼저)로 잠근다. 여러 사용자는 user_id 순서로 잠가 교착을 피한다.
		TreeSet<String> users = new TreeSet<>();
		rows.forEach(row -> users.add(row.userId()));
		for (String userId : users) {
			jdbc.queryForList("SELECT user_id FROM user_account WHERE user_id = ? FOR UPDATE", userId);
		}
		int events = 0, moved = 0, merged = 0;
		for (Row row : rows) {
			String paymentToken = pseudonymizer.token(row.serviceId(), "paymentIdentifier", row.payment());
			String ipToken = pseudonymizer.token(row.serviceId(), "ipAddress", row.ip());
			if (paymentToken == null && ipToken == null) {
				continue;
			}
			List<Object> params = new ArrayList<>();
			StringBuilder set = new StringBuilder("JSON_SET(metadata");
			if (paymentToken != null) {
				set.append(", '$.paymentIdentifier', ?");
				params.add(paymentToken);
			}
			if (ipToken != null) {
				set.append(", '$.ipAddress', ?");
				params.add(ipToken);
			}
			params.add(row.eventId());
			jdbc.update("UPDATE behavior_event SET metadata = " + set + ") WHERE event_id = ?", params.toArray());
			events++;
			if (paymentToken != null && "BOOKING".equals(row.eventType())) {
				int result = moveCard(row, paymentToken);
				if (result == 1) moved++;
				if (result == 2) merged++;
			}
		}
		return new int[] {events, moved, merged};
	}

	/** @return 0 옮길 행 없음, 1 해시만 바꿈, 2 기존 토큰 기준 행과 합침 */
	private int moveCard(Row row, String paymentToken) {
		String oldHash = BookingHistoryService.cardHash(row.serviceId(), Map.of("paymentIdentifier", row.payment()));
		String newHash = BookingHistoryService.cardHash(row.serviceId(), Map.of("paymentIdentifier", paymentToken));
		if (oldHash == null || newHash == null) {
			return 0;
		}
		List<Map<String, Object>> old = jdbc.queryForList(
				"SELECT card_id FROM user_card WHERE user_id = ? AND card_hash = ?", row.userId(), oldHash);
		if (old.isEmpty()) {
			return 0;
		}
		List<Map<String, Object>> current = jdbc.queryForList(
				"SELECT card_id FROM user_card WHERE user_id = ? AND card_hash = ?", row.userId(), newHash);
		if (current.isEmpty()) {
			jdbc.update("UPDATE user_card SET card_hash = ? WHERE user_id = ? AND card_hash = ?",
					newHash, row.userId(), oldHash);
			return 1;
		}
		// 마지막 사용 시각은 DB 안에서 비교한다. Java 시각 타입을 거치면 JVM 시간대에 따라 값이 밀릴 수 있다(#47).
		jdbc.update("""
				UPDATE user_card SET last_used_at = GREATEST(last_used_at,
				    (SELECT t.latest FROM (SELECT MAX(last_used_at) AS latest FROM user_card
				                           WHERE user_id = ? AND card_hash = ?) t))
				WHERE card_id = ?""", row.userId(), oldHash, current.get(0).get("card_id"));
		jdbc.update("DELETE FROM user_card WHERE user_id = ? AND card_hash = ?", row.userId(), oldHash);
		return 2;
	}
}
