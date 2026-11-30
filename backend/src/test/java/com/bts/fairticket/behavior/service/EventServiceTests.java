package com.bts.fairticket.behavior.service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import com.bts.fairticket.behavior.dto.EventRequest;
import com.bts.fairticket.behavior.dto.EventType;
import com.bts.fairticket.behavior.entity.BehaviorEvent;
import com.bts.fairticket.behavior.repository.BehaviorEventRepository;
import com.bts.fairticket.common.exception.ApiException;
import com.bts.fairticket.common.response.ResponseCode;
import com.bts.fairticket.user.entity.UserAccount;
import com.bts.fairticket.user.repository.UserAccountRepository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EventServiceTests {
	private static final MetadataPseudonymizer NO_PSEUDONYM = new MetadataPseudonymizer("");

	@Mock private BehaviorEventRepository events;
	@Mock private UserAccountRepository users;
	@Mock private com.bts.fairticket.credit.service.BookingHistoryService bookingHistory;
	@Mock private EventRegistrationTransaction transaction;

	private EventRequest request(EventType type) {
		return new EventRequest("service", "external", "user", type,
				type == EventType.CHECK_IN ? null : "booking",
				type == EventType.CHECK_IN ? "ticket" : null,
				"2026-10-10T19:30:00Z", Map.of("object", Map.of("a", 1, "b", 2)));
	}

	private BehaviorEvent event(EventRequest request) {
		return new BehaviorEvent(new UserAccount("user", "service", "external-user"),
				request.serviceId(), request.externalEventId(), request.eventType().name(),
				request.bookingId(), request.ticketId(), request.occurrenceTime(), request.metadata());
	}

	@ParameterizedTest
	@EnumSource(EventType.class)
	void savesEachTypeWithOriginalTimeAndMetadata(EventType type) {
		var request = request(type);
		when(users.findByIdForUpdate("user")).thenReturn(Optional.of(new UserAccount("user", "service", "external-user")));
		when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.empty());
		when(events.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
		var result = new EventRegistrationTransaction(events, users, bookingHistory).register(request);
		assertTrue(result.created());
		assertEquals(type.name(), result.event().eventType());
		assertEquals(request.occurredAt(), result.event().occurredAt());
		assertEquals(request.metadata(), result.event().metadata());
		// #40: event_id가 발급되기 전에 사용자 행을 잠근다.
		var order = inOrder(users, events);
		order.verify(users).findByIdForUpdate("user");
		order.verify(events).saveAndFlush(any());
	}

	@Test
	void offsetsNormalizeToUtcAndReplayWithoutSaving() {
		var utc = new EventRequest("service", "external", "user", EventType.BOOKING, "booking", null,
				"2026-09-13T16:53:52+00:00", Map.of());
		var seoul = new EventRequest("service", "external", "user", EventType.BOOKING, "booking", null,
				"2026-09-14T01:53:52+09:00", Map.of());
		assertTrue(utc.isOccurrenceTimeValid());
		assertTrue(seoul.isOccurrenceTimeValid());
		assertEquals(utc.occurrenceTime(), seoul.occurrenceTime());
		assertEquals(LocalDateTime.of(2026, 9, 13, 16, 53, 52), utc.occurrenceTime());
		when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.of(event(utc)));
		var replay = new EventRegistrationTransaction(events, users, bookingHistory).findExisting(seoul).orElseThrow();
		assertFalse(replay.created());
		assertEquals("2026-09-13T16:53:52Z", replay.event().occurredAt());
		verify(events, never()).saveAndFlush(any());
	}

	@Test
	void missingAndOtherServiceUsersAreNotFoundWithoutEventAccess() {
		for (Optional<UserAccount> user : java.util.List.of(Optional.<UserAccount>empty(),
				Optional.of(new UserAccount("user", "other", "external-user")))) {
			when(users.findByIdForUpdate("user")).thenReturn(user);
			var error = assertThrows(ApiException.class,
					() -> new EventRegistrationTransaction(events, users, bookingHistory).register(request(EventType.BOOKING)));
			assertEquals(ResponseCode.USER_NOT_FOUND, error.getResponseCode());
		}
		verifyNoInteractions(events);
	}

	@Test
	void serviceMismatchIsForbiddenBeforeStartingTransaction() {
		var error = assertThrows(ApiException.class,
				() -> new EventService(transaction, NO_PSEUDONYM).collect(request(EventType.BOOKING), "other"));
		assertEquals(ResponseCode.FORBIDDEN, error.getResponseCode());
		verifyNoInteractions(transaction);
	}

	@Test
	void replayIgnoresNestedObjectOrderAndNumberJavaType() {
		var request = request(EventType.BOOKING);
		var saved = event(new EventRequest("service", "external", "user", EventType.BOOKING, "booking", null,
				request.occurredAt(), Map.of("object", Map.of("b", 2L, "a", 1.0))));
		when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.of(saved));
		assertFalse(new EventRegistrationTransaction(events, users, bookingHistory).findExisting(request).orElseThrow().created());
		verify(events, never()).saveAndFlush(any());
	}

	@Test
	void replayUsesResolvedUserIdWhenDatabaseReturnsTheSamePrimaryKey() {
		var request = request(EventType.BOOKING);
		var alias = new EventRequest("service", "external", "USER", EventType.BOOKING,
				"booking", null, request.occurredAt(), request.metadata());
		when(events.findByServiceIdAndExternalEventId("service", "external"))
				.thenReturn(Optional.of(event(request)));
		when(users.findById("USER")).thenReturn(Optional.of(new UserAccount("user", "service", "external-user")));
		assertFalse(new EventRegistrationTransaction(events, users, bookingHistory).findExisting(alias).orElseThrow().created());
		verify(events, never()).saveAndFlush(any());
	}

	@Test
	void everyChangedContentFieldConflictsAndDoesNotOverwrite() {
		var request = request(EventType.BOOKING);
		var user = new UserAccount("user", "service", "external-user");
		var changed = Stream.of(
				new BehaviorEvent(new UserAccount("other", "service", "x"), "service", "external",
						"BOOKING", "booking", null, request.occurrenceTime(), request.metadata()),
				new BehaviorEvent(user, "service", "external", "CANCEL", "booking", null, request.occurrenceTime(), request.metadata()),
				new BehaviorEvent(user, "service", "external", "BOOKING", "other", null, request.occurrenceTime(), request.metadata()),
				new BehaviorEvent(user, "service", "external", "BOOKING", "booking", "ticket", request.occurrenceTime(), request.metadata()),
				new BehaviorEvent(user, "service", "external", "BOOKING", "booking", null, LocalDateTime.now(), request.metadata()),
				new BehaviorEvent(user, "service", "external", "BOOKING", "booking", null, request.occurrenceTime(), Map.of("changed", true)));
		changed.forEach(saved -> {
			when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.of(saved));
			assertEquals(ResponseCode.DATA_CONFLICT, assertThrows(ApiException.class,
					() -> new EventRegistrationTransaction(events, users, bookingHistory).findExisting(request)).getResponseCode());
		});
		verify(events, never()).saveAndFlush(any());
	}

	@Test
	void recoversUniqueCollisionOnlyAfterTransactionFailure() {
		var request = request(EventType.BOOKING);
		var result = new EventRegistrationTransaction.RegistrationResult(
				com.bts.fairticket.behavior.dto.EventResponse.from(event(request)), false);
		when(transaction.register(request, null)).thenThrow(new DataIntegrityViolationException("test collision"));
		when(transaction.findExisting(request, null)).thenReturn(Optional.of(result));
		assertSame(result, new EventService(transaction, NO_PSEUDONYM).collect(request, "service"));
		var order = inOrder(transaction);
		order.verify(transaction).register(request, null);
		order.verify(transaction).findExisting(request, null);
	}

	@Test
	void unresolvedDatabaseConstraintBecomes409() {
		var request = request(EventType.BOOKING);
		when(transaction.register(request, null)).thenThrow(new DataIntegrityViolationException("test constraint"));
		when(transaction.findExisting(request, null)).thenReturn(Optional.empty());
		assertEquals(ResponseCode.DATA_CONFLICT, assertThrows(ApiException.class,
				() -> new EventService(transaction, NO_PSEUDONYM).collect(request, "service")).getResponseCode());
	}

	@Test
	void storesPseudonymizedMetadataAndAcceptsReplayOfRawStoredEvent() {
		var pseudonymizer = new MetadataPseudonymizer(java.util.Base64.getEncoder().encodeToString(new byte[32]));
		var raw = new EventRequest("service", "external", "user", EventType.BOOKING, "booking", null,
				"2026-10-10T19:30:00Z", Map.of("paymentIdentifier", "card-1", "ipAddress", "203.0.113.7", "n", 1));
		var tokenized = pseudonymizer.apply("service", raw.metadata());
		var expectedStored = new EventRequest("service", "external", "user", EventType.BOOKING, "booking", null,
				raw.occurredAt(), tokenized);
		var result = new EventRegistrationTransaction.RegistrationResult(
				com.bts.fairticket.behavior.dto.EventResponse.from(event(expectedStored)), true);
		when(transaction.register(expectedStored, raw.metadata())).thenReturn(result);
		assertSame(result, new EventService(transaction, pseudonymizer).collect(raw, "service"));
		verify(transaction).register(expectedStored, raw.metadata());

		// 가명화 도입 전에 원문으로 저장된 이벤트를 같은 내용으로 재전송하면 409가 아니라 기존 이벤트를 돌려준다.
		when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.of(event(raw)));
		var tx = new EventRegistrationTransaction(events, users, bookingHistory);
		assertFalse(tx.findExisting(expectedStored, raw.metadata()).orElseThrow().created());
		// 토큰으로 저장된 이벤트도 같은 이벤트다.
		when(events.findByServiceIdAndExternalEventId("service", "external")).thenReturn(Optional.of(event(expectedStored)));
		assertFalse(tx.findExisting(expectedStored, raw.metadata()).orElseThrow().created());
		verify(events, never()).saveAndFlush(any());
	}
}
