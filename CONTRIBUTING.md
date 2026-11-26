# Contributing

Use Java 21, Node 22, and Docker with Compose v2. Follow the [development and testing guide](docs/OPERATIONS.md) to build the services and run their tests.

Keep customer database access within the database MCP adapters. Represent query operations in UQL, validate them against the accessible schema, and use synthetic fixtures for tests. When adding an adapter or changing the wire format, update the relevant contract documentation and run the real MCP integration tests.

Describe the behavior change, reproduction or verification steps, and any compatibility or configuration impact in your pull request. Use the [security reporting guidance](SECURITY.md) for vulnerabilities.
