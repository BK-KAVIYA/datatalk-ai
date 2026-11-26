# DataTalk AI security

## Deployment boundary

Keep the database MCP server and metadata MongoDB on private networks. Only Caddy is published by the default Compose configuration. The MCP caller authenticates with a service credential and asserts a workspace for every tool call. Treat that credential as access to all workspaces available to the service.

The backend checks the signed access token and active membership before looking up workspace data. Refresh tokens are rotated and sent in HTTP-only, same-site cookies. Enable secure cookies and HTTPS when the app is reachable beyond the local machine.

Database credentials are encrypted with AES-256-GCM and authenticated against the workspace and connection ID. Keep the encryption key separate from metadata backups and retain it for disaster recovery. Store secrets in deployment-managed secret storage. Rotate service and JWT credentials through coordinated configuration updates.

Use dedicated read-only database principals and restrict their grants to approved schemas. Set `DATABASE_ALLOWED_HOSTS` explicitly, restrict network egress to the approved database endpoints, and use verified TLS for customer connections. Application checks also restrict entities, fields, joins, query shapes, execution time, and result volume. Apply equivalent restrictions to any independently deployed MCP server.

Only connect a model server you trust with your questions, authorized schema, and semantic definitions. Leave `AI_SEND_RESULT_SAMPLE=false` if result values must stay within the application and database networks. Users with access to a report may rerun its query under the current connection policy.

## Reporting a vulnerability

Contact the deployment operator privately for issues with a running instance. For source issues, contact the maintainers privately through the repository host’s security reporting channel when available. Include the affected revision, the impact, and reproduction steps using synthetic data. Keep customer data and real credentials out of reports.
