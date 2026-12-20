package com.example.minipaas.domain;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "revisions")
public class Revision {

	@Id
	private UUID id;

	@ManyToOne(optional = false)
	@JoinColumn(name = "service_id", nullable = false)
	private Service service;

	@Column(nullable = false)
	private int number;

	@Column(nullable = false)
	private String image;

	@Column(nullable = false)
	private int cpu;

	@Column(nullable = false)
	private int memory;

	@Column(nullable = false)
	private int port;

	@Column(name = "health_check_path", nullable = false)
	private String healthCheckPath;

	@Column(nullable = false, columnDefinition = "jsonb")
	@JdbcTypeCode(SqlTypes.JSON)
	private Map<String, String> env = new HashMap<>();

	/**
	 * Secrets by environment variable name. Only references are stored; the values stay in the
	 * secret store.
	 */
	@Column(nullable = false, columnDefinition = "jsonb")
	@JdbcTypeCode(SqlTypes.JSON)
	private Map<String, SecretReference> secrets = new HashMap<>();

	/**
	 * The add-ons the revision needs, by the environment variable their connection string is
	 * injected as (ADR 0021). Part of the revision, so a rollback goes back to them too. Loaded
	 * eagerly: the reconciler reads it after its transaction has ended.
	 */
	@ElementCollection(fetch = FetchType.EAGER)
	@CollectionTable(name = "revision_addons", joinColumns = @JoinColumn(name = "revision_id"))
	@MapKeyColumn(name = "env_name")
	@Column(name = "addon_id", nullable = false)
	private Map<String, UUID> addons = new HashMap<>();

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	protected Revision() {
	}

	public Revision(Service service, int number, String image, int cpu, int memory,
			int port, String healthCheckPath, Map<String, String> env) {
		this(service, number, image, cpu, memory, port, healthCheckPath, env, Map.of());
	}

	public Revision(Service service, int number, String image, int cpu, int memory,
			int port, String healthCheckPath, Map<String, String> env, Map<String, SecretReference> secrets) {
		this.id = UUID.randomUUID();
		this.service = service;
		this.number = number;
		this.image = image;
		this.cpu = cpu;
		this.memory = memory;
		this.port = port;
		this.healthCheckPath = healthCheckPath;
		this.env = env == null ? new HashMap<>() : new HashMap<>(env);
		this.secrets = secrets == null ? new HashMap<>() : new HashMap<>(secrets);
		this.createdAt = Instant.now();
	}

	public Revision(Service service, int number, String image, int cpu, int memory, int port,
			String healthCheckPath, Map<String, String> env, Map<String, SecretReference> secrets,
			Map<String, UUID> addons) {
		this(service, number, image, cpu, memory, port, healthCheckPath, env, secrets);
		this.addons = addons == null ? new HashMap<>() : new HashMap<>(addons);
	}

	public UUID getId() { return id; }
	public Service getService() { return service; }
	public int getNumber() { return number; }
	public String getImage() { return image; }
	public int getCpu() { return cpu; }
	public int getMemory() { return memory; }
	public int getPort() { return port; }
	public String getHealthCheckPath() { return healthCheckPath; }
	public Map<String, String> getEnv() { return Map.copyOf(env); }
	public Map<String, SecretReference> getSecrets() { return Map.copyOf(secrets); }
	public Map<String, UUID> getAddons() { return Map.copyOf(addons); }
	public Instant getCreatedAt() { return createdAt; }
}
