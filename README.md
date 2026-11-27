# DataTalk AI

**Ask your database questions in plain language.** DataTalk AI is a self-hosted analytics workspace for MySQL and MongoDB. Type a question, and it plans a safe, read-only query, runs it, and shows the answer as a table, chart or summary. You can save queries, build dashboards, and export CSV, Excel and PDF reports.

```text
You:          Which 5 products sold the most quantity?
DataTalk AI:  ▸ plans:   SUM(order_items.quantity) per product, joined to products, sorted, top 5
              ▸ checks:  read-only, approved tables and fields only, bounded rows
              ▸ answers: table + bar chart, with the generated query available to inspect
```

## Contents

- [Features](#features)
- [Quick start](#quick-start)
- [Connecting a database](#connecting-a-database)
- [Asking questions](#asking-questions)
- [Architecture](#architecture)
- [How a question is answered](#how-a-question-is-answered)
- [Security model](#security-model)
- [Configuration](#configuration)
- [Development](#development)
- [Project structure](#project-structure)
- [Troubleshooting](#troubleshooting)
- [Documentation](#documentation)

## Features

| Area | What you get |
| --- | --- |
| **Natural-language analytics** | Counts, totals, averages, rankings, time series, filters and joins across related tables, planned by an LLM and checked before anything runs |
| **Schema answers and ER diagrams** | "What tables are there?", "What fields does orders have?" and "Draw the ER diagram" are answered straight from the schema. These answers are instant and never call the model |
| **Results** | Data table, automatic bar, line or pie chart, a plain-language summary, and the generated query |
| **Workspace** | Conversations, query history, saved queries, dashboards, and CSV, Excel and PDF reports |
| **Semantic layer** | A business glossary and approved business metrics that the planner applies |
| **Databases** | MySQL and MongoDB. Connect with a **connection string and a separate password**, or with individual fields |
| **Access control** | ADMIN, ANALYST and VIEWER roles, per-connection allowed tables and excluded fields, and audit logs |
| **AI models** | Any Ollama server and model, with optional API-key auth and a built-in benchmark page |
| **Operations** | Docker Compose, a Caddy gateway with HTTPS, health checks, and optional Prometheus and Grafana monitoring |

## Quick start

**Requirements:** Docker with Compose v2. An Ollama server is optional: the default is the configured external server.

```sh
git clone https://github.com/BK-KAVIYA/datatalk-ai.git
cd datatalk-ai
./infrastructure/dev-env.sh                       # creates .env with fresh random secrets
docker compose --profile demo up --build -d --wait
```

Open **http://127.0.0.1:8080**, then:

1. **Set up the instance.** The first screen creates the platform administrator. Enter a display name, your email, a password of 12 to 72 characters, and the setup token from `.env`:
   ```sh
   grep '^INITIAL_ADMIN_SETUP_TOKEN=' .env | cut -d= -f2
   ```
   The setup screen closes once that account exists.
2. **Invite users.** After setup, anyone can **Create an account** on the sign-in page and gets a private personal workspace. Google sign-in, email verification and password reset turn on when you configure them; see [Accounts and authentication](docs/AUTHENTICATION.md).
3. **Start with data.** New users choose **Explore demo data** (no credentials needed) or **Connect your database**.
4. **Ask a question** in **Analytics**, for example "How many customers are there?" The demo data has 30.

> Port 8080 already in use? Start with `GATEWAY_PORT=8081 GATEWAY_HTTPS_PORT=8444 docker compose --profile demo up -d --wait` and open port 8081 instead.

```mermaid
flowchart LR
    A["./infrastructure/dev-env.sh<br/>generate .env"] --> B["docker compose --profile demo up"]
    B --> C["Create workspace<br/>with the setup token"]
    C --> D["Add a connection<br/>connection string + password"]
    D --> E["Test and save"]
    E --> F["Ask questions in Analytics"]
```

## Connecting a database

Go to **Connections → New connection**. The default method is **Connection string**. Paste the string, then enter the password in its own field so it never has to be part of the string.

```text
mysql://datatalk_reader@demo-mysql:3306/sales?ssl-mode=REQUIRED
mongodb://datatalk_reader@demo-mongodb:27017/sales?authSource=sales
```

The demo password is `DEMO_DB_READ_PASSWORD` in `.env`. The form detects MySQL or MongoDB from the string. Click **Test settings**, then **Save connection**.

**What the connection string understands:**

| | MySQL | MongoDB |
| --- | --- | --- |
| Schemes | `mysql://`, `jdbc:mysql://` | `mongodb://` |
| Parts | `user[:password]@host[:port]/database` | `user[:password]@host[:port]/database` |
| TLS | `ssl-mode=DISABLED\|PREFERRED\|REQUIRED\|VERIFY_CA\|VERIFY_IDENTITY`, or `useSSL=true\|false` | `tls=true\|false` (no `tls` means no TLS, as in other MongoDB tools) |
| Other options | | `authSource`, `replicaSet` |
| Not supported | several hosts | `mongodb+srv://`, several hosts, `tlsAllowInvalidHostnames` |

- A MySQL string without `ssl-mode` uses the strictest setting, `VERIFY_IDENTITY`. For servers with self-signed certificates, add `?ssl-mode=REQUIRED` or choose a TLS mode in the form.
- Percent-encode special characters if you include a password in the string, e.g. `@` → `%40`.
- You can still choose **Individual fields** to enter host, port, user, TLS mode, auth database and replica set separately.

**Connecting your own database:**

- **Approve the host first.** Add the hostname to `DATABASE_ALLOWED_HOSTS` in `.env` and recreate the MCP service. Otherwise the test fails with "The host '…' is not approved".
- **Database on your own machine:** use `host.docker.internal`, not `localhost`. The app runs inside Docker.
- **Use a read-only account.** DataTalk only ever reads, and a read-only user makes that true at the database too.
- On the **Access policies** step, you can limit the connection to specific tables or collections and hide sensitive fields such as `customers.email`.

```mermaid
flowchart LR
    S["Connection string<br/>+ password"] --> P["Backend parses it into<br/>host, port, database, user, TLS"]
    P --> E["Password encrypted<br/>with CREDENTIAL_ENCRYPTION_KEY"]
    E --> M["MCP server checks<br/>DATABASE_ALLOWED_HOSTS"]
    M --> T["Test connection<br/>read-only session"]
    T --> D["Schema discovered and<br/>filtered by access policy"]
```

## Asking questions

| Kind of question | Example | How it is answered |
| --- | --- | --- |
| Structure | "What tables are available?", "What fields does orders have?" | Directly from the schema, with no model call |
| ER diagram | "Create an ER diagram of the database", "ER diagram for customers" | An interactive diagram, with a **Copy as Mermaid** button |
| Plain records | "Show me product details", "List all customers" | Every field of that table, up to 100 rows, with no model call |
| Counts and totals | "How many orders were placed in 2025?" | Planned by the model, then validated |
| Rankings | "Top 3 customers by number of orders" | Grouped count, joined to customers, sorted, limited |
| Time series | "Monthly revenue in 2025" | Grouped by month, shown as a line chart |
| Follow-ups | "Now group it by region", "All the details" | Uses the previous turns of the conversation |

More sample questions with expected results are in [infrastructure/demo-data/QUESTIONS.md](infrastructure/demo-data/QUESTIONS.md).

**The demo dataset.** Both demo databases hold the same synthetic sales data:

```mermaid
erDiagram
    customers ||--o{ orders : "customer_id"
    orders ||--o{ order_items : "order_id"
    products ||--o{ order_items : "product_id"
    categories ||--o{ products : "category_id"
    orders ||--o{ payments : "order_id"
    departments ||--o{ employees : "department_id"

    customers {
        int id PK
        string name
        string region
        date joined_on
    }
    orders {
        int id PK
        int customer_id FK
        date order_date
        string status
        string region
        decimal total_amount
    }
    order_items {
        int id PK
        int order_id FK
        int product_id FK
        int quantity
        decimal revenue
    }
    products {
        int id PK
        string name
        int category_id FK
        decimal unit_price
    }
    categories {
        int id PK
        string name
    }
    payments {
        int id PK
        int order_id FK
        date payment_date
        string method
        decimal amount
    }
    departments {
        int id PK
        string name
    }
    employees {
        int id PK
        string name
        int department_id FK
        date hired_on
        int supervisor_id
    }
```

## Architecture

```mermaid
flowchart LR
    Browser(["Browser"]) -->|HTTPS| Gateway["Caddy gateway<br/>:8080 / :8443"]

    subgraph App["DataTalk AI (Docker Compose)"]
        Gateway --> Frontend["React frontend"]
        Gateway --> Backend["Spring Boot backend<br/>auth · chat · dashboards · reports"]
        Backend --> AI["AI engine<br/>schema answers · planning · charts"]
        Backend -->|MCP over HTTP| MCP["Database MCP server<br/>policy · validation · execution"]
        Backend --> Meta[("Metadata MongoDB<br/>users · conversations · encrypted credentials")]
        MCP --> Meta
    end

    AI -->|"/api/generate"| Ollama["Ollama server<br/>external or local-model profile"]
    MCP -->|read-only| MySQL[("Your MySQL")]
    MCP -->|read-only| Mongo[("Your MongoDB")]
```

| Component | Responsibility |
| --- | --- |
| **Caddy gateway** | The single public entry point. Serves the frontend, proxies `/api`, and terminates TLS |
| **React frontend** | The workspace UI: chat, schema explorer, dashboards, reports, settings and ER diagrams |
| **Backend** (`backend/app`) | Authentication, workspaces and roles, connections, streaming chat, saved queries, dashboards, reports and audit logs |
| **AI engine** (`backend/ai-engine`) | Schema answers, the planning prompt, the Ollama client, retries and chart selection |
| **MCP client** (`backend/mcp-client`) | Authenticated calls from the backend to the database MCP server |
| **Database MCP server** | The only component that touches customer databases: host allowlist, schema discovery, access policy, query validation, native query compilation and bounded execution |
| **Metadata MongoDB** | The application's own data. Database passwords are stored encrypted |

The model never sees credentials or runs SQL. It only proposes a plan in a small JSON query language (UQL), and the MCP server validates and compiles that plan into a native MySQL or MongoDB query. See [docs/MCP_AND_UQL.md](docs/MCP_AND_UQL.md).

## How a question is answered

```mermaid
flowchart TD
    Q["Question"] --> D["Discover the authorized schema"]
    D --> S{"About the structure?<br/>tables · fields · ER diagram"}
    S -->|yes| SA["Answer from the schema<br/>no model call"]
    S -->|no| R{"Plain 'show X details'?"}
    R -->|yes| RP["Build a SELECT of all fields<br/>no model call"]
    R -->|no| M["Ollama plans a UQL query<br/>or asks a clarifying question"]
    M -->|clarification| C["Ask the user"]
    M -->|plan| V{"MCP validates the plan"}
    RP --> V
    V -->|rejected| F["Feed back the exact problem<br/>and the rejected plan"]
    F -->|retry, up to AI_MAX_QUERY_RETRIES| M
    V -->|valid| X["Compile to native SQL or MongoDB<br/>and run read-only"]
    X --> O["Rows, chart, summary"]
```

The browser receives live progress over Server-Sent Events:

```mermaid
sequenceDiagram
    participant U as Browser
    participant B as Backend + AI engine
    participant O as Ollama
    participant M as MCP server
    participant D as Your database
    U->>B: POST /api/v1/chat/stream
    B->>M: Discover schema (cached for 3 minutes)
    M->>D: Read table and column metadata
    B-->>U: progress: schema discovered
    B->>O: Planning prompt + authorized schema
    O-->>B: UQL plan
    B->>M: validate_query
    M-->>B: valid, or a specific error that triggers a retry
    B->>M: execute_query
    M->>D: Bounded read-only query
    D-->>M: Rows
    M-->>B: Normalized result
    B-->>U: result: rows, chart, summary, query
```

## Security model

- **Read-only by design.** The model outputs a plan, never SQL. Plans are checked against the schema and compiled into parameterized, bounded, read-only queries. MySQL sessions are opened read-only.
- **Least exposure.** Only allowed tables and non-excluded fields reach the model, the validator and the results. Result sampling to the model is off by default (`AI_SEND_RESULT_SAMPLE=false`).
- **Credentials.** Database passwords are encrypted at rest with `CREDENTIAL_ENCRYPTION_KEY` and never returned by the API. The backend and the MCP server authenticate to each other with `MCP_SERVICE_CREDENTIAL`.
- **Network.** The MCP server only connects to hosts listed in `DATABASE_ALLOWED_HOSTS`. Only the gateway publishes ports, bound to `127.0.0.1` by default.
- **Accounts and workspaces.** Anyone can sign up and gets a personal workspace. All data is scoped to a workspace, and the platform administrator has no access to other workspaces' data. Sessions use 15-minute access tokens and rotating HttpOnly refresh cookies, with reuse detection. Details are in [docs/AUTHENTICATION.md](docs/AUTHENTICATION.md).
- **Accountability.** Connection changes, tests and queries are written to audit logs, which administrators can view.

Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

## Configuration

All settings live in `.env`. `./infrastructure/dev-env.sh` creates it from [.env.example](.env.example) with random secrets. Restart the affected services after changing it: `docker compose --profile demo up -d`.

| Variable | Default | Purpose |
| --- | --- | --- |
| `GATEWAY_PORT` / `GATEWAY_HTTPS_PORT` | `8080` / `8443` | Published HTTP and HTTPS ports |
| `APP_BIND_IP` | `127.0.0.1` | Interface the gateway binds to |
| `OLLAMA_BASE_URL` | configured server | Ollama server address, **without** `/api` |
| `OLLAMA_MODEL` | `gemma4:26b` | Default model |
| `OLLAMA_API_KEY` | empty | Optional Bearer token for an Ollama server behind an authenticating proxy |
| `OLLAMA_TIMEOUT_SECONDS` | `120` | Time limit per model request |
| `AI_MAX_QUERY_RETRIES` | `2` | Plan corrections after a validation error |
| `AI_SEND_RESULT_SAMPLE` | `false` | Send up to 8 result rows to the model for a written summary |
| `DATABASE_ALLOWED_HOSTS` | `demo-mysql,demo-mongodb` | Database hosts the MCP server may connect to |
| `QUERY_TIMEOUT_SECONDS` / `QUERY_MAX_ROWS` | `30` / `1000` | Per-query limits |
| `APP_TIME_ZONE` | `Asia/Colombo` | Time zone for "today", "this month" and similar |
| `INITIAL_ADMIN_SETUP_TOKEN` | generated | One-time token that creates the platform administrator |
| `APP_PUBLIC_URL` | empty | Address users open; needed for email links and Google sign-in |
| `AUTH_REGISTRATION_ENABLED` | `true` | Allow public sign-up |
| `AUTH_EMAIL_VERIFICATION` | `auto` | Require email verification when SMTP is configured (`required` / `disabled` to force) |
| `SMTP_HOST` and related | empty | Mail server for verification and password reset |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | empty | Optional Google sign-in |
| `JWT_SECRET`, `CREDENTIAL_ENCRYPTION_KEY`, `MCP_SERVICE_CREDENTIAL` | generated | Keep secret, and back up the encryption key |

**Compose profiles:**

| Profile | Adds |
| --- | --- |
| `demo` | Demo MySQL and MongoDB with synthetic sales data |
| `local-model` | A local Ollama container. Run `docker compose exec ollama ollama pull <model>` after starting it |
| `monitoring` | Prometheus, and Grafana on port 3000 |
| `mail` | Mailpit, a local mail catcher at http://127.0.0.1:8025 for testing verification and reset emails |

## Development

```sh
# Backend and MCP server: unit and integration tests (needs Docker for Testcontainers)
./gradlew --no-daemon test

# Frontend
cd frontend
npm ci
npm run dev        # dev server
npm test           # unit tests
npm run build      # typecheck + production build
npm run e2e        # Playwright end-to-end tests
```

To rebuild one service after a change, run for example `docker compose --profile demo up --build -d --wait datatalk-backend`.

CI ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs the Gradle tests, the frontend tests, build and Playwright tests, and a full Compose start-up smoke test.

**Tech stack:** Java 21, Spring Boot 3.5, Spring AI 1.1 (MCP), React 19, TypeScript, Vite, TanStack Query, ECharts, MongoDB, MySQL Connector/J, Caddy and Docker Compose.

## Project structure

```text
.
├── backend/
│   ├── app/                 # Spring Boot API: auth, connections, chat, dashboards, reports
│   ├── ai-engine/           # Planning prompts, Ollama client, schema answers, charts
│   └── mcp-client/          # Client for the database MCP server
├── database-mcp-server/     # Policy, validation, MySQL and MongoDB adapters, execution
├── shared/                  # Shared contracts: connection config, schema, UQL, encryption
├── frontend/                # React workspace UI
├── infrastructure/          # Caddy, Docker, demo data, monitoring, dev-env.sh
├── docs/                    # Architecture, operations, API and UQL reference
└── docker-compose.yml
```

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| "port is already allocated" on start-up | Another app uses 8080. Set `GATEWAY_PORT` and `GATEWAY_HTTPS_PORT` to free ports |
| "MySQL rejected the database credentials." | The saved password is wrong. Edit the connection, re-enter the password, then test and save |
| "The host '…' is not approved" | Add the host to `DATABASE_ALLOWED_HOSTS` and recreate the MCP service |
| "The Ollama server rejected the request" | Check `OLLAMA_API_KEY` |
| "The model '…' is not available" | Pull the model on the Ollama server, or change `OLLAMA_MODEL` |
| "A valid query plan could not be generated. Last problem: …" | The text after "Last problem" says what was wrong. Rephrase, or name the table and fields |
| Answers seem confused | Start a new conversation. Earlier turns are used as context |

Logs: `docker compose logs -f datatalk-backend datatalk-mcp-server`. Rejected plans are logged as `Query plan rejected`. More in [docs/OPERATIONS.md](docs/OPERATIONS.md#troubleshooting).

## Documentation

- [Installation, development, deployment, testing and troubleshooting](docs/OPERATIONS.md)
- [Application, adapter, authentication and query architecture](docs/ARCHITECTURE.md)
- [Accounts, workspaces and authentication](docs/AUTHENTICATION.md)
- [Workspace user guide and REST API](docs/API_AND_WORKSPACE.md)
- [MCP tools and Universal Query Language](docs/MCP_AND_UQL.md)
- [Implementation status and release criteria](docs/IMPLEMENTATION_PLAN.md)
- [Contributing](CONTRIBUTING.md) and [security](SECURITY.md)

## License

DataTalk AI is licensed under the [Apache License 2.0](LICENSE).
