package com.example.minipaas.web.application;

import com.example.minipaas.service.RollbackSiteRequest;
import com.example.minipaas.service.SiteResponse;
import com.example.minipaas.service.SiteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Static sites (ADR 0024): a build uploaded as a zip, served by CloudFront from S3, with
 * {@code /api/*} going to one of the application's web services.
 */
@RestController
@Tag(name = "Static sites", description = "Frontends served from S3 through CloudFront")
public class SiteController {

	private final SiteService sites;

	public SiteController(SiteService sites) {
		this.sites = sites;
	}

	@Operation(summary = "Create a static site from a zipped build (index.html at the root or in one folder such as dist/); "
			+ "its CloudFront distribution takes about 5 minutes")
	@PostMapping(path = "/applications/{id}/sites", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ResponseEntity<SiteResponse> create(
			@PathVariable UUID id,
			@Parameter(description = "The site's name") @RequestParam String name,
			@Parameter(description = "The application's web service that /api/* goes to") @RequestParam(required = false) String api,
			@Parameter(description = "The build, as a zip file") @RequestPart("archive") MultipartFile archive) {
		SiteResponse response = sites.create(id, name, api, archive);
		return ResponseEntity.accepted().location(URI.create("/sites/" + response.id())).body(response);
	}

	@Operation(summary = "Read one static site, with its latest builds")
	@GetMapping("/sites/{id}")
	public SiteResponse get(@PathVariable UUID id) {
		return sites.get(id);
	}

	@Operation(summary = "Upload a new build and serve it; the cache is cleared once CloudFront has switched")
	@PostMapping(path = "/sites/{id}/revisions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ResponseEntity<SiteResponse> deploy(
			@PathVariable UUID id,
			@Parameter(description = "The build, as a zip file") @RequestPart("archive") MultipartFile archive) {
		return ResponseEntity.accepted().body(sites.deploy(id, archive));
	}

	@Operation(summary = "Serve an earlier build again")
	@PostMapping("/sites/{id}/rollback")
	public ResponseEntity<SiteResponse> rollback(@PathVariable UUID id, @Valid @RequestBody RollbackSiteRequest request) {
		return ResponseEntity.accepted().body(sites.rollback(id, request.revision()));
	}

	@Operation(summary = "Delete the static site: its distribution, then every build")
	@DeleteMapping("/sites/{id}")
	public ResponseEntity<SiteResponse> delete(
			@PathVariable UUID id,
			@Parameter(description = "The site's name, to confirm") @RequestParam(required = false) String confirm) {
		return ResponseEntity.accepted().body(sites.delete(id, confirm));
	}
}
