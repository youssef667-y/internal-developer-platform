package com.example.minipaas.provider.secrets;

import com.example.minipaas.domain.SecretReference;
import java.util.UUID;

/**
 * Where tenant secret values live. The control plane database only ever holds the
 * {@link SecretReference} this store returns, never a value.
 *
 * <p>Failures are reported as {@link com.example.minipaas.provider.ProviderFailure}.
 */
public interface SecretStore {

	/**
	 * Writes {@code value} as a new version of the secret, creating the secret on first use.
	 *
	 * @return a reference to the version just written
	 */
	SecretReference put(SecretKey key, String value);

	/**
	 * Deletes every secret of the service, for example when the service is deleted. Safe to
	 * repeat: secrets already deleted are skipped.
	 */
	void deleteAll(UUID tenantId, UUID serviceId);
}
