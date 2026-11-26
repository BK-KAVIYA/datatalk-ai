# Implementation and release checklist

- [x] Establish the Java 21 Gradle modules, shared contracts, metadata storage, authentication, and Docker Compose topology.
- [x] Implement workspace-scoped MySQL and MongoDB discovery, validation, native compilation, bounded execution, and connection lifecycle.
- [x] Exercise protected Spring AI MCP Streamable HTTP tools against real MySQL and MongoDB test instances.
- [x] Implement configurable Ollama planning, strict UQL decoding, bounded retries, clarifications, and conversational context.
- [x] Wire authentication, connection setup, schema browsing, streamed analytics, charted results, and query inspection in React.
- [x] Connect saved queries, dashboards, reports, semantic configuration, and audit history to persisted services.
- [x] Add deterministic automated tests, synthetic databases, demo questions, and benchmark fixtures.
- [x] Build the Compose images, start the local demo, and verify the two read-only connections and health checks.
- [x] Add the deployment, security, usage, testing, and extension guides and configure continuous integration.
- [ ] Verify live model planning, follow-up context, and reporting through the installed stack.
- [ ] Exercise database cancellation under load, multi-user concurrency, and production TLS and recovery before declaring a production release.
- [ ] Complete the redistributable image dependency notices and publish from a reviewed source revision.

## Current scope

The release target supports a single MySQL or MongoDB connection per query, approved relationships, and bounded scalar analytics. MongoDB schema types are sampled. Aggregate metrics governed by business formulas can be evaluated explicitly, and the model may ask for clarification when a formula cannot fit one UQL plan. Model endpoint and inference parameters are deployment configuration. The workspace can test and benchmark reported models.

## Roadmap

After the MySQL and MongoDB release is verified, validate additional database adapters through the existing contract. Separate proposals may cover cross-connection query semantics, more model providers, enterprise identity, and scheduled reports. Add workloads and correctness fixtures before drawing performance conclusions.
