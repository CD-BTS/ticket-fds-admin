package com.bts.fairticket.behavior.entity;

import java.time.LocalDateTime;
import java.util.Map;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import com.bts.fairticket.user.entity.UserAccount;

@Entity
@Table(name = "behavior_event",
		uniqueConstraints = @UniqueConstraint(name = "behavior_event_index_3",
				columnNames = {"service_id", "external_event_id"}),
		indexes = {
				@Index(name = "behavior_event_index_4", columnList = "user_id"),
				@Index(name = "behavior_event_index_5", columnList = "user_id,occurred_at"),
				@Index(name = "behavior_event_index_6", columnList = "user_id,event_type,occurred_at"),
				@Index(name = "behavior_event_index_7", columnList = "service_id,booking_id"),
				@Index(name = "behavior_event_index_19", columnList = "service_id,event_type,meta_payment_identifier,occurred_at"),
				@Index(name = "behavior_event_index_20", columnList = "service_id,event_type,meta_ip_address,occurred_at"),
				@Index(name = "behavior_event_index_21", columnList = "service_id,event_type,meta_concert_id"),
				@Index(name = "behavior_event_index_22", columnList = "service_id,event_type,meta_concert_id,user_id,"
						+ "meta_attempt_id,meta_sequence,meta_stage,meta_status,occurred_at")
		})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BehaviorEvent {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	@Column(name = "event_id", nullable = false)
	private Long eventId;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "user_id", referencedColumnName = "user_id", nullable = false)
	private UserAccount user;

	@Column(name = "service_id", nullable = false, length = 50)
	private String serviceId;

	@Column(name = "external_event_id", nullable = false, length = 100)
	private String externalEventId;

	@Column(name = "event_type", nullable = false, length = 30)
	private String eventType;

	@Column(name = "booking_id", nullable = true, length = 100)
	private String bookingId;

	@Column(name = "ticket_id", nullable = true, length = 100)
	private String ticketId;

	@Column(name = "occurred_at", nullable = false, columnDefinition = "datetime(3)")
	// 이벤트 API는 UTC로 정규화한 값을 저장한다. 기존 KST 행은 별도 마이그레이션 대상이다.
	private LocalDateTime occurredAt;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "metadata", nullable = true, columnDefinition = "json")
	private Map<String, Object> metadata;

	// 조회용 생성 칼럼(DB가 metadata에서 계산). 앞 128자만 담으므로 일치 여부는 metadata 원문으로 다시 확인한다.
	@Column(name = "meta_payment_identifier", length = 128, insertable = false, updatable = false)
	private String metaPaymentIdentifier;

	@Column(name = "meta_ip_address", length = 128, insertable = false, updatable = false)
	private String metaIpAddress;

	@Column(name = "meta_concert_id", length = 128, insertable = false, updatable = false)
	private String metaConcertId;

	// 공연 통계가 metadata를 열지 않고 인덱스만으로 답하게 하는 생성 칼럼. 예매 시도 이벤트에서만 값이 있다.
	@Column(name = "meta_attempt_id", length = 128, insertable = false, updatable = false)
	private String metaAttemptId;

	@Column(name = "meta_stage", length = 64, insertable = false, updatable = false)
	private String metaStage;

	@Column(name = "meta_status", length = 64, insertable = false, updatable = false)
	private String metaStatus;

	/** metadata.sequence를 문자열로 담는다. 비교할 때 CAST(... AS UNSIGNED). */
	@Column(name = "meta_sequence", length = 32, insertable = false, updatable = false)
	private String metaSequence;

	public BehaviorEvent(UserAccount user, String serviceId, String externalEventId, String eventType,
			String bookingId, String ticketId, LocalDateTime occurredAt, Map<String, Object> metadata) {
		this.user = user;
		this.serviceId = serviceId;
		this.externalEventId = externalEventId;
		this.eventType = eventType;
		this.bookingId = bookingId;
		this.ticketId = ticketId;
		this.occurredAt = occurredAt;
		this.metadata = metadata;
	}
}
