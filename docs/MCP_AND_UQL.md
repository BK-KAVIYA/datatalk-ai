# Database MCP and Universal Query Language

## MCP transport

The Spring AI database server exposes Streamable HTTP at `/mcp`. Initialize the MCP client and use the resulting session to enumerate and call tools. Send these headers with each request:

```http
Authorization: Bearer <service-credential>
X-DataTalk-Workspace: <workspace-id>
```

The backend uses a trusted service credential and resolves the workspace from the authenticated application user. Independently deploying the MCP service requires access to the metadata store and the matching credential encryption key. The tool listing contains the input schemas. Calls return structured JSON and a compatible text representation. A tool failure sets `isError` and includes `code` and `message`.

| Tool | Inputs |
| --- | --- |
| `list_connections` | None |
| `get_database_capabilities`, `list_entities`, `get_business_metrics` | `connectionId` |
| `discover_schema` | `connectionId`, optional `refresh` |
| `describe_entity`, `get_relationships` | `connectionId`, `entity` |
| `get_field_statistics` | `connectionId`, `entity`, `field` |
| `validate_query`, `execute_query`, `explain_query` | `connectionId`, `query` |
| `count_records` | `connectionId`, `entity`, optional `filters` |

The application tests a new or saved connection over an internal service-authenticated endpoint. MCP tools resolve saved connections within the asserted workspace.

## UQL 1.0

The plan contains a source entity, a read operation, and an optional projection, aggregation, filter, sort, or pagination. Names must match authorized schema fields. Omitted lists are empty. `filterLogic` defaults to `AND`.

```json
{
  "version": "1.0",
  "source": "orders",
  "operation": "AGGREGATE",
  "dimensions": ["status"],
  "metrics": [{"field": "*", "function": "COUNT", "alias": "order_count"}],
  "sort": [{"field": "order_count", "direction": "DESC"}],
  "limit": 20
}
```

- `SELECT`, `FIND`, and `DISTINCT` require explicit scalar `fields`. `COUNT` emits a single `count` column. For grouped counts, use `AGGREGATE`.
- `AGGREGATE` requires metrics. Available functions are `COUNT`, `SUM`, `AVG`, `MIN`, and `MAX`. Numeric functions require numeric input. `COUNT` accepts a field or `*`.
- `dimensions` are scalar grouping fields. `dateGroups` entries specify `field`, `unit`, and `alias`. Units include `YEAR`, `QUARTER`, `MONTH`, `WEEK`, and `DAY`.
- Each filter names a `field` and an `operator`. Operators include `EQ`, `NE`, `GT`, `GTE`, `LT`, `LTE`, `IN`, `NOT_IN`, `BETWEEN`, `IS_NULL`, `IS_NOT_NULL`, `CONTAINS`, `STARTS_WITH`, and `ENDS_WITH`. Values must match field types. Membership takes an array, a range takes two values, and null checks take no value.
- Each join specifies the source `field`, `targetEntity`, and `targetField` from a discovered or approved relationship. Refer to target fields as `entity.field`. MongoDB supports discovered scalar paths such as `profile.tier`.
- Sort only by output columns or aliases using `ASC` or `DESC`. `limit` must fit the server row policy. `offset` is capped at 50,000. Use a stable sort when paging.

The validators bound list lengths, reject unknown fields and unsupported types, and require unique output names. The compilers bind values for SQL or build typed BSON expressions. Execution can return fewer rows than requested when the response size limit is reached and then sets `truncated`. Native query explanations redact filter values.

Current UQL covers single-connection analytics and approved inner joins. Outer joins, arbitrary SQL, arbitrary aggregation pipelines, writes, and queries across connections are outside this contract.
