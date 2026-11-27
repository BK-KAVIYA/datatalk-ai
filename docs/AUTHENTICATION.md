# Accounts, workspaces and authentication

DataTalk AI can serve the general public, a team, or a single self-hosted operator. This page describes how people get accounts, what roles mean, how sessions work, and how to configure sign-up, e-mail and Google sign-in.

## Roles

There are two independent kinds of role.

| Kind | Values | Decides |
| --- | --- | --- |
| Platform role | `SUPER_ADMIN`, `USER` | Who manages instance-wide settings: AI models, model tests, benchmarks and Prometheus metrics |
| Workspace role | `OWNER`, `ADMIN`, `ANALYST`, `VIEWER` | What someone may do inside one workspace |

| Workspace role | Can do |
| --- | --- |
| `OWNER` | Everything in the workspace: connections, members, glossary, relationships and audit log. One per workspace; cannot be assigned or removed through the API |
| `ADMIN` | Same as owner, except it cannot change the owner. Existing installations keep their first administrator as `ADMIN` |
| `ANALYST` | Ask questions, save queries, build dashboards and reports |
| `VIEWER` | Ask questions and read shared results |

The platform administrator has **no** access to other workspaces. Every connection, conversation, query, dashboard, report, glossary term and audit record is stored with a `workspaceId`, and every read and write filters on the caller's workspace. The MCP server receives the workspace with each call and resolves connections only within it. A request for another workspace's resource returns `404`, the same as a resource that does not exist.

## Getting an account

| Path | Who | Result |
| --- | --- | --- |
| **Initial setup** | Whoever holds `INITIAL_ADMIN_SETUP_TOKEN` | The platform administrator (`SUPER_ADMIN`), owner of the default workspace. Only possible once |
| **Sign up** (email and password) | Anyone, when `AUTH_REGISTRATION_ENABLED=true` | A `USER` who owns a new personal workspace |
| **Continue with Google** | Anyone, when Google is configured | Same as sign-up, without a password |
| **Added by a workspace admin** | A person invited into an existing workspace | A member with the role the admin chose. On instances that require e-mail verification, they verify their address before signing in |

After the first sign-in, new users see a welcome screen with two choices: **Explore demo data** (adds the synthetic demo databases to their workspace without showing any credentials) or **Connect your database**. Returning users go straight to Analytics.

## E-mail verification and password reset

`AUTH_EMAIL_VERIFICATION` controls verification:

- `auto` (default): required whenever e-mail can be delivered (`SMTP_HOST` and `APP_PUBLIC_URL` are set).
- `required`: always required. Without working e-mail, new users cannot finish signing up.
- `disabled`: never required. Suitable for closed, self-hosted installations.

Links are single-use. Only a SHA-256 hash of each token is stored. Verification links last 24 hours and reset links one hour. At most one message per account per minute is sent for each purpose. A completed reset signs out every session of that account.

The sign-up, resend and forgot-password endpoints give the same response whether or not the address has an account. When someone signs up with an address that already has an account, the owner gets an e-mail instead and the form behaves as for a new account. Mail is sent off the request thread, so response time does not reveal the difference either.

## Google sign-in

Google sign-in uses the OpenID Connect authorization-code flow with PKCE (`S256`), a `state` value bound to the browser by an HttpOnly cookie, and a `nonce`. The ID token's RS256 signature is checked against Google's published keys. The backend also checks the issuer, the audience (`aud` and `azp` must equal your client ID), the expiry and the nonce, and requires `email_verified`.

- Signing in with a Google account links to an existing account with the same verified address.
- If an existing account with that address was never verified, linking removes its password and ends its sessions, so someone who registered an address they do not own loses access.
- Google users have no password. They can add one later with **Forgot password?**.

To enable it, create an OAuth client of type *Web application* in Google Cloud and set:

```env
APP_PUBLIC_URL=https://datatalk.example.com
GOOGLE_CLIENT_ID=...apps.googleusercontent.com
GOOGLE_CLIENT_SECRET=...
```

Authorized redirect URI: `${APP_PUBLIC_URL}/api/v1/auth/google/callback`. Leaving the variables empty hides the button; Google is optional in self-hosted deployments.

## Sessions

- **Access token:** HMAC-SHA256 JWT, valid for 15 minutes, kept in memory by the browser and sent as `Authorization: Bearer`.
- **Refresh token:** 256-bit random value in an `HttpOnly`, `SameSite=Strict` cookie scoped to `/api/v1/auth` (`Secure` unless `AUTH_COOKIE_SECURE=false`). Only its hash is stored. It is rotated on every refresh.
- **Reuse detection:** presenting an already-rotated refresh token more than `AUTH_REFRESH_REUSE_GRACE_SECONDS` (default 20) after rotation is treated as theft and ends that session.
- **Remember me:** keeps the session for 30 days. Without it, the cookie lasts for the browser session and the server ends the session after 12 hours.
- **Session management:** **Settings → Active sessions** lists each signed-in device (browser, IP address, last activity). You can sign out one device or all others. Changing your password signs out the other sessions.
- **Passwords:** BCrypt with cost 12. Between 12 characters and 72 UTF-8 bytes.

## Abuse and CSRF protection

- 30 authentication requests per minute per client IP (`AUTH_RATE_LIMIT_PER_MINUTE`). The backend trusts `X-Forwarded-For` only from private-network proxies such as the bundled gateway.
- 10 failed password attempts lock that account's password sign-in for 15 minutes.
- Cookie-authenticated endpoints (refresh, logout, sign-in) reject cross-site requests using `Sec-Fetch-Site` and `Origin`. All other API calls use bearer tokens, which browsers never attach automatically, so they are not exposed to CSRF.
- Prometheus metrics require the platform role; no workspace role unlocks them.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `APP_PUBLIC_URL` | empty | The address users open. Required for e-mail links and Google |
| `AUTH_REGISTRATION_ENABLED` | `true` | Allow self-service sign-up (password and Google) |
| `AUTH_EMAIL_VERIFICATION` | `auto` | `auto`, `required` or `disabled` |
| `AUTH_RATE_LIMIT_PER_MINUTE` | `30` | Authentication requests per client IP per minute |
| `AUTH_REFRESH_REUSE_GRACE_SECONDS` | `20` | Window in which a just-rotated refresh token may arrive from a concurrent tab without ending the session |
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD` | empty, `587` | Outgoing mail server |
| `SMTP_STARTTLS` / `SMTP_SSL` | `true` / `false` | Transport security for SMTP. Server identity is checked |
| `MAIL_FROM` | `DataTalk AI <no-reply@localhost>` | Sender address |
| `MAIL_LOG_LINKS` | `false` | Development only: write account links to the backend log when SMTP is not configured |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | empty | Enable Google sign-in |
| `DEMO_CONNECTIONS_ENABLED` | `true` | Offer the demo databases to new users (also needs `DEMO_DB_READ_PASSWORD`) |

### Trying e-mail locally

The `mail` compose profile runs [Mailpit](https://mailpit.axllent.org/), which accepts all mail and shows it in a web inbox:

```sh
# in .env
APP_PUBLIC_URL=http://127.0.0.1:8080
SMTP_HOST=mailpit
SMTP_PORT=1025
SMTP_STARTTLS=false

docker compose --profile demo --profile mail up -d --build
```

Open <http://127.0.0.1:8025> to read verification and reset messages.

## API

| Method and path | Auth | Purpose |
| --- | --- | --- |
| `GET /api/v1/auth/providers` | none | Which sign-in options this instance offers |
| `POST /api/v1/auth/register` | none | `{email, password, displayName, rememberMe}` → `202 {verificationRequired}` or `201` with a session |
| `POST /api/v1/auth/login` | none | `{email, password, rememberMe}` |
| `POST /api/v1/auth/verify-email` | none | `{token}` → session |
| `POST /api/v1/auth/verification/resend` | none | `{email}` → always `202` |
| `POST /api/v1/auth/password/forgot` | none | `{email}` → always `202` |
| `POST /api/v1/auth/password/reset` | none | `{token, password}` → `204`, signs out all sessions |
| `GET /api/v1/auth/google/start?remember=` | none | Redirects to Google |
| `GET /api/v1/auth/google/callback` | state cookie | Completes Google sign-in and redirects to `/` |
| `POST /api/v1/auth/refresh`, `POST /api/v1/auth/logout` | refresh cookie | Rotate or end the session |
| `GET`/`PUT /api/v1/auth/me` | bearer | Current user; change display name |
| `PUT /api/v1/auth/password` | bearer | `{currentPassword, newPassword}` |
| `GET /api/v1/auth/sessions` | bearer | Active sessions |
| `DELETE /api/v1/auth/sessions/{id}` | bearer | Sign out one session |
| `POST /api/v1/auth/sessions/revoke-others` | bearer | Sign out all other sessions |
| `GET /api/v1/workspace` | bearer | Current workspace |
| `POST /api/v1/onboarding/demo` | bearer, owner or admin | Add the demo connections to the workspace |
| `POST /api/v1/onboarding/complete` | bearer | Finish the welcome screen |

## Tests

`backend/app/src/test/java/ai/datatalk/app/AuthIntegrationTest.java` runs against a real MongoDB (Testcontainers) and a local OpenID provider that signs ID tokens with an RSA key. It covers:

- Sign-up without account enumeration, and sign-in blocked until verification.
- Single-use verification and reset links; a reset signs out every session.
- Remember-me cookies, refresh rotation and reuse revocation, and session listing and revocation.
- Personal-workspace isolation for conversations, connections and members, and that demo connections cannot be edited or have their credentials read.
- Platform-only model and metrics access.
- Google sign-in, including forged nonce, wrong audience, unverified e-mail, a browser-binding mismatch, state replay and pre-registration takeover.
