package com.example.minipaas.domain;

/**
 * Why a deployment was made. The reconciler treats every kind the same way: a rollback is just a
 * deployment of an earlier, immutable revision.
 */
public enum DeploymentKind {
	/** The service was registered with its first revision. */
	CREATE,
	/** A new revision, or an existing one, was deployed. */
	DEPLOY,
	/** An earlier revision was deployed again through the rollback endpoint. */
	ROLLBACK,
	/** Environment variables or secrets changed, which makes a new revision of the same image. */
	CONFIG
}
