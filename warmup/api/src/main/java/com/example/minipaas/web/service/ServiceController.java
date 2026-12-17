package com.example.minipaas.web.service;

import com.example.minipaas.service.CreateServiceRequest;
import com.example.minipaas.service.DeployServiceRequest;
import com.example.minipaas.service.DeploymentResponse;
import com.example.minipaas.service.RevisionResponse;
import com.example.minipaas.service.RollbackRequest;
import com.example.minipaas.service.ServiceApplicationService;
import com.example.minipaas.service.ServiceResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/services")
@Tag(name = "Services", description = "Register, deploy, roll back and delete services")
public class ServiceController {

	private final ServiceApplicationService serviceApplicationService;

	public ServiceController(ServiceApplicationService serviceApplicationService) {
		this.serviceApplicationService = serviceApplicationService;
	}

	@Operation(summary = "Register a service with its first revision; it is deployed at once")
	@PostMapping
	public ResponseEntity<ServiceResponse> create(@Valid @RequestBody CreateServiceRequest request) {
		ServiceResponse response = serviceApplicationService.create(request);
		return ResponseEntity.created(URI.create("/services/" + response.id())).body(response);
	}

	@Operation(summary = "List services, with status, URL and conditions")
	@GetMapping
	public Page<ServiceResponse> list(
			@PageableDefault(size = 20, sort = "createdAt") Pageable pageable) {
		return serviceApplicationService.list(pageable);
	}

	@Operation(summary = "Read one service")
	@GetMapping("/{id}")
	public ServiceResponse get(@PathVariable UUID id) {
		return serviceApplicationService.get(id);
	}

	@Operation(summary = "Deploy a new revision, or an existing one by revisionId")
	@PostMapping("/{id}/deploy")
	public ResponseEntity<DeploymentResponse> deploy(
			@PathVariable UUID id,
			@Valid @RequestBody DeployServiceRequest request) {
		return ResponseEntity.accepted().body(serviceApplicationService.deploy(id, request));
	}

	@Operation(summary = "Deployment history, newest first")
	@GetMapping("/{id}/deployments")
	public Page<DeploymentResponse> deployments(
			@PathVariable UUID id,
			@PageableDefault(size = 20, sort = "startedAt") Pageable pageable) {
		return serviceApplicationService.deployments(id, pageable);
	}

	/**
	 * Deploys an earlier revision again: the given one, or by default the last revision that was
	 * deployed successfully before the current one.
	 */
	@Operation(summary = "Roll back to a named revision, or to the last one that worked")
	@PostMapping("/{id}/rollback")
	public ResponseEntity<DeploymentResponse> rollback(
			@PathVariable UUID id,
			@RequestBody(required = false) RollbackRequest request) {
		return ResponseEntity.accepted().body(serviceApplicationService.rollback(id, request));
	}

	@Operation(summary = "List revisions, newest first")
	@GetMapping("/{id}/revisions")
	public Page<RevisionResponse> revisions(
			@PathVariable UUID id,
			@PageableDefault(size = 20, sort = "number", direction = Sort.Direction.DESC) Pageable pageable) {
		return serviceApplicationService.revisions(id, pageable);
	}

	@Operation(summary = "Read one revision")
	@GetMapping("/{id}/revisions/{revisionId}")
	public RevisionResponse revision(@PathVariable UUID id, @PathVariable UUID revisionId) {
		return serviceApplicationService.revision(id, revisionId);
	}

	@Operation(summary = "Delete a service; the reconciler tears it down")
	@DeleteMapping("/{id}")
	public ResponseEntity<ServiceResponse> delete(@PathVariable UUID id) {
		return ResponseEntity.accepted().body(serviceApplicationService.delete(id));
	}
}
