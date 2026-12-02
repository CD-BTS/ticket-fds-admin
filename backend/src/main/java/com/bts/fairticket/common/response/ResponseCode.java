package com.bts.fairticket.common.response;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

public enum ResponseCode {

	SUCCESS(HttpStatus.OK, "COMMON_200", "요청이 성공했습니다."),
	CREATED(HttpStatus.CREATED, "COMMON_201", "요청이 성공했습니다."),
	INVALID_REQUEST(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 데이터가 올바르지 않습니다."),
	UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "인증이 필요합니다."),
	FORBIDDEN(HttpStatus.FORBIDDEN, "FORBIDDEN", "접근 권한이 없습니다."),
	RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "요청한 리소스를 찾을 수 없습니다."),
	METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "지원하지 않는 요청 메서드입니다."),
	NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE", "지원하지 않는 응답 형식입니다."),
	DATA_CONFLICT(HttpStatus.CONFLICT, "DATA_CONFLICT", "요청이 현재 리소스 상태와 충돌합니다."),
	UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 요청 형식입니다."),
	INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_SERVER_ERROR", "서버 내부 오류가 발생했습니다."),
	SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "현재 서비스를 이용할 수 없습니다."),
	TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요."),

	USER_NOT_FOUND(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "해당 사용자를 찾을 수 없습니다."),
	CONCERT_NOT_FOUND(HttpStatus.NOT_FOUND, "CONCERT_NOT_FOUND", "해당 공연을 찾을 수 없습니다."),
	EVENT_ALREADY_EXISTS(HttpStatus.CONFLICT, "EVENT_ALREADY_EXISTS", "동일한 이벤트 식별자로 서로 다른 내용이 요청되었습니다."),
	REQUEST_FAILED(HttpStatus.BAD_REQUEST, "REQUEST_FAILED", "요청을 처리할 수 없습니다."),
	CREDIT_NOT_FOUND(HttpStatus.NOT_FOUND, "CREDIT_NOT_FOUND", "신용 정보를 찾을 수 없습니다."),
	INVALID_QUERY_PARAMETER(HttpStatus.BAD_REQUEST, "INVALID_QUERY_PARAMETER", "조회 조건이 올바르지 않습니다."),
	INVALID_CONTEXT(HttpStatus.BAD_REQUEST, "INVALID_CONTEXT", "지원하지 않는 정책 요청 상황입니다.");

	private final HttpStatus status;
	private final String code;
	private final String message;

	ResponseCode(HttpStatus status, String code, String message) {
		this.status = status;
		this.code = code;
		this.message = message;
	}

	public HttpStatus getStatus() {
		return status;
	}

	public String getCode() {
		return code;
	}

	public String getMessage() {
		return message;
	}

	// HTTP 상태만 있는 Spring MVC 오류에는 도메인 코드 대신 기본 코드를 사용한다.
	public static ResponseCode forHttpStatus(HttpStatusCode status) {
		return switch (status.value()) {
			case 400 -> INVALID_REQUEST;
			case 401 -> UNAUTHORIZED;
			case 403 -> FORBIDDEN;
			case 404 -> RESOURCE_NOT_FOUND;
			case 405 -> METHOD_NOT_ALLOWED;
			case 406 -> NOT_ACCEPTABLE;
			case 409 -> DATA_CONFLICT;
			case 415 -> UNSUPPORTED_MEDIA_TYPE;
			case 429 -> TOO_MANY_REQUESTS;
			case 503 -> SERVICE_UNAVAILABLE;
			default -> status.is5xxServerError() ? INTERNAL_SERVER_ERROR : REQUEST_FAILED;
		};
	}
}
