package com.example.minipaas.web;

import com.example.minipaas.service.DuplicateServiceException;
import com.example.minipaas.service.RevisionNotFoundException;
import com.example.minipaas.service.ServiceDeletingException;
import com.example.minipaas.service.ServiceNotFoundException;
import java.util.stream.Collectors;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

	@ExceptionHandler(ServiceNotFoundException.class)
	ResponseEntity<ApiError> notFound(ServiceNotFoundException exception) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of("SERVICE_NOT_FOUND", exception.getMessage()));
	}

	@ExceptionHandler(RevisionNotFoundException.class)
	ResponseEntity<ApiError> revisionNotFound(RevisionNotFoundException exception) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of("REVISION_NOT_FOUND", exception.getMessage()));
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ResponseEntity<ApiError> invalidRequest(IllegalArgumentException exception) {
		return ResponseEntity.badRequest()
				.body(ApiError.of("INVALID_REQUEST", exception.getMessage()));
	}

	@ExceptionHandler(DuplicateServiceException.class)
	ResponseEntity<ApiError> conflict(DuplicateServiceException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("SERVICE_NAME_EXISTS", exception.getMessage()));
	}

	@ExceptionHandler(ServiceDeletingException.class)
	ResponseEntity<ApiError> serviceDeleting(ServiceDeletingException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("SERVICE_DELETING", exception.getMessage()));
	}

	@ExceptionHandler(OptimisticLockingFailureException.class)
	ResponseEntity<ApiError> concurrentModification(OptimisticLockingFailureException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("CONCURRENT_MODIFICATION",
						"The service was modified by another request; retry the request"));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ApiError> validation(MethodArgumentNotValidException exception) {
		String message = exception.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.collect(Collectors.joining(", "));
		return ResponseEntity.badRequest().body(ApiError.of("VALIDATION_FAILED", message));
	}
}
