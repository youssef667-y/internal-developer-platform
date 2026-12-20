package com.example.minipaas.web.application;

import com.example.minipaas.service.AddonResponse;
import com.example.minipaas.service.ApplicationResponse;
import com.example.minipaas.service.ApplicationService;
import com.example.minipaas.service.CreateAddonRequest;
import com.example.minipaas.service.CreateApplicationRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Applications: a group of services and managed add-ons deployed in dependency order and
 * deleted in reverse (ADR 0021).
 */
@RestController
@Tag(name = "Applications", description = "Group services with managed add-ons such as PostgreSQL")
public class ApplicationController {

	private final ApplicationService applications;

	public ApplicationController(ApplicationService applications) {
		this.applications = applications;
	}

	@Operation(summary = "Create an application; add services (with applicationId) and add-ons to it")
	@PostMapping("/applications")
	public ResponseEntity<ApplicationResponse> create(@Valid @RequestBody CreateApplicationRequest request) {
		ApplicationResponse response = applications.create(request);
		return ResponseEntity.created(URI.create("/applications/" + response.id())).body(response);
	}

	@Operation(summary = "List applications, with their components and readiness")
	@GetMapping("/applications")
	public Page<ApplicationResponse> list(@PageableDefault(size = 20, sort = "createdAt") Pageable pageable) {
		return applications.list(pageable);
	}

	@Operation(summary = "Read one application: its components, and Ready only when every component is")
	@GetMapping("/applications/{id}")
	public ApplicationResponse get(@PathVariable UUID id) {
		return applications.get(id);
	}

	@Operation(summary = "Delete the application and everything in it: services first, then add-ons, "
			+ "each database with a final snapshot")
	@DeleteMapping("/applications/{id}")
	public ResponseEntity<ApplicationResponse> delete(
			@PathVariable UUID id,
			@Parameter(description = "The application's name, to confirm") @RequestParam(required = false) String confirm) {
		return ResponseEntity.accepted().body(applications.delete(id, confirm));
	}

	@Operation(summary = "Add a managed PostgreSQL database; it is CREATING for several minutes")
	@PostMapping("/applications/{id}/addons")
	public ResponseEntity<AddonResponse> createAddon(
			@PathVariable UUID id, @Valid @RequestBody CreateAddonRequest request) {
		AddonResponse response = applications.createAddon(id, request);
		return ResponseEntity.accepted().location(URI.create("/addons/" + response.id())).body(response);
	}

	@Operation(summary = "Read one add-on")
	@GetMapping("/addons/{id}")
	public AddonResponse addon(@PathVariable UUID id) {
		return applications.addon(id);
	}

	@Operation(summary = "Delete an add-on that no service needs, with a final snapshot")
	@DeleteMapping("/addons/{id}")
	public ResponseEntity<AddonResponse> deleteAddon(
			@PathVariable UUID id,
			@Parameter(description = "The add-on's name, to confirm") @RequestParam(required = false) String confirm) {
		return ResponseEntity.accepted().body(applications.deleteAddon(id, confirm));
	}
}
