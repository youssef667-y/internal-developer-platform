package com.example.minipaas.web.service;

import com.example.minipaas.service.AuditEventResponse;
import com.example.minipaas.service.AuditLog;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Audit", description = "Who changed what, and what the reconciler concluded; newest first")
public class AuditController {

	private static final int MAX_PAGE_SIZE = 100;

	private final AuditLog auditLog;

	public AuditController(AuditLog auditLog) {
		this.auditLog = auditLog;
	}

	@Operation(summary = "The tenant's audit log")
	@GetMapping("/audit")
	public Page<AuditEventResponse> tenant(@PageableDefault(size = 50) Pageable pageable) {
		return auditLog.list(null, newestFirst(pageable));
	}

	@Operation(summary = "The audit log of one service")
	@GetMapping("/services/{id}/audit")
	public Page<AuditEventResponse> service(@PathVariable UUID id, @PageableDefault(size = 50) Pageable pageable) {
		return auditLog.list(id, newestFirst(pageable));
	}

	/** The order is fixed (newest first); only the page and its size come from the request. */
	private static Pageable newestFirst(Pageable pageable) {
		return PageRequest.of(pageable.getPageNumber(), Math.min(pageable.getPageSize(), MAX_PAGE_SIZE));
	}
}
