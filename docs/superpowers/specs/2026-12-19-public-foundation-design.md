# Public foundation: open sign-up, personal workspaces, quotas

Status: ready for approval · 2026-12-19 · Project 1 of 5

## Why

DataTalk AI is a technology showcase for AI + MCP working together on real databases. The goal is a public,
hosted deployment where anyone can sign up, explore a database, and query it in natural language.

Today the app is built for one private team: a one-time setup token creates the first administrator, everyone
else is added by hand, every user shares the single `default-workspace`, and there is no limit on model usage per
person. This project makes the app safe to open to strangers. It is the base for the four projects that follow.

### Roadmap this project belongs to

| # | Project | Depends on |
|---|---|---|
| **1** | **Public foundation** (this document) | — |
| 2 | Shared, read-only sample databases (sales demo plus 2–3 more) | 1 |
| 3 | AI + MCP upgrade: model-driven MCP tool calls, MCP resources and prompts, MCP server reachable from external clients with per-user OAuth | 1, 2 |
| 4 | File upload into a temporary sandbox database, deleted after a few hours | 1 |
| 5 | Connect your own database by URL, with network and credential safeguards | 1, 4 |

The public site goes live after project 2. Project 1 alone leaves new users with an empty workspace.

## Goals

1. Anyone can create an account and sign in with **Google**, **GitHub**, or **email + password**.
2. Each new account gets its **own personal workspace**. Users never see each other's data.
3. The operator (the existing initial administrator) is a **platform admin** who can see all users and their
   usage, and disable accounts.
4. **Quotas** per user stop one person from using up the model: a daily question limit plus the existing global
   concurrency limit.
5. **Abuse protection** for sign-up and sign-in: a CAPTCHA on email sign-up and per-client-IP rate limits that
   work behind the gateway.
6. Self-hosted, private installs behave exactly as today unless public mode is switched on.

## Non-goals

- Sample databases, the MCP upgrade, file uploads, and bring-your-own-database. These are projects 2–5.
- Email verification and password reset by email. They need an email-sending service. Google and GitHub
  cover the low-friction path.
- Teams: inviting other people into a personal workspace.
- Billing or paid tiers.

## Anti-goals (failure even if it "works")

- One person signing in with Google can see or reach another person's workspace or account.
- A stranger can take over an account by registering an email/password with someone else's address, or by
  signing in with a provider identity that shares an email.
- Turning public mode on silently changes the behavior of an existing private install.
- One user, or a script creating many accounts, can stop the model from answering for everyone else.

## Constraints from the existing code

- Stack: Java 21, Spring Boot 3.5, Spring Security, MongoDB metadata, React 19 frontend. Build on these.
- Auth today ([AuthService.java](../../../backend/app/src/main/java/ai/datatalk/app/AuthService.java)): a `users`
  collection (`Account`: id, workspaceId, email, displayName, passwordHash, role, enabled, createdAt). There are
  refresh sessions in `refreshTokens`, a short-lived signed access token from `AccessTokens`, and a `datatalk_refresh`
  cookie that is HttpOnly, `SameSite=Strict`, and scoped to `/api/v1/auth`. The security filter chain is stateless.
- Every data record (connections, conversations, executions, dashboards, glossary, metrics, audit logs) is already
  scoped by `workspaceId`, and each account has exactly one workspace. Personal workspaces need no data-model change
  for user data.
- Workspace-level `ADMIN` is required to manage connections, relationships, business metrics, members and
  benchmarks. `ANALYST` can create dashboards and reports. `VIEWER` is read-only.
- The Caddy gateway proxies only `/api/*`, `/v3/api-docs*`, `/swagger-ui*` and `/actuator/health` to the backend.
- The auth rate limiter in `AuthController` keys on `request.getRemoteAddr()`, which is always the gateway, so
  today it is effectively one global bucket.
- `ChatController` already caps concurrent analytics requests (`AI_MAX_CONCURRENT_REQUESTS`) with a semaphore.

## Approaches considered

| | Approach | Trade-off |
|---|---|---|
| **A (chosen)** | Add Google/GitHub sign-in to the existing backend with Spring Security's OAuth2 client. On success, find or create the account and its workspace, then issue DataTalk's existing access token and refresh cookie | Smallest change. No new service. The rest of the app is untouched. Project 3 can add an authorization server on top later |
| B | An outside identity provider (Keycloak container, or hosted Auth0/Clerk) | Gives linking and email flows for free, but rewrites login and sessions, and adds a container to run or a paid dependency. A core part of the showcase moves out of the codebase |
| C | Spring Authorization Server now, with Google/GitHub behind it | Also covers project 3's MCP OAuth needs, but is the most work up front for a benefit that only arrives in project 3 |

The user picked **A**.

## Design

### Public mode switch

A new setting, `PUBLIC_SIGNUP_ENABLED` (default `false`). When it is `false`, everything behaves as today: no
sign-up endpoint, no provider buttons, members are added by an admin. Everything below applies when it is `true`.
Provider sign-in can also be enabled on a private install by configuring a provider's client ID and secret. In
that case it only signs in **existing** accounts whose provider identity is already linked (see Account linking).

### Accounts and workspaces

The `Account` document gains:

- `platformAdmin: boolean`. True for the existing `initial-administrator` account, set by a startup migration.
  False for everyone else.
- `identities: [{ provider: "google" | "github", subject: string, email: string, linkedAt }]`. Keyed by the
  provider's stable user ID (`sub` for Google, the numeric `id` for GitHub), **never by email**. A unique index on
  `(identities.provider, identities.subject)`.
- `passwordHash` becomes optional. Provider-only accounts have none.
- `lastSeenAt`, updated at most once an hour on token refresh, for the admin view.

On self-sign-up (email or provider), the backend creates a new workspace ID (`ws_` + random UUID) and an account
with `role = ADMIN` in that workspace. Users must be ADMIN of their own workspace so they can add connections,
glossary terms and relationships. Their power is still bounded by the platform: they can only reach hosts in
`DATABASE_ALLOWED_HOSTS`.

In public mode the **members** endpoints (`/workspace/users` list, add and role change) are refused for non-platform
admins. Workspaces are personal, and adding members would let one account create others without CAPTCHA or quota.

A new `workspaces` collection holds `{ id, ownerId, createdAt, plan: "free" }`. It exists so quotas and the admin
view have one place to look, and so later projects (sandboxes, per-workspace limits) have a record to hang off.

### Sign-in flows

**Email + password sign-up:** `POST /api/v1/auth/signup` with `{ email, password, displayName, captchaToken }`.
It verifies the CAPTCHA token server-side, applies the same password rules as today (12–72 bytes), creates the
workspace and account, and returns the same `LoginResponse` and refresh cookie as login. If the email already
exists, it returns the same generic conflict message whether the existing account is a password or provider
account. Login is unchanged.

**Google / GitHub:** Spring Security `oauth2Login`, with endpoints moved under the path the gateway already proxies:

- Start: `GET /api/v1/auth/oauth2/authorization/{google|github}`
- Callback: `GET /api/v1/auth/oauth2/callback/{google|github}`. This is the redirect URI to register with each
  provider: `${PUBLIC_BASE_URL}/api/v1/auth/oauth2/callback/{provider}`.

Because the chain is stateless, the OAuth2 authorization request (state, nonce, PKCE verifier) is kept in a
short-lived (5 min), HttpOnly, `SameSite=Lax`, encrypted cookie scoped to `/api/v1/auth/oauth2`, through a custom
`AuthorizationRequestRepository`. Lax is needed because the provider redirects back with a cross-site top-level GET.

Scopes: Google `openid email profile`. GitHub `read:user user:email`; GitHub's primary **verified** email comes
from `GET /user/emails`, because the profile email may be empty or unverified.

The success handler:

1. Looks up the account by `(provider, subject)`. If found and enabled, it signs that account in.
2. Otherwise, in public mode, if no account has the provider's verified email, it creates a workspace and an
   account with that identity linked, then signs it in.
3. Otherwise (the email belongs to an existing account but this identity is not linked to it) it refuses with
   "An account with this email already exists. Sign in with the method you used before."
4. With public mode off and no linked account, it refuses with "This account is not registered."

On success it opens a DataTalk session exactly as `AuthService.open` does today, sets the `datatalk_refresh`
cookie, and redirects (302) to `/auth/complete`. That frontend route calls `POST /auth/refresh` (a same-origin
fetch, so the Strict cookie is sent) to get an access token, then goes to the app. On failure it redirects to
`/login?error=<code>` and the frontend shows the message. No token ever appears in a URL.

### Account linking

There is **no automatic linking by email** in this project. Email accounts are not verified, so linking by email
would let someone pre-register a victim's email with a password and then gain access once the victim signs in
with Google. A signed-in user can link another provider from **Settings → Sign-in methods** by starting the
provider flow with a `link` intent. The success handler attaches the identity to the signed-in account if that
identity is not already used by another account. Unlinking is allowed if at least one sign-in method remains.

Because the access token lives in the browser app and the refresh cookie is `SameSite=Strict`, linking works like
this: the app calls `POST /api/v1/auth/oauth2/link/{provider}` with its bearer token. The backend creates a
single-use link ticket (random, 2-minute expiry, stored hashed with the user ID in `linkTickets`). It sets the ticket
directly on that browser as a `datatalk_link` cookie (HttpOnly, `SameSite=Lax`, path `/api/v1/auth/oauth2`, max-age
120 s) and returns `{ url }` for the plain start URL. The ticket never appears in a URL, so an attacker cannot hand
their ticket to a victim's browser. The success handler redeems the cookie's ticket atomically, and only a valid,
unexpired, unused ticket turns a callback into a link. *(Builder check; my call.)*

### Platform admin

- `AuthenticatedUser` gains `platformAdmin`.
- New endpoints, refused unless `platformAdmin`:
  - `GET /api/v1/admin/users?query=&page=` returns id, email, display name, providers, created and last seen
    times, enabled, and questions today / this month.
  - `PUT /api/v1/admin/users/{id}/enabled` with `{ enabled }`. Disabling also deletes the user's refresh sessions.
- New frontend page **Settings → Platform users**, shown only to platform admins.
- Only `initial-administrator` becomes `platformAdmin` in the migration. Other ADMINs in an existing install do not.
- In public mode, `/actuator/prometheus` admin access means `platformAdmin`. In private mode it stays as today
  (any ADMIN). The platform-admin endpoints and pages, sign-up, sign-in methods and account deletion only exist in
  public mode, so "public mode off matches today" is a testable regression. *(Builder check; my call.)*
  `BenchmarkController` stays workspace-ADMIN but counts against the quota (below).

### Quotas

- A `usage` collection: `{ _id: "<userId>:<yyyy-mm-dd UTC>", userId, workspaceId, day, questions, expiresAt }`,
  with a TTL index on `expiresAt` set to 40 days.
- Before starting an analytics request, `ChatController` atomically increments `questions` with an upsert and a
  condition `questions < limit`. If the update matches nothing, it returns `429 QUOTA_EXCEEDED`, "You've used
  today's N questions. The limit resets at 00:00 UTC." Questions answered from the schema with no model call
  still count. This keeps the rule simple and predictable.
- Each benchmark run counts as one question per prompt it sends.
- Limit: `QUOTA_DAILY_QUESTIONS` (default 50, `0` = unlimited). Platform admins are unlimited. Only enforced in
  public mode.
- The response of `GET /api/v1/auth/me` gains `usage: { questionsToday, dailyLimit }`, so the chat page can show
  "12 of 50 questions today".
- **One analytics request at a time per user** (`QUOTA_MAX_IN_FLIGHT`, default 1). A second concurrent stream returns
  `429 REQUEST_IN_PROGRESS`. Without this one account could hold every global slot. *(Builder check; my call.)*
- **Benchmarks** take a slot from the same per-user and global limits as chat, instead of running beside them.
  *(Builder check; my call.)*
- **Global daily ceiling:** `QUOTA_GLOBAL_DAILY_QUESTIONS` (default `0` = off) caps total questions per UTC day
  across all users. This protects the model server against many throwaway Google/GitHub accounts. *(My call.)*
- The sign-up rate limit (5/hour per IP) applies to **every** account creation, including new accounts created by
  the Google/GitHub success handler, not only email sign-up. *(Builder check; my call.)*
- The existing global concurrency semaphore stays.

### Abuse protection

- **Real client IP:** use `server.forward-headers-strategy: native` with `server.tomcat.remoteip.internal-proxies`
  matching only the gateway's network (the `framework` strategy has no trusted-proxy setting), so `getRemoteAddr()`
  is the client IP. Caddy already sends `X-Forwarded-For`. Without this every rate limit is global.
  See Hosting.
- **Rate limits** (in-memory, per backend instance, like today's limiter, factored into a small `RateLimiter`):
  - sign-in and refresh: 30/min per IP (today's value, now actually per IP)
  - sign-up: 5/hour per IP
  - OAuth start: 20/min per IP
- **CAPTCHA:** Cloudflare Turnstile on the email sign-up form only. Provider sign-in already goes through Google or
  GitHub's own abuse checks. Settings: `TURNSTILE_SITE_KEY` (exposed to the frontend via a public
  `GET /api/v1/auth/options` endpoint) and `TURNSTILE_SECRET_KEY`. The backend calls Turnstile's `siteverify`
  endpoint. If public mode is on and Turnstile is not configured, email sign-up is disabled and the backend logs a
  warning at startup. Provider sign-in still works.

### Account deletion

Only in public mode. A user who **owns** a personal workspace (`workspaces.ownerId == userId`) can delete their
account from Settings, after confirming by typing their email. That removes the account, its sessions, the workspace
record, and every record with that `workspaceId`, looping over the collections `AppCollections` knows about.
Exceptions:

- **Audit logs are kept** for abuse investigation, with `actorId` kept and email/display name removed. A
  workspace-free `ACCOUNT_DELETED` entry is written.
- Accounts in a shared workspace (`default-workspace`) and the platform admin cannot self-delete. The option is
  hidden for them, and the endpoint returns 403.

*(Builder check; my call.)*

### Frontend

- `GET /api/v1/auth/options` (public) returns `{ publicSignup, providers: ["google","github"], turnstileSiteKey }`.
  The auth page uses it to decide what to render.
- The auth page has **Sign in** and **Create account** tabs, plus "Continue with Google" / "Continue with GitHub"
  buttons that do a full-page navigation to the start URL. The first-run setup screen is unchanged and still
  takes priority while setup is required.
- A new `/auth/complete` route. The login page shows `?error=` codes.
- Settings: **Sign-in methods** (link and unlink), **Delete account**, **Platform users** (platform admin only).
- Chat page: a usage indicator and a friendly quota-exceeded state.

### Configuration (new)

| Variable | Default | Purpose |
|---|---|---|
| `PUBLIC_SIGNUP_ENABLED` | `false` | Turns on public mode |
| `PUBLIC_BASE_URL` | — (required when any provider is set) | Used to build OAuth redirect URIs |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | empty | A provider is enabled when both are set |
| `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET` | empty | Same |
| `TURNSTILE_SITE_KEY` / `TURNSTILE_SECRET_KEY` | empty | Email sign-up CAPTCHA |
| `QUOTA_DAILY_QUESTIONS` | `50` | Per-user daily limit in public mode; `0` = unlimited |

`.env.example`, `docker-compose.yml`, `README.md` and `docs/OPERATIONS.md` document these, including how to
register the OAuth apps and which redirect URIs to use.

### Audit

New audit actions: `SIGNUP` (with method), `OAUTH_LOGIN`, `IDENTITY_LINKED`, `IDENTITY_UNLINKED`,
`ACCOUNT_DISABLED`, `ACCOUNT_DELETED`, `QUOTA_EXCEEDED`.

## Testing

- Unit: OAuth success-handler decisions (existing identity, new user, email collision, public mode off, link
  intent, disabled account), GitHub verified-email selection, quota increment at and over the limit, rate
  limiter, Turnstile verification failure paths.
- Integration (existing Testcontainers MongoDB setup): sign-up creates an isolated workspace; user A cannot read
  user B's conversations or connections; quota returns 429 on question N+1; disabling an account invalidates
  refresh; account deletion removes every workspace-scoped record; with public mode off, `/auth/signup` returns
  404 and behavior matches today.
- OAuth providers are faked with a stub authorization server (WireMock or a test `ClientRegistration` pointing at
  a local stub). No real Google or GitHub calls in CI.
- Playwright: email sign-up through the auth page (Turnstile test keys that always pass), the usage indicator,
  and the quota-exceeded message.

## Models in public mode (owner's decision)

Users may choose **any model available on the Ollama server** for chat and benchmarks, as today. What changes:

- Every model call, including `POST /models/{id}/test` and each benchmark prompt, counts against the user's daily
  quota and in-flight limit. The daily limit (`QUOTA_DAILY_QUESTIONS`) is what keeps free users' usage bounded.
- In public mode, the Ollama base URL is removed from `GET /models` for non-platform admins. Users see model names
  only. *(My call: the server address is infrastructure, not something users need.)*

## Hosting (owner's decision)

A Hostinger VPS, with the Caddy gateway facing the internet directly (no CDN or load balancer in front). The backend
trusts `X-Forwarded-For` only from the gateway container. Caddy's own `trusted_proxies` stays empty, so it records
the real visitor address. *(Assumed: no Cloudflare proxy. If one is added later, Caddy's `trusted_proxies` must list
Cloudflare's ranges.)* Turnstile works without the Cloudflare proxy. The OAuth redirect URIs use the VPS's public
HTTPS domain via `PUBLIC_BASE_URL`, and Caddy's automatic HTTPS is set with `GATEWAY_ADDRESS=<domain>` and
`APP_BIND_IP=0.0.0.0`.

## Builder's calls

These are left to whoever implements, within this design: code structure inside `backend/app` (for example an
`auth/` package), exact copy text, the admin page's layout and pagination, how the auth-request cookie is
encrypted (reuse `CredentialCipher` or AES-GCM with a key derived from `JWT_SECRET`), and whether rate limits move
to MongoDB later for multiple backend instances.
