package com.tomato.dispatch.handler;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import com.tomato.dispatch.service.ApiConflictException;

@RestControllerAdvice
public class ApiExceptionHandler {

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ApiError> invalidArgument(MethodArgumentNotValidException exception) {
		return badRequest("Request validation failed");
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	ResponseEntity<ApiError> unreadableBody(HttpMessageNotReadableException exception) {
		return badRequest("Request body is invalid");
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	ResponseEntity<ApiError> missingHeader(MissingRequestHeaderException exception) {
		return badRequest("Missing required header: " + exception.getHeaderName());
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<ApiError> invalidParameter(MethodArgumentTypeMismatchException exception) {
		return badRequest("Request parameter is invalid: " + exception.getName());
	}

	@ExceptionHandler(ApiConflictException.class)
	ResponseEntity<ApiError> conflict(ApiConflictException exception) {
		HttpStatus status = "FORBIDDEN".equals(exception.getCode()) ? HttpStatus.FORBIDDEN
				: "ORDER_NOT_FOUND".equals(exception.getCode()) ? HttpStatus.NOT_FOUND
				: "INVALID_SIGNATURE".equals(exception.getCode()) || "REPLAYED_WEBHOOK".equals(exception.getCode())
						? HttpStatus.UNAUTHORIZED
				: "WEBHOOK_CONFLICT".equals(exception.getCode()) ? HttpStatus.CONFLICT
				: "RIDER_AT_CAPACITY".equals(exception.getCode()) || "OFFER_NOT_ACTIVE".equals(exception.getCode())
						|| "OFFER_EXPIRED".equals(exception.getCode()) ? HttpStatus.CONFLICT
				: "PAYMENT_AMOUNT_MISMATCH".equals(exception.getCode()) ? HttpStatus.BAD_REQUEST
				: "ILLEGAL_TRANSITION".equals(exception.getCode()) || "IDEMPOTENCY_CONFLICT".equals(exception.getCode())
						? HttpStatus.CONFLICT
						: HttpStatus.BAD_REQUEST;
		return ResponseEntity.status(status)
				.body(new ApiError(new ErrorDetails(exception.getCode(), exception.getMessage())));
	}

	private ResponseEntity<ApiError> badRequest(String message) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ApiError(new ErrorDetails("INVALID_REQUEST", message)));
	}

	public record ApiError(ErrorDetails error) {
	}

	public record ErrorDetails(String code, String message) {
	}
}
