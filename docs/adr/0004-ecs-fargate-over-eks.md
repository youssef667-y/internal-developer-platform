# ADR 0004: ECS Fargate rather than EKS

## Status

Accepted (Phase 1).

## Context

Tenant containers need somewhere to run. The realistic AWS options are ECS on Fargate, ECS on EC2, EKS (with Fargate or nodes), and App Runner.

## Decision

Run tenant services on **ECS Fargate**, in one cluster, behind one shared ALB.

- **No servers.** EC2-backed ECS or EKS node groups mean patching, AMIs and capacity planning, which is a different project.
- **Cost.** The EKS control plane alone costs about $73/month whether or not anything runs. ECS has no control plane fee, and Fargate bills per second only while tasks run, which suits a sandbox that is destroyed after every session.
- **The point of the project is the controller.** On EKS, the platform would mostly generate Kubernetes manifests and let Kubernetes' own controllers do the reconciling. On ECS, the platform's reconciler is the controller: idempotency, leases, rollout tracking and drift correction are all written here, which is what the project is meant to show.
- **App Runner** is ruled out because it already is what this project builds (spec section 3).

## Consequences

- ECS features are used directly: the deployment circuit breaker with rollback detects broken images, and `minimumHealthyPercent=100` gives zero-downtime rollouts.
- ECS has sharp edges that Kubernetes hides, and they had to be handled explicitly. A service deleted by hand drains for minutes and cannot be recreated meanwhile. The circuit breaker can take a long time to trip: about 5–6 minutes for a container that exits at once, and about 17 minutes for an image that cannot be pulled. All that time the previous revision keeps serving.
- "What I would do at scale": EKS becomes attractive once there are many teams, a need for Kubernetes-native tooling (operators, service mesh, Argo), or multi-cloud portability. The `ComputeProvider` interface (ADR 0003) is where an EKS provider would plug in.
