# Workspace and REST API

## Workspace

1. Sign in and choose a database connection. Administrators set connection credentials, approved tables or collections, and excluded fields.
2. Use Schema Explorer to review fields and relationships. Use Glossary and the available semantic settings to define shared terms and calculations.
3. Open Chat and ask a question. Follow the execution steps, review the result, and inspect the redacted native query. Ask follow-up questions within the same conversation and connection.
4. Use a query's save action to keep a reusable definition. Add saved queries to a dashboard and refresh widgets when current data is needed.
5. Generate CSV, Excel, or PDF from query history or the result actions. Downloads rerun the authorized plan, so data can change between generation and download.
6. Administrators can review workspace membership, audit logs, the configured model, and benchmark runs.

## API reference

The paths below are under `/api/v1`. When OpenAPI is enabled, see `/swagger-ui/index.html` or `/v3/api-docs` on the application origin. Use the `Authorization: Bearer <access-token>` header for workspace requests. Browser clients refresh through the same-origin HTTP-only cookie.

| Resource | Routes |
| --- | --- |
| Authentication | `GET/POST /auth/setup`, `POST /auth/login`, `POST /auth/refresh`, `POST /auth/logout`, `GET /auth/me` |
| Workspace members | `GET/POST /workspace/users`, `PUT /workspace/users/{id}/role` |
| Connections | `GET/POST /connections`, `GET/PUT/DELETE /connections/{id}`, `POST /connections/test`, `POST /connections/{id}/test` |
| Schema | `GET /connections/{id}/schema`, `POST /connections/{id}/refresh-schema`, `GET /connections/{id}/capabilities` |
| Conversations | `GET/POST /conversations`, `GET/PUT/DELETE /conversations/{id}` |
| Chat | `POST /chat/stream`, `POST /chat/{requestId}/cancel` |
| Query history | `GET /queries/history`, `GET /queries/{id}`, `POST /queries/{id}/save`, `POST /queries/{id}/rerun` |
| Saved queries | `GET /saved-queries`, `POST /saved-queries/{id}/rerun`, `DELETE /saved-queries/{id}` |
| Semantics | `GET/POST /glossary`, `DELETE /glossary/{id}`, `GET/POST /business-metrics`, `DELETE /business-metrics/{id}`, `POST /business-metrics/{id}/evaluate` |
| Relationships | `GET/POST /connections/{id}/relationships`, `DELETE /connections/{id}/relationships/{relationshipId}` |
| Dashboards | `GET/POST /dashboards`, `GET/PUT/DELETE /dashboards/{id}`, `POST /dashboards/{id}/widgets`, `POST /dashboards/{id}/widgets/{widgetId}/refresh` |
| Reports | `GET /reports`, `POST /reports/generate`, `GET /reports/{id}/download` |
| Model and benchmark | `GET /models`, `POST /models/{id}/test`, `GET/POST /benchmarks` |
| Audit | `GET /audit-logs` |

To ask a question, create a conversation and post its ID, a connection ID, and the question to `/chat/stream`. You can include `model` and a client-generated `requestId`. The response is `text/event-stream` with JSON event bodies. `progress` carries stages, optional text deltas, and the request ID. `result` contains a clarification or the query output and chart description. `failure` contains a stable error code and a readable message. An authenticated client can request cancellation by the same request ID.

For reproducible benchmarking, post the connection ID for a synthetic sales database to `/benchmarks`. The response gives the run ID. Poll the runs endpoint for per-case results and timings.
