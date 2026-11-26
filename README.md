# DataTalk AI

DataTalk AI is a self-hosted analytics workspace for MySQL and MongoDB. Ask a question in plain language, inspect the generated query, and explore the results in a table or chart. Save queries, build dashboards, or export CSV, Excel, and PDF reports.

## Run the demo

Install Docker with Compose v2. From the project directory, run:

```sh
./infrastructure/dev-env.sh
docker compose --profile demo up --build -d --wait
```

Open http://127.0.0.1:8080. Create the initial administrator with the `INITIAL_ADMIN_SETUP_TOKEN` from `.env`. The setup screen closes after the first administrator is created. Workspace administrators can add members from Settings.

In **Connections**, create either synthetic sales connection. Both use the `DEMO_DB_READ_PASSWORD` from `.env`. The quickest way is **Connection string**: paste one of these and enter the password in its own field.

```text
mysql://datatalk_reader@demo-mysql:3306/sales?ssl-mode=REQUIRED
mongodb://datatalk_reader@demo-mongodb:27017/sales?authSource=sales
```

To enter each value separately instead, choose **Individual fields**:

| Field | MySQL | MongoDB |
| --- | --- | --- |
| Host | `demo-mysql` | `demo-mongodb` |
| Port | `3306` | `27017` |
| Database | `sales` | `sales` |
| Username | `datatalk_reader` | `datatalk_reader` |
| Authentication database | | `sales` |
| TLS mode | `REQUIRED` | `DISABLED` |

Test and save the connection. Use **Schema Explorer** to discover the available entities, then select the connection in **Chat**. Ask “How many customers are there?” The seed contains 30 customers in both databases. [More synthetic questions and expected results](infrastructure/demo-data/QUESTIONS.md).

The default inference service is the configured external Ollama server using `gemma4:26b`. Set `OLLAMA_BASE_URL` and `OLLAMA_MODEL` in `.env` to use a different server and model. Questions and the permitted schema go to that server. Result sampling is disabled by default.

## Documentation

- [Installation, development, deployment, testing, and troubleshooting](docs/OPERATIONS.md)
- [Application, adapter, authentication, and query architecture](docs/ARCHITECTURE.md)
- [Workspace user guide and REST API](docs/API_AND_WORKSPACE.md)
- [MCP tools and Universal Query Language](docs/MCP_AND_UQL.md)
- [Implementation status and release criteria](docs/IMPLEMENTATION_PLAN.md)
- [Contributing](CONTRIBUTING.md) and [security](SECURITY.md)

DataTalk AI is licensed under the [Apache License 2.0](LICENSE).
