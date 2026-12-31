# A deliberately broken service: the container exits right after starting, so every task
# stops and the ECS deployment circuit breaker trips. Deploying it shows the failure path:
# the deployment ends FAILED and the previous revision keeps serving.
FROM alpine:3.25

CMD ["sh", "-c", "echo 'broken sample: exiting on purpose' && exit 1"]
