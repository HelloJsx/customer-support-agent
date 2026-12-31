# Kubernetes deployment (multi-replica)

The application is stateless at the HTTP layer and keeps all shared state in PostgreSQL and
Redis, so it runs as a normal multi-replica `Deployment` without session affinity.

## Files

- `namespace.yaml`, `configmap.yaml`, `deployment.yaml`, `service.yaml`, `ingress.yaml`, `pdb.yaml`
- `kustomization.yaml` — applies the base resources; update `images` to your registry/tag
- `secret.env.example` — template for the required Secret (never commit `secret.env`)
- `optional/servicemonitor.yaml` — Prometheus Operator scrape config
- `optional/keda-scaledobject.yaml` — scale on in-flight chat requests (`chat_admission_active`)

## Prerequisites

1. **PostgreSQL** with `pgvector` (managed or HA) and enough connections for all replicas:
   `replicas * DB_POOL_MAX_SIZE` must stay below `max_connections`, or put PgBouncer in front.
   Keep `SEED_DEMO_DATA=false` in production.
2. **Redis** with HA (managed primary endpoint, Sentinel or Cluster). Standard endpoint auth/TLS is
   wired through `REDIS_USERNAME` / `REDIS_PASSWORD` / `REDIS_SSL`; for Sentinel/Cluster use Spring
   Boot's `SPRING_DATA_REDIS_SENTINEL_*` / `SPRING_DATA_REDIS_CLUSTER_*` environment variables.
3. **Secret** created out of band:
   ```bash
   cp deploy/k8s/secret.env.example deploy/k8s/secret.env
   # fill in real values, then:
   kubectl apply -f deploy/k8s/namespace.yaml
   kubectl -n customer-support-agent create secret generic customer-support-agent-secrets \
     --from-env-file=deploy/k8s/secret.env
   ```
4. **Image** built from `Dockerfile` and pushed; update `images` in `kustomization.yaml` (or use
   `kustomize edit set image`). The image runs as UID/GID `10001`.

## Apply

```bash
kubectl apply -k deploy/k8s
```

Update `DB_HOST` / `DB_NAME` / `DB_USER`, `REDIS_HOST`, ingress host/TLS and the Secret values
first. For Prometheus scraping create the metrics token Secret and apply the optional ServiceMonitor:

```bash
kubectl -n customer-support-agent create secret generic customer-support-agent-metrics \
  --from-literal=token=<ADMIN_OR_SERVICE_API_KEY>
kubectl apply -f deploy/k8s/optional/servicemonitor.yaml
```

## Runtime behavior

- **Probes**: `/actuator/health/liveness` (startup/liveness) and `/actuator/health/readiness`
  (readiness; Spring Boot transitions to ready after the startup runners finish). Root health
  (`/actuator/health`) still reports DB/Redis details for authorized callers.
- **Graceful shutdown**: `preStop` sleeps 10s so endpoints are removed before shutdown; Spring
  `server.shutdown=graceful` with `SHUTDOWN_TIMEOUT` (ConfigMap: 30s) drains in-flight work inside
  `terminationGracePeriodSeconds: 60`. Long-lived SSE clients reconnect and catch up via
  `afterId`/`since`; chat retries replay through `clientMessageId` idempotency.
- **Long connections**: Ingress disables proxy buffering and raises read/send timeouts to 1h.
  Any external load balancer in front of the Ingress should keep its idle timeout above the 15s
  SSE heartbeat (`AGENT_CONVERSATION_EVENTS_HEARTBEAT`).
- **Startup safety**: Flyway uses PostgreSQL advisory locks; classpath knowledge seeding tolerates
  concurrent inserts through the unique `doc_key` constraint; demo seeding is disabled; startup
  vector reindex is guarded by `SchedulerLock` (`knowledge-index-bootstrap`).
- **Monitoring**: `/actuator/prometheus` exposes Micrometer metrics including
  `chat_admission_active` (current in-flight chat requests per instance). It requires the `ADMIN`
  or `SERVICE` role (bearer API key), matching the existing `/actuator/**` rule.
- **Autoscaling**: `optional/keda-scaledobject.yaml` scales on `chat_admission_active`. A plain
  `HPA` on CPU is a poor fit for LLM-bound traffic; if you use Prometheus Adapter instead of KEDA,
  expose the same metric as a Pods metric and target the per-pod average.
- **Rolling updates**: `maxUnavailable: 0` with `PodDisruptionBudget minAvailable: 1`; run at
  least 2 replicas so a single pod disruption keeps the service available.
