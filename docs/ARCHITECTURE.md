# DataTalk AI architecture

The React client talks to one Spring Boot application. The application owns identity, conversations, saved queries, dashboards, semantic definitions, reports, and audit history. A separate Spring AI MCP server owns customer database access. Both services use the application's metadata MongoDB.

```mermaid
flowchart LR
    Browser --> Caddy
    Caddy --> Frontend[React frontend]
    Caddy --> Backend[Spring Boot API]
    Backend --> Models[Ollama]
    Backend --> MCP[Database MCP server]
    Backend --> Metadata[(Metadata MongoDB)]
    MCP --> Metadata
    MCP --> MySQL[(Customer MySQL)]
    MCP --> MongoDB[(Customer MongoDB)]
```

| Module | Responsibility |
| --- | --- |
| `shared` | Connection, schema, UQL, result, and credential encryption contracts |
| `backend/app` | Web and security, metadata, streaming chat, reporting, and metrics |
| `backend/ai-engine` | Model integration, planning prompts, context, summary, and chart selection |
| `backend/mcp-client` | Authenticated MCP transport and typed tool results |
| `database-mcp-server` | Tool registration, policy, adapters, validation, compilation, and execution |
| `frontend` | Same-origin React workspace |

## Authentication

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as App
    participant M as Metadata
    B->>A: Initial setup or sign in
    A->>M: Check setup token or password and membership
    A-->>B: Access token and HTTP-only refresh cookie
    B->>A: Authorized API request
    A->>M: Resolve active membership
    A-->>B: Workspace-scoped response
    B->>A: Refresh with cookie
    A-->>B: Rotated session
```

## Analytics and MCP communication

```mermaid
sequenceDiagram
    participant U as Browser
    participant A as App and AI engine
    participant O as Ollama
    participant M as MCP server
    participant D as Customer DB
    U->>A: POST chat/stream
    A->>M: Initialize MCP and discover schema
    M->>D: Discover authorized metadata
    A->>O: Stream structured query plan
    O-->>A: UQL or clarification
    A->>M: Validate and execute UQL
    M->>D: Run the bounded native query
    D-->>M: Rows
    M-->>A: Normalized result and query explanation
    A-->>U: SSE progress and final result
```

The model contract uses Spring AI message types. The Ollama provider uses `/api/generate` with a structured format and parses NDJSON incrementally. The planning prompt includes the question, authorized schema, a bounded conversation context, and configured business context. Output is strictly decoded as either UQL or a clarification. Validation errors may feed a bounded correction retry. The default summary is based on the query outcome and metadata. An operator may enable a separate summary prompt with a bounded result sample.

Schema discovery uses JDBC table, column, and foreign key metadata for MySQL. MongoDB uses bounded field and type sampling and configured relationships. The MCP server applies connection and field policy and caches the resulting schema. Administrators can refresh it after schema or access changes.

## Adapter development

```mermaid
flowchart LR
    Policy[Workspace connection policy] --> Registry[Adapter registry]
    Registry --> Session[Bounded adapter session]
    Session --> Discover[Discover schema]
    Discover --> Filter[Entity and field policy]
    Filter --> Validate[UQL validation]
    Validate --> Compile[Native compiler]
    Compile --> Execute[Read-only query execution]
    Execute --> Normalize[Bounded result normalization]
```

Implement `DatabaseAdapter` and its `Session` in the MCP server. Add a database type and register the Spring component. Define supported capabilities, open a bounded connection pool using the supplied secret, and return the shared schema with precise scalar types and relationships. Compile only `ValidatedQuery` objects. Supply native parameter binding or typed driver expressions, hard read limits, timeout support, and redacted query explanations. Normalize columns and rows to `QueryResult` and close all resources on invalidation or shutdown.

Add real database and MCP tests for connection, schema, capability, validation, execution, grants, and pool cleanup. Extend the frontend connection form only for controls specific to the new adapter.

## Deployment networks

```mermaid
flowchart TD
    Browser --> Gateway[Published Caddy gateway]
    subgraph Edge[Edge network]
        Gateway --> UI[Frontend]
        Gateway --> App[Backend]
        App --> Ollama[Optional Ollama]
    end
    subgraph Control[Internal control network]
        App --> DB[(Metadata MongoDB)]
        App --> MCP[Database MCP]
        MCP --> DB
    end
    subgraph Data[Database network]
        MCP --> Sales[(Approved database hosts)]
    end
```

See [ADR 001](ADR-001.md) for the version baseline, [security](../SECURITY.md) for deployment responsibilities, and the [MCP contract](MCP_AND_UQL.md) for supported query shapes.
