package com.bts.fairticket.behavior.service;

import java.util.Map;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import com.bts.fairticket.behavior.dto.EventRequest;
import com.bts.fairticket.behavior.service.EventRegistrationTransaction.RegistrationResult;
import com.bts.fairticket.common.exception.ApiException;
import com.bts.fairticket.common.response.ResponseCode;

@Service
public class EventService {
	private final EventRegistrationTransaction transaction;
	private final MetadataPseudonymizer pseudonymizer;

	public EventService(EventRegistrationTransaction transaction, MetadataPseudonymizer pseudonymizer) {
		this.transaction = transaction;
		this.pseudonymizer = pseudonymizer;
	}

	public RegistrationResult collect(EventRequest request, String authenticatedService) {
		if (!authenticatedService.equals(request.serviceId())) {
			throw new ApiException(ResponseCode.FORBIDDEN);
		}
		// 결제 식별자·IP는 저장 전에 가명 토큰으로 바꾼다. 이후의 저장, 중복 판정, 관람 이력·카드 기록은 모두 토큰을 쓴다.
		Map<String, Object> received = request.metadata();
		Map<String, Object> stored = pseudonymizer.apply(request.serviceId(), received);
		EventRequest toStore = stored == received ? request : new EventRequest(request.serviceId(),
				request.externalEventId(), request.userId(), request.eventType(), request.bookingId(),
				request.ticketId(), request.occurredAt(), stored);
		Map<String, Object> alternative = stored == received ? null : received;
		try {
			return transaction.register(toStore, alternative);
		} catch (DataIntegrityViolationException exception) {
			return transaction.findExisting(toStore, alternative)
					.orElseThrow(() -> new ApiException(ResponseCode.DATA_CONFLICT));
		}
	}
}
