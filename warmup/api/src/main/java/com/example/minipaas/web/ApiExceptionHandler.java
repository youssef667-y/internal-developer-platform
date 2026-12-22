package com.example.minipaas.web;

import com.example.minipaas.service.DuplicateServiceException;
import com.example.minipaas.service.ImageNotAllowedException;
import com.example.minipaas.service.PlatformException;
import com.example.minipaas.service.RevisionNotFoundException;
import com.example.minipaas.provider.ProviderFailure;
import com.example.minipaas.service.RollbackNotPossibleException;
import com.example.minipaas.service.SecretNotFoundException;
import com.example.minipaas.service.ServiceDeletingException;
import com.example.minipaas.service.ServiceNotFoundException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.mapping.PropertyReferenceException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

	@ExceptionHandler(ServiceNotFoundException.class)
	ResponseEntity<ApiError> notFound(ServiceNotFoundException exception) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of("SERVICE_NOT_FOUND", exception.getMessage()));
	}

	@ExceptionHandler(PlatformException.class)
	ResponseEntity<ApiError> platform(PlatformException exception) {
		HttpStatus status = switch (exception.kind()) {
			case INVALID -> HttpStatus.BAD_REQUEST;
			case NOT_FOUND -> HttpStatus.NOT_FOUND;
			case CONFLICT -> HttpStatus.CONFLICT;
		};
		return ResponseEntity.status(status).body(ApiError.of(exception.code(), exception.getMessage()));
	}

	@ExceptionHandler(RevisionNotFoundException.class)
	ResponseEntity<ApiError> revisionNotFound(RevisionNotFoundException exception) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of("REVISION_NOT_FOUND", exception.getMessage()));
	}

	@ExceptionHandler(SecretNotFoundException.class)
	ResponseEntity<ApiError> secretNotFound(SecretNotFoundException exception) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of("SECRET_NOT_FOUND", exception.getMessage()));
	}

	/**
	 * The secret store failed while the API wrote a secret. Details stay in the log; the client
	 * only learns that it can retry.
	 */
	@ExceptionHandler(ProviderFailure.class)
	ResponseEntity<ApiError> providerFailure(ProviderFailure exception) {
		log.warn("Provider call from the API failed: {}", exception.getMessage());
		return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
				.body(ApiError.of("PROVIDER_UNAVAILABLE", "The platform could not reach AWS; retry the request"));
	}

	/** Two requests raced, for example to create the same revision number or service name. */
	@ExceptionHandler(DataIntegrityViolationException.class)
	ResponseEntity<ApiError> integrityViolation(DataIntegrityViolationException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("CONCURRENT_MODIFICATION",
						"The service was modified by another request; retry the request"));
	}

	@ExceptionHandler(ImageNotAllowedException.class)
	ResponseEntity<ApiError> imageNotAllowed(ImageNotAllowedException exception) {
		return ResponseEntity.badRequest()
				.body(ApiError.of("IMAGE_NOT_ALLOWED", exception.getMessage()));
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

	@ExceptionHandler(RollbackNotPossibleException.class)
	ResponseEntity<ApiError> rollbackNotPossible(RollbackNotPossibleException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("ROLLBACK_NOT_POSSIBLE", exception.getMessage()));
	}

	/** A sort parameter naming a property that does not exist. */
	@ExceptionHandler(PropertyReferenceException.class)
	ResponseEntity<ApiError> unknownProperty(PropertyReferenceException exception) {
		return ResponseEntity.badRequest()
				.body(ApiError.of("INVALID_REQUEST", "Unknown property: " + exception.getPropertyName()));
	}

	/** A path variable or parameter of the wrong type, such as an id that is not a UUID. */
	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException exception) {
		return ResponseEntity.badRequest()
				.body(ApiError.of("INVALID_REQUEST", "Invalid value for " + exception.getName()));
	}

	/** A body that is not valid JSON, or holds a value of the wrong type. */
	@ExceptionHandler(HttpMessageNotReadableException.class)
	ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException exception) {
		return ResponseEntity.badRequest()
				.body(ApiError.of("INVALID_REQUEST", "The request body could not be read"));
	}

	@ExceptionHandler(OptimisticLockingFailureException.class)
	ResponseEntity<ApiError> concurrentModification(OptimisticLockingFailureException exception) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ApiError.of("CONCURRENT_MODIFICATION",
						"The service was modified by another request; retry the request"));
	}

	@ExceptionHandler(MaxUploadSizeExceededException.class)
	ResponseEntity<ApiError> uploadTooLarge(MaxUploadSizeExceededException exception) {
		return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
				.body(ApiError.of("UPLOAD_TOO_LARGE", "The upload is larger than 25 MB"));
	}

	@ExceptionHandler({MissingServletRequestPartException.class, MissingServletRequestParameterException.class})
	ResponseEntity<ApiError> missingPart(Exception exception) {
		return ResponseEntity.badRequest().body(ApiError.of("VALIDATION_FAILED", exception.getMessage()));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ApiError> validation(MethodArgumentNotValidException exception) {
		String message = exception.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.collect(Collectors.joining(", "));
		return ResponseEntity.badRequest().body(ApiError.of("VALIDATION_FAILED", message));
	}
}
