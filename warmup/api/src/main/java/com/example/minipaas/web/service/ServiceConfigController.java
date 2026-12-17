package com.example.minipaas.web.service;

import com.example.minipaas.service.DeploymentResponse;
import com.example.minipaas.service.EnvResponse;
import com.example.minipaas.service.PutSecretRequest;
import com.example.minipaas.service.ReplaceEnvRequest;
import com.example.minipaas.service.SecretsResponse;
import com.example.minipaas.service.ServiceConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Environment variables and secrets. Each change deploys a new revision and answers with that
 * deployment.
 */
@RestController
@RequestMapping("/services/{id}")
@Tag(name = "Configuration", description = "Environment variables and secrets")
public class ServiceConfigController {

	private final ServiceConfigService configService;

	public ServiceConfigController(ServiceConfigService configService) {
		this.configService = configService;
	}

	@Operation(summary = "Plain environment variables of the desired revision")
	@GetMapping("/env")
	public EnvResponse env(@PathVariable UUID id) {
		return configService.env(id);
	}

	@Operation(summary = "Replace all plain environment variables and deploy")
	@PutMapping("/env")
	public ResponseEntity<DeploymentResponse> replaceEnv(
			@PathVariable UUID id, @Valid @RequestBody ReplaceEnvRequest request) {
		return ResponseEntity.accepted().body(configService.replaceEnv(id, request.env()));
	}

	@Operation(summary = "Secret names of the desired revision; values are never returned")
	@GetMapping("/secrets")
	public SecretsResponse secrets(@PathVariable UUID id) {
		return configService.secrets(id);
	}

	@Operation(summary = "Set a secret (stored in AWS Secrets Manager, never in the platform database) and deploy")
	@PutMapping("/secrets/{name}")
	public ResponseEntity<DeploymentResponse> putSecret(
			@PathVariable UUID id, @PathVariable String name, @Valid @RequestBody PutSecretRequest request) {
		return ResponseEntity.accepted().body(configService.putSecret(id, name, request.value()));
	}

	@Operation(summary = "Remove a secret from the service and deploy")
	@DeleteMapping("/secrets/{name}")
	public ResponseEntity<DeploymentResponse> deleteSecret(@PathVariable UUID id, @PathVariable String name) {
		return ResponseEntity.accepted().body(configService.deleteSecret(id, name));
	}
}
