# DataTalk AI operations

## Local installation

```sh
./infrastructure/dev-env.sh
docker compose --profile demo up --build -d --wait
docker compose --profile demo ps
```

The initialization script creates a local `.env` with independent random secrets and owner-only permissions. It preserves an existing file. The [demo setup](../README.md) describes the first administrator and both read-only sales connections. To stop the services and retain named volumes, run `docker compose --profile demo down`.

## Local development

Validate the backend and MCP processes against real Testcontainers instances and start the frontend development server:

```sh
./gradlew --no-daemon test :backend:app:bootJar :database-mcp-server:bootJar
cd frontend
npm ci
npm run dev
```

The development server proxies `/api` to the backend. See `frontend/vite.config.ts` for the port and override. For an isolated integration environment, run the Compose stack with a unique project name and gateway port. Separate project names give each environment its own named volumes.

The UI, backend, API, and database MCP service can also be developed independently. Run `:backend:app:bootRun` or `:database-mcp-server:bootRun` from the Gradle root with the corresponding configuration environment. Point `APP_MONGODB_URI` at a reachable metadata database and use matching `MCP_SERVICE_CREDENTIAL` and `CREDENTIAL_ENCRYPTION_KEY` values for the two Java services. Set `MCP_SERVER_URL` on the backend to the MCP endpoint, including `/mcp`.

### Model options

The Compose default is the external Ollama server requested for this project. Use an Ollama server base URL with no `/api/generate` suffix. To start the optional local engine:

```sh
docker compose --profile local-model up -d ollama
docker compose exec ollama ollama pull <model>
```

Set `OLLAMA_BASE_URL=http://ollama:11434` and `OLLAMA_MODEL` to the pulled model, then recreate the backend. The default local profile uses CPU inference and a persistent model volume. [Ollama Docker deployment](https://docs.ollama.com/docker).

### Monitoring

The `monitoring` profile starts Prometheus and Grafana. Set `GRAFANA_ADMIN_PASSWORD` in `.env` before enabling it. A fresh development environment generates it automatically. Grafana is bound to loopback at port 3000 and includes a Prometheus datasource. The Java services expose health status and protected Prometheus metrics for the operator. [Grafana Docker configuration](https://grafana.com/docs/grafana/latest/setup-grafana/configure-docker/).

## Production deployment

- Use a hostname you control and configure `GATEWAY_ADDRESS`, `APP_BIND_IP`, and HTTPS ingress. For Caddy-managed public certificates, make ports 80 and 443 reachable and persist the Caddy data volume. Set `AUTH_COOKIE_SECURE=true`.
- Provide independent deployment secrets, a trusted inference endpoint, database host allowlists, and network rules. Keep the metadata database, the MCP endpoint, the monitoring network, and database routes private. Use database authentication and verified TLS appropriate to your environment.
- Back up the metadata volume and encryption key, ideally as separate assets with controlled access. Test restoration and deploy runtime images from a reviewed revision. Set `OPENAPI_ENABLED=false` if the API reference should be private.
- Tune query time, row, payload, schema sample, active pool, concurrent execution, Ollama context, output token, and retry limits for the workload. Start with `.env.example`.

### Dependency licenses

The source tree includes its Apache 2.0 license. Dependencies, model weights, and container base images retain their own terms. The checked npm lockfile records licenses for the bundled frontend libraries. The resolved Java artifacts include Apache 2.0 MongoDB Java Driver and Apache POI, LGPL 2.1-or-later OpenHTMLtoPDF, and GPLv2 MySQL Connector/J with Oracle's Universal FOSS Exception. The metadata MongoDB and optional Grafana images are separate upstream distributions. Check the packaged license files and upstream terms for the exact versions in a release, and retain the required notices before redistributing binaries or images. [Oracle Connector licensing](https://www.mysql.com/about/legal/licensing/foss-exception/).

## Verification

Run the Gradle test task with a reachable Docker daemon for the real database and MCP tests. Run browser and frontend tests with a Playwright Chromium installation:

```sh
./gradlew --no-daemon test
cd frontend
npm ci
npm test
npx playwright install chromium
npm run e2e
```

The automated model tests use controlled fixtures. To measure the configured model on live data, open **Benchmarks** as an administrator, pick a synthetic sales connection, and run the fixture suite. Review per-case correctness, duration, token counts, and attempts. Actual latency depends on the inference host, model, and dataset.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Gateway unavailable | Confirm port 8080 is free and inspect `docker compose ps`, then check the logs of the unhealthy service. |
| Authentication cookie is unavailable on HTTP | Use the local configuration with `AUTH_COOKIE_SECURE=false`, or reach the application through HTTPS. |
| Setup is already complete | Sign in with the existing administrator account. The metadata volume retains users across restarts. |
| Database host forbidden | Add the intended hostname to `DATABASE_ALLOWED_HOSTS` and recreate the MCP service. Ensure its network reaches the database. |
| Demo authentication fails | Check the selected database, authentication database, TLS mode, and the credentials corresponding to the existing demo volume. Database initialization runs on first start. |
| Empty or missing MongoDB fields | Refresh the schema. Discovery samples documents, so rare fields may fall outside the configured sample. |
| Model unavailable or timing out | Check the base URL, model ID, provider reachability from the backend, and available inference resources. Use the model test action before rerunning a question. |
| Stream stalls behind another proxy | Disable buffering for `/api/v1/chat/stream` and allow the configured request duration. |
