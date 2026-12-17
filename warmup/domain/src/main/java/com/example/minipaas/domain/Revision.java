package com.example.minipaas.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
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

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	protected Revision() {
	}

	public Revision(Service service, int number, String image, int cpu, int memory,
			int port, String healthCheckPath, Map<String, String> env) {
		this.id = UUID.randomUUID();
		this.service = service;
		this.number = number;
		this.image = image;
		this.cpu = cpu;
		this.memory = memory;
		this.port = port;
		this.healthCheckPath = healthCheckPath;
		this.env = env == null ? new HashMap<>() : new HashMap<>(env);
		this.createdAt = Instant.now();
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
	public Instant getCreatedAt() { return createdAt; }
}
