package com.example.minipaas.provider;

/**
 * An add-on a service's revision needs, resolved to what the compute provider has to wire in
 * (ADR 0021).
 *
 * @param envName                the environment variable the connection string is injected as
 * @param connectionSecretRef    where the container reads it from: for ECS, a Secrets Manager
 *                               {@code valueFrom}, already pointing at the right JSON key
 * @param clientSecurityGroupRef the security group the service's tasks must carry to be let in
 */
public record AddonBinding(String envName, String connectionSecretRef, String clientSecurityGroupRef) {

	public AddonBinding {
		if (envName == null || envName.isBlank() || connectionSecretRef == null || connectionSecretRef.isBlank()
				|| clientSecurityGroupRef == null || clientSecurityGroupRef.isBlank()) {
			throw new IllegalArgumentException("envName, connectionSecretRef and clientSecurityGroupRef are required");
		}
	}
}
