# Public Foundation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let anyone sign up (email, Google, GitHub) into an isolated personal workspace, with per-user daily
quotas and abuse protection, behind a `PUBLIC_SIGNUP_ENABLED` switch that leaves private installs unchanged.

**Architecture:** Everything stays inside `backend/app` (Spring Boot) and `frontend` (React). Google/GitHub use
Spring Security `oauth2Login` on a stateless chain. The OAuth state lives in an encrypted cookie, and on success the
backend issues DataTalk's existing access token and refresh cookie. The quota and concurrency rules move into one
`UsageService` used by chat, benchmarks and model tests.

**Tech Stack:** Java 21, Spring Boot 3.5.15, Spring Security (+ `spring-boot-starter-oauth2-client`), MongoDB via
`MongoTemplate`, JUnit 5 + AssertJ + Testcontainers, React 19 + TanStack Query + react-hook-form + zod,
Vitest, Playwright.

**Spec:** [docs/superpowers/specs/2026-12-19-public-foundation-design.md](../specs/2026-12-19-public-foundation-design.md)

## Global Constraints

- `PUBLIC_SIGNUP_ENABLED` defaults to `false`. With it off, every existing endpoint and test behaves exactly as today.
  `/auth/signup`, `/admin/**` and `DELETE /auth/account` return 404.
- New users get a new workspace id `ws_<random UUID>` and `role = ADMIN` in it. Only `initial-administrator` becomes `platformAdmin`.
- Provider identities are keyed by `(provider, subject)`, never by email. There is no automatic linking by email.
- OAuth paths: start `/api/v1/auth/oauth2/authorization/{google|github}`, callback `/api/v1/auth/oauth2/callback/{google|github}`,
  redirect URI `${PUBLIC_BASE_URL}/api/v1/auth/oauth2/callback/{registrationId}`.
- Scopes: Google `openid email profile`. GitHub `read:user user:email`, with email from `GET https://api.github.com/user/emails` (primary + verified).
- Rate limits per client IP: sign-in/refresh 30/min; account creation (email or provider) 5/hour; OAuth start 20/min.
- Quota: `QUOTA_DAILY_QUESTIONS` default 50 (`0` = unlimited), UTC day; `QUOTA_MAX_IN_FLIGHT` default 1;
  `QUOTA_GLOBAL_DAILY_QUESTIONS` default 0 (off). Platform admins are unlimited. Enforced only in public mode.
- Error codes: `QUOTA_EXCEEDED` (429), `REQUEST_IN_PROGRESS` (429), `RATE_LIMITED` (429), `CAPTCHA_FAILED` (400), `SIGNUP_DISABLED` (404).
- Quota message: "You've used today's {N} questions. The limit resets at 00:00 UTC."
- OAuth error redirect: `/login?error=<code>` with codes `email_in_use`, `not_registered`, `account_disabled`,
  `no_verified_email`, `identity_in_use`, `rate_limited`, `oauth_failed`. Success redirect: `/auth/complete`.
- Cookies: refresh cookie unchanged (`datatalk_refresh`, Strict, path `/api/v1/auth`). The OAuth request cookie
  `datatalk_oauth` and the link cookie `datatalk_link` are HttpOnly, `SameSite=Lax`, path `/api/v1/auth/oauth2`,
  `Secure` when `AUTH_COOKIE_SECURE`, and expire after 300 s and 120 s.
- Turnstile verify URL: `https://challenges.cloudflare.com/turnstile/v0/siteverify`.
- Tests must not call Google, GitHub or Cloudflare.

## Review Focus

1. **Upgrading an existing private install:** `users` documents without `platformAdmin`/`identities`/`workspaces`
   must still load and sign in, and the admin becomes `platformAdmin`. Tested in Task 2.
2. **Email case from providers:** `Alice@Example.COM` from Google must collide with an existing `alice@example.com`
   account (refused, `email_in_use`), not create a second account. Tested in Task 6.
3. **Failed or cancelled chat requests** must release the user's in-flight slot. Otherwise one error locks the user
   out until restart. Tested in Task 4.
4. **A provider account with no verified email** (a GitHub user with no verified address) must be refused with
   `no_verified_email` and never stored with a null email. The unique `email` index would break the next sign-up.
   Tested in Task 6.
5. **Disabled accounts** must be refused on provider sign-in, and lose their refresh sessions immediately when
   disabled. Tested in Tasks 6 and 8.

---

### Task 0: Branch

- [ ] **Step 1:** `git checkout -b feature/public-foundation` from `main`. Commit the spec and this plan:
  `git add docs/superpowers && git commit -m "docs: public foundation design and plan"`.

### Task 1: Public settings, client IP, rate limiter, `/auth/options`

**Files:**
- Create: `backend/app/src/main/java/ai/datatalk/app/PublicSettings.java`, `RateLimiter.java`
- Modify: `AuthController.java` (replace the `attempts` map with `RateLimiter`), `SecurityConfig.java` (permit `GET /api/v1/auth/options`),
  `backend/app/src/main/resources/application.yml`
- Test: `backend/app/src/test/java/ai/datatalk/app/RateLimiterTest.java`, `PublicModeIntegrationTest.java` (new, Testcontainers, `PUBLIC_SIGNUP_ENABLED=true`)

**Interfaces:**
- Produces: `@Component PublicSettings` with `boolean publicMode()`, `String baseUrl()`, `Set<String> providers()`
  (the provider ids whose `*_CLIENT_ID` and `*_CLIENT_SECRET` are both non-blank), `String turnstileSiteKey()`,
  `boolean turnstileConfigured()`, `int dailyQuestions()`, `int maxInFlight()`, `int globalDailyQuestions()`.
- Produces: `@Component RateLimiter` with `void check(String bucket, String clientKey, int limit, Duration window)`,
  which throws `ApiException(429, "RATE_LIMITED", "Too many attempts. Try again shortly.")`. In memory, with at most
  10 000 keys per bucket, as in today's limiter.
- Produces: `GET /api/v1/auth/options` returning `{ publicSignup, emailSignup, providers: string[], turnstileSiteKey }`.
  `emailSignup = publicMode && turnstileConfigured`.

- [ ] **Step 1: Failing tests.** In `RateLimiterTest`: `allowsUpToLimitThenThrows` (limit 3 → 4th call throws with code `RATE_LIMITED`),
  `bucketsAndKeysAreIndependent`, `windowResets` (inject a `Clock`). In `PublicModeIntegrationTest`: `optionsReportPublicMode`
  (`GET /auth/options` → `publicSignup: true`, `providers: []`, `emailSignup: false` when no Turnstile keys are set),
  and `rateLimitUsesForwardedClientIp`. Thirty-one logins with `X-Forwarded-For: 203.0.113.9` → the 31st returns 429.
  Then a login with `X-Forwarded-For: 203.0.113.10` is not 429.
- [ ] **Step 2:** Run `./gradlew :backend:app:test --tests '*RateLimiterTest' --tests '*PublicModeIntegrationTest'` and confirm it FAILS.
- [ ] **Step 3: Implement.** In `application.yml`: `server.forward-headers-strategy: native`,
  `server.tomcat.remoteip.internal-proxies: ${TRUSTED_PROXIES_REGEX:10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(1[6-9]|2[0-9]|3[0-1])\.\d{1,3}\.\d{1,3}|127\.0\.0\.1}`
  (the Docker networks), `remote-ip-header: x-forwarded-for`. In `AuthController`, sign-in keeps 30/min per `getRemoteAddr()`.
  `TRUSTED_PROXIES_REGEX` matters for the integration test: the test client connects from 127.0.0.1, so the header is honored.
- [ ] **Step 4:** Run the same command. Confirm it PASSES, and that `./gradlew :backend:app:test` still PASSES.
- [ ] **Step 5:** Commit `feat(auth): public settings, per-client-IP rate limiting, auth options`.

### Task 2: Account model, workspaces, platform admin, migration

**Files:**
- Create: `Account.java` (moved out of `AuthService`), `Workspaces.java`
- Modify: `AuthService.java`, `AuthenticatedUser.java`, `AppCollections.java`, `SecurityConfig.java`, `AuthController.java`
- Test: `AuthMigrationIntegrationTest.java` (private mode), `PublicModeIntegrationTest.java`

**Interfaces:**
- Produces: `record Account(@Id String id, String workspaceId, String email, String displayName, String passwordHash,
  AuthService.Role role, boolean enabled, Instant createdAt, Boolean platformAdmin, List<Identity> identities, Instant lastSeenAt)`
  with `record Identity(String provider, String subject, String email, Instant linkedAt)`, `boolean isPlatformAdmin()`
  (null → false), `List<Identity> identitiesOrEmpty()`, and `AuthenticatedUser identity()`.
- Produces: `AuthenticatedUser` gains a trailing `boolean platformAdmin` component and `void requirePlatformAdmin()`.
  Update every `new AuthenticatedUser(` call site, including tests and the e2e fixture user (`platformAdmin: false`).
- Produces: `Workspaces.createPersonal(String ownerId): String` inserts `{_id: "ws_"+UUID, ownerId, createdAt, plan: "free"}` into `workspaces`.
  `Workspaces.ownerOf(String workspaceId): Optional<String>`.
- Produces: `AuthService.createAccount(String email, String passwordHash, String displayName, Identity identity): Account`.
  It creates a workspace and an ADMIN account. `passwordHash` or `identity` may be null, but not both.
  `AuthService.openSession(Account): SessionResponse` is today's private `open`, made package-visible.
  `AuthService.findByIdentity(String provider, String subject): Optional<Account>`. `AuthService.findByEmail(String): Optional<Account>`.
- Indexes in `AppCollections`: unique sparse `identities.provider + identities.subject` on `users`. `workspaces.ownerId`.
- Migration: an `ApplicationRunner` in `AppCollections` that sets `platformAdmin: true` on `_id: "initial-administrator"`.

- [ ] **Step 1: Failing tests.**
  - `AuthMigrationIntegrationTest.legacyUserDocumentStillSignsIn`: insert a raw `Document` in today's shape (no new fields)
    for a VIEWER, sign in → 200, `/auth/me` has `platformAdmin: false`.
  - `AuthMigrationIntegrationTest.initialAdministratorBecomesPlatformAdmin`: after setup, `/auth/me.platformAdmin == true`.
  - `AuthMigrationIntegrationTest.privateModeKeepsMembersAndPrometheusForWorkspaceAdmins`: a second ADMIN added through
    `/workspace/users` gets 200 on `GET /workspace/users`.
  - `PublicModeIntegrationTest.membersEndpointsRefusedForNonPlatformAdmins`. This needs Task 3's sign-up. Write it here
    and mark it `@Disabled("enabled in Task 3")`.
- [ ] **Step 2:** Run `./gradlew :backend:app:test --tests '*AuthMigrationIntegrationTest'` and confirm it FAILS.
- [ ] **Step 3: Implement.** In public mode, `AuthService.members/addMember/setRole` call `actor.requirePlatformAdmin()`
  instead of `requireAdmin()`. In public mode, the `/actuator/prometheus` rule in `SecurityConfig` checks a
  `ROLE_PLATFORM_ADMIN` authority, granted in `BearerFilter` when `platformAdmin`. In private mode it stays `ROLE_ADMIN`.
  `authenticate()` sets `lastSeenAt` at most once an hour, using an `updateFirst` conditioned on `lastSeenAt < now-1h` or a missing field.
- [ ] **Step 4:** Run the full `./gradlew :backend:app:test` and confirm it PASSES. The existing `WorkspaceIntegrationTest` is the regression guard.
- [ ] **Step 5:** Commit `feat(auth): account identities, personal workspaces, platform admin`.

### Task 3: Email sign-up with Turnstile

**Files:**
- Create: `TurnstileVerifier.java`
- Modify: `AuthController.java`, `SecurityConfig.java` (permit `POST /api/v1/auth/signup`)
- Test: `TurnstileVerifierTest.java`, `PublicModeIntegrationTest.java`, `AuthMigrationIntegrationTest.java`

**Interfaces:**
- Produces: `@Component TurnstileVerifier` with `boolean verify(String token, String remoteIp)`. It POSTs form fields
  `secret`, `response` and `remoteip`, and returns the JSON `success`. Any I/O failure or non-200 returns `false`.
  Timeout 5 s. The URL is a constructor parameter so tests can point it at a stub.
- Produces: `POST /api/v1/auth/signup`, body `{ email, password, displayName (1–80 chars), captchaToken }`. It returns 201
  with `LoginResponse` and sets the refresh cookie, like `/auth/setup`. Audit action `SIGNUP` (method email).

- [ ] **Step 1: Failing tests.**
  - `TurnstileVerifierTest`: `successTrue`, `successFalse`, `serverErrorIsFalse`, `timeoutIsFalse` (JDK `HttpServer` stub on a random port).
  - `PublicModeIntegrationTest` (with `@MockitoBean TurnstileVerifier`, Turnstile keys set to dummy values):
    - `signupCreatesIsolatedWorkspace`: two sign-ups → different `workspaceId`, both `role: ADMIN`. User A's
      `POST /connections` is not visible in user B's `GET /connections`. B's `GET /conversations/{A's id}` → 404.
    - `signupRejectsBadCaptcha`: verifier → false gives 400 `CAPTCHA_FAILED`, and no `users` document is written.
    - `signupDuplicateEmailIsGenericConflict`: a second sign-up with a different-case email → 409 `CONFLICT`.
    - `signupRateLimitedPerIp`: a 6th sign-up within an hour from the same `X-Forwarded-For` → 429.
    - Enable `membersEndpointsRefusedForNonPlatformAdmins`: a signed-up user gets 403 on `GET /workspace/users`.
  - `AuthMigrationIntegrationTest.signupIs404InPrivateMode`.
- [ ] **Step 2:** Run both integration test classes and the verifier test, and confirm they FAIL.
- [ ] **Step 3: Implement** the endpoint. Check the order: public mode (404 `SIGNUP_DISABLED`), then
  `turnstileConfigured` (404 `SIGNUP_DISABLED`), then the same-site check, then the rate limit (`signup` bucket, 5/hour),
  then CAPTCHA, then password rules (reuse today's), then `createAccount`.
- [ ] **Step 4:** Run the tests and confirm they PASS.
- [ ] **Step 5:** Commit `feat(auth): public email sign-up with Turnstile`.

### Task 4: Usage quotas and model access in public mode

**Files:**
- Create: `UsageService.java`
- Modify: `ChatController.java` (remove its `slots` semaphore), `BenchmarkController.java`, `ModelController.java`,
  `AuthController.java` (`/auth/me`), `AppCollections.java` (TTL index on `usage.expiresAt`)
- Test: `UsageServiceTest.java` (Testcontainers Mongo, or reuse the `PublicModeIntegrationTest` context), `PublicModeIntegrationTest.java`

**Interfaces:**
- Produces: `UsageService.acquire(AuthenticatedUser actor, int cost): Permit`, where `Permit implements AutoCloseable`
  and `close()` is idempotent. It always takes a global slot (`AI_MAX_CONCURRENT_REQUESTS`, default 6), failing with
  429 `ANALYTICS_BUSY` (today's code and message). In public mode, for non-platform admins, it also takes the
  per-user in-flight slot (429 `REQUEST_IN_PROGRESS`, "You already have a question running."), then increments today's
  usage atomically by `cost` (429 `QUOTA_EXCEEDED` with the Global Constraints message, or when the global ceiling is
  hit, 429 `QUOTA_EXCEEDED`, "DataTalk has reached today's question limit. Try again tomorrow."). Any failure after a
  slot is taken releases it before throwing. Each `QUOTA_EXCEEDED` rejection writes an audit entry `QUOTA_EXCEEDED`.
- Usage documents: `{_id: userId+":"+yyyy-MM-dd (UTC), userId, workspaceId, day, questions, expiresAt: day+40d}`.
  The global counter uses the `_id: "global:"+day` document in the same collection.
- Produces: `UsageService.today(AuthenticatedUser): Usage`, where `record Usage(int questionsToday, int dailyLimit)`
  (`dailyLimit` 0 = unlimited). `/auth/me` now returns `{ ...user, usage }`. Keep the response shape additive.
- Benchmark: `start` acquires a permit with `cost = FIXTURES.size()` before inserting the run, and the async `execute`
  closes it in `finally`. The existing benchmark-only `Semaphore(1)` stays. Note: in private mode a benchmark now
  holds one global slot. This is intended.
- Model test: `ModelController.test` acquires a permit with cost 1 around `ollama.probe`. In public mode, `GET /models`
  returns `baseUrl` only for platform admins. Private mode is unchanged (workspace ADMIN).

- [ ] **Step 1: Failing tests.**
  - `UsageServiceTest`: `countsUpToDailyLimitThenRejects` (limit 3, cost 1 ×3 OK, 4th → `QUOTA_EXCEEDED`);
    `costCountsFully` (limit 50, cost 7 ×7 OK, 8th → reject); `secondConcurrentRequestRejected`;
    `closeReleasesInFlightAndIsIdempotent`; `failureAfterSlotReleasesIt` (a quota rejection leaves no in-flight slot held);
    `platformAdminUnlimited`; `privateModeOnlyGlobalSlot`; `globalCeilingRejects`; `dayRollsOverAtUtcMidnight`
    (inject a `Clock`).
  - `PublicModeIntegrationTest.chatQuotaReturns429AfterLimit`: `QUOTA_DAILY_QUESTIONS=2` in this test's properties,
    mocked MCP/Ollama as in `WorkspaceIntegrationTest`. The third `POST /chat/stream` → 429 `QUOTA_EXCEEDED`.
    `/auth/me.usage == {questionsToday: 2, dailyLimit: 2}`.
  - `PublicModeIntegrationTest.failedChatReleasesSlot`: the mocked analytics throws. The next request is not `REQUEST_IN_PROGRESS`.
  - `PublicModeIntegrationTest.modelsHideBaseUrlForUsers`.
- [ ] **Step 2:** Run the tests and confirm they FAIL.
- [ ] **Step 3: Implement.** In `ChatController.stream`, acquire before creating the emitter. Close the permit in the
  analytics thread's existing `finally`, and also if the thread never starts.
- [ ] **Step 4:** Run the full `./gradlew :backend:app:test` and confirm it PASSES.
- [ ] **Step 5:** Commit `feat(usage): per-user daily quota and in-flight limit`.

### Task 5: OAuth infrastructure: sealed cookie, client registrations, GitHub email

**Files:**
- Modify: `backend/app/build.gradle` (add `implementation 'org.springframework.boot:spring-boot-starter-oauth2-client'`)
- Create: `SealedCookies.java`, `CookieAuthorizationRequestRepository.java`, `OAuthClients.java` (configuration), `GitHubEmails.java`
- Test: `SealedCookiesTest.java`, `CookieAuthorizationRequestRepositoryTest.java`, `GitHubEmailsTest.java`

**Interfaces:**
- Produces: `SealedCookies(String jwtSecret)`. The key is SHA-256 of `"datatalk-oauth-cookie:" + secret`. It has
  `String seal(byte[] plain)` (AES-256-GCM, random 12-byte IV, URL-safe base64 of IV + ciphertext) and
  `Optional<byte[]> open(String sealed)` (empty on any failure).
- Produces: `CookieAuthorizationRequestRepository implements AuthorizationRequestRepository<OAuth2AuthorizationRequest>`.
  It Java-serializes the request, seals it into cookie `datatalk_oauth` (attributes per Global Constraints), and
  deserializes only after a successful `open`, with an `ObjectInputFilter` allowing `org.springframework.security.*`,
  `java.util.*`, `java.lang.*` and `java.time.*`. `removeAuthorizationRequest` clears the cookie.
- Produces: `OAuthClients`. A `ClientRegistrationRepository` bean exists only when `PublicSettings.providers()` is
  non-empty. It is built from `CommonOAuth2Provider.GOOGLE/GITHUB` with the redirect URI and scopes from Global Constraints.
- Produces: `GitHubEmails.primaryVerified(List<Map<String,Object>> emails): Optional<String>`, and a custom
  `OAuth2UserService<OAuth2UserRequest, OAuth2User>` that, for `github`, calls `/user/emails` with the access token and
  puts the result in attribute `verified_email` (absent if none). For Google, the OIDC `email` counts only when `email_verified` is true.

- [ ] **Step 1: Failing tests.** `SealedCookiesTest`: `roundTrip`, `tamperedIsEmpty`, `otherKeyIsEmpty`, `garbageIsEmpty`.
  `CookieAuthorizationRequestRepositoryTest`: `saveThenLoadReturnsSameStateAndAttributes`, `cookieAttributesAreLaxHttpOnlyScoped`,
  `removeClearsCookie`, `forgedCookieIgnored`. `GitHubEmailsTest`: `picksPrimaryVerified`, `ignoresUnverifiedPrimary`
  (returns empty even if a non-primary verified one exists), `emptyListEmpty`.
- [ ] **Step 2:** Run the tests and confirm they FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the tests and confirm they PASS. Also confirm `./gradlew :backend:app:test` PASSES: no OAuth beans when unconfigured.
- [ ] **Step 5:** Commit `feat(auth): OAuth cookie repository, client registrations, GitHub verified email`.

### Task 6: Provider sign-in flow

**Files:**
- Create: `OAuthAccounts.java` (decisions), `OAuthLoginHandlers.java` (success/failure handlers)
- Modify: `SecurityConfig.java` (`oauth2Login` when a `ClientRegistrationRepository` exists, permit `/api/v1/auth/oauth2/**`),
  `infrastructure/caddy/Caddyfile` (already proxies `/api/*`; no change unless the tests show one is needed)
- Test: `OAuthAccountsTest.java`, `OAuthLoginIntegrationTest.java`

**Interfaces:**
- Consumes: `AuthService.findByIdentity/findByEmail/createAccount/openSession` (Task 2), `RateLimiter` (Task 1), `PublicSettings`.
- Produces: `OAuthAccounts.resolve(ProviderIdentity id, String linkUserId): Outcome`, with
  `record ProviderIdentity(String provider, String subject, String verifiedEmail /*nullable*/, String displayName)`
  and `sealed interface Outcome` = `SignIn(Account)` | `Linked(Account)` | `Refused(String errorCode)`. Rules in order:
  1. `linkUserId != null`: if the identity belongs to another account → `identity_in_use`. Otherwise attach it → `Linked`.
  2. The identity exists: if disabled → `account_disabled`, otherwise `SignIn`.
  3. Private mode → `not_registered`.
  4. `verifiedEmail == null` → `no_verified_email`.
  5. Any account has the normalized (`strip().toLowerCase(Locale.ROOT)`) email → `email_in_use`.
  6. Otherwise `createAccount(email, null, displayName or email local part, identity)` → `SignIn`.
- Success handler: account creation (rule 6) first passes `RateLimiter.check("signup", ip, 5, 1h)`. A rate-limit
  failure redirects with `rate_limited`. On `SignIn`, `openSession`, set the refresh cookie (the same builder as
  `AuthController.cookie`; extract it to a static helper) and 302 to `/auth/complete`. On `Linked`, 302 to
  `/settings?linked=<provider>`. On `Refused`, 302 to `/login?error=<code>`. The failure handler →
  `/login?error=oauth_failed`. Audit `OAUTH_LOGIN`, `SIGNUP` (method provider) or `IDENTITY_LINKED`. The OAuth start is
  rate-limited at 20/min per IP by a filter before the authorization endpoint.

- [ ] **Step 1: Failing tests.**
  - `OAuthAccountsTest` (MongoDB-backed): one test per rule above, plus `emailCollisionIsCaseInsensitive`
    (`Alice@Example.COM` against `alice@example.com` → `email_in_use`), `noVerifiedEmailNeverStoresUser`
    (`users` count unchanged), and `identityReusedAfterSignInReturnsSameAccount`.
  - `OAuthLoginIntegrationTest`: configure the `google` registration against a WireMock/JDK-HttpServer stub authorization
    server (token, userinfo and JWK endpoints, `GOOGLE_*` env pointing at it via properties). Drive the full flow with
    `HttpClient` and cookie handling: start → 302 with `datatalk_oauth` set → callback with `code`+`state` → 302
    `/auth/complete` with `datatalk_refresh` set → `POST /auth/refresh` with that cookie → 200 and a new user in a new workspace.
    Also `callbackWithWrongStateFails` → `/login?error=oauth_failed`.
- [ ] **Step 2:** Run the tests and confirm they FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the tests and confirm they PASS. Then run the full `./gradlew :backend:app:test`.
- [ ] **Step 5:** Commit `feat(auth): Google and GitHub sign-in`.

### Task 7: Link and unlink sign-in methods

**Files:**
- Modify: `AuthController.java`, `OAuthLoginHandlers.java`, `AuthService.java`, `AppCollections.java` (TTL index `linkTickets.expiresAt`)
- Test: `OAuthLoginIntegrationTest.java`, `PublicModeIntegrationTest.java`

**Interfaces:**
- Produces: `POST /api/v1/auth/oauth2/link/{provider}` (bearer, provider must be configured). It inserts
  `{_id: sha256(ticket), userId, provider, expiresAt: now+120s}` into `linkTickets`, sets the `datatalk_link` cookie and
  returns `{ url: "/api/v1/auth/oauth2/authorization/{provider}" }`.
- The success handler reads `datatalk_link` and redeems it with `findAndRemove` on `_id` + `provider` + `expiresAt > now`,
  passing the ticket's `userId` as `linkUserId` to `OAuthAccounts.resolve`. It always clears the cookie.
- Produces: `GET /api/v1/auth/identities` → `[{provider, email, linkedAt}]` plus `hasPassword`.
  `DELETE /api/v1/auth/identities/{provider}` → 204. It returns 409 "Keep at least one way to sign in." if this
  identity is the last method (no password and no other identity). Audit `IDENTITY_UNLINKED`.

- [ ] **Step 1: Failing tests:** `linkAttachesIdentityToSignedInUser` (sign up by email, link Google through the stub,
  then sign in with Google → the same user id), `linkTicketSingleUse`, `expiredLinkTicketSignsInInsteadOfLinking`
  (the identity is new and the email is taken → `email_in_use`), `identityOwnedByOtherAccountRefused`,
  `cannotUnlinkLastMethod`.
- [ ] **Step 2:** Run and confirm FAIL. **Step 3:** Implement. **Step 4:** Run and confirm PASS.
- [ ] **Step 5:** Commit `feat(auth): link and unlink sign-in methods`.

### Task 8: Platform admin endpoints

**Files:**
- Create: `PlatformAdminController.java`
- Test: `PublicModeIntegrationTest.java`

**Interfaces:**
- Produces: `GET /api/v1/admin/users?query=&page=0` (25 per page, sorted by `createdAt` desc, `query` matched
  case-insensitively against email/displayName, regex-escaped) → `[{id, email, displayName, providers, createdAt, lastSeenAt,
  enabled, questionsToday, questionsThisMonth}]`. `PUT /api/v1/admin/users/{id}/enabled` with `{enabled}`. Disabling
  removes every `refreshTokens` entry for that user and audits `ACCOUNT_DISABLED`. A platform admin cannot disable
  themselves (409). Both endpoints call `requirePlatformAdmin()` and return 404 in private mode.

- [ ] **Step 1: Failing tests:** `adminListsUsersWithUsage`, `nonAdminGets403`, `disablingRevokesRefreshAndAccess`
  (the disabled user's `POST /auth/refresh` → 401, and an existing bearer → 401), `adminCannotDisableSelf`,
  `queryIsRegexSafe` (`query=.*` matches nothing unexpected).
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5:** Commit `feat(admin): platform user management`.

### Task 9: Account deletion

**Files:**
- Create: `AccountDeletion.java`
- Modify: `AuthController.java`
- Test: `PublicModeIntegrationTest.java`

**Interfaces:**
- Consumes: `Workspaces.ownerOf`, `ConnectionService.delete(actor, id)` (called per connection so the MCP caches are invalidated).
- Produces: `DELETE /api/v1/auth/account`, body `{ confirmEmail }`. It returns 204 and clears the refresh cookie. Guards:
  public mode (else 404). Not a platform admin, and `ownerOf(workspaceId) == actor.id` (else 403). `confirmEmail` must
  equal the email after normalization (else 400 `CONFIRMATION_MISMATCH`).
  It deletes, by `workspaceId`, from: `connections` (through `ConnectionService`), `conversations`, `queryExecutions`,
  `savedQueries`, `dashboards`, `reports`, `businessGlossary`, `businessMetrics`, `database_relationships`,
  `benchmarkRuns` and `usage`. By user it deletes `refreshTokens`, `linkTickets`, the `workspaces` record and the
  `users` record. `auditLogs` is kept, and an `ACCOUNT_DELETED` entry is written.

- [ ] **Step 1: Failing tests:** `deletionRemovesAllWorkspaceDataButKeepsAudit` (seed one document per listed
  collection, delete, then assert zero remain for that `workspaceId` and audit rows remain), `wrongConfirmationRejected`,
  `platformAdminCannotDelete`, `otherWorkspaceUntouched`.
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5:** Commit `feat(auth): self-service account deletion`.

### Task 10: Frontend: auth page, provider buttons, Turnstile, `/auth/complete`

**Files:**
- Modify: `frontend/src/features/auth/auth-page.tsx`, `frontend/src/app/app.tsx`, `frontend/src/types/api.ts`, `frontend/index.html` (no script; Turnstile loads on demand)
- Create: `frontend/src/features/auth/turnstile.tsx`, `frontend/src/features/auth/auth-errors.ts`, `frontend/src/features/auth/auth-errors.test.ts`
- Test: `frontend/e2e/workspace.spec.ts` (new `describe('public sign-up')`)

**Interfaces:**
- Consumes: `GET /auth/options`, `POST /auth/signup`, the start URLs, and the `/login?error=` codes from Global Constraints.
- Produces: `AuthOptions` type `{ publicSignup: boolean; emailSignup: boolean; providers: ('google'|'github')[]; turnstileSiteKey: string | null }`.
  `User` gains `platformAdmin: boolean`. `authErrorMessage(code: string): string` maps each error code to user-facing
  copy, for example `email_in_use` → "An account with this email already exists. Sign in with the method you used before."
- `<Turnstile siteKey onToken />` injects `https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit` once
  and renders the widget explicitly.
- Behavior: the setup screen still wins while `/auth/setup` says it's required. Otherwise there are **Sign in** /
  **Create account** tabs (the second only when `emailSignup`) and "Continue with Google/GitHub" buttons
  (`window.location.assign(startUrl)`) when they're in `providers`. The `/auth/complete` route and any unauthenticated
  load call `refreshSession()`, then `navigate('/')`. With `?error=`, show `authErrorMessage`.

- [ ] **Step 1: Failing tests.** `auth-errors.test.ts`: every code from Global Constraints has a non-default message,
  and unknown codes give "Sign-in failed. Please try again.". Playwright: `showsProviderButtonsFromOptions`,
  `createAccountTabPostsSignup` (mock `/auth/options` with `emailSignup: true`, mock `/auth/signup`, and stub the Turnstile
  script route so it calls `onToken('test-token')`), `showsErrorFromQuery` (`/login?error=email_in_use`).
- [ ] **Step 2:** Run `cd frontend && npm test && npm run e2e` and confirm the new tests FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `npm test && npm run build && npm run e2e` and confirm they PASS.
- [ ] **Step 5:** Commit `feat(frontend): public sign-up and provider sign-in`.

### Task 11: Frontend: usage, sign-in methods, delete account, platform users

**Files:**
- Modify: `frontend/src/features/settings/settings-pages.tsx`, `frontend/src/features/chat/chat-page.tsx`, `frontend/src/app/app.tsx`, `frontend/src/app/layout.tsx`, `frontend/src/types/api.ts`
- Create: `frontend/src/features/settings/platform-users.tsx`
- Test: `frontend/e2e/workspace.spec.ts`

**Interfaces:**
- Consumes: `/auth/me` (`usage`), `/auth/identities`, `/auth/oauth2/link/{provider}`, `DELETE /auth/identities/{provider}`,
  `DELETE /auth/account`, `/admin/users`.
- Chat: shows "{questionsToday} of {dailyLimit} questions today" when `dailyLimit > 0`, and refetches `/auth/me` after
  each result. On `QUOTA_EXCEEDED` / `REQUEST_IN_PROGRESS` it shows the server message instead of the generic failure.
- Settings sections show only when `options.publicSignup`. **Sign-in methods** lists each method, with Link (POST,
  then `location.assign(url)`) and Unlink buttons. **Delete account** is hidden for platform admins and requires typing
  the email. A new route `/platform-users` and nav item appear only for `platformAdmin`.

- [ ] **Step 1: Failing Playwright tests:** `usageIndicatorShowsCounts`, `quotaExceededShowsMessage`,
  `linkProviderNavigatesToStartUrl`, `deleteAccountRequiresEmail`, `platformUsersHiddenForNonAdmins`, `platformAdminCanDisableUser`.
- [ ] **Step 2–4:** FAIL → implement → `npm test && npm run build && npm run e2e` PASS.
- [ ] **Step 5:** Commit `feat(frontend): usage, sign-in methods, account deletion, platform users`.

### Task 12: Configuration and docs

**Files:**
- Modify: `.env.example`, `docker-compose.yml` (pass the new variables to `datatalk-backend`), `README.md` (Configuration
  table + "Public deployment" section), `docs/OPERATIONS.md` (registering the Google/GitHub OAuth apps with the exact
  redirect URIs, Turnstile keys, and a Hostinger VPS checklist: `GATEWAY_ADDRESS=<domain>`, `APP_BIND_IP=0.0.0.0`,
  `PUBLIC_BASE_URL=https://<domain>`, `AUTH_COOKIE_SECURE=true`), `docs/API_AND_WORKSPACE.md` (new endpoints)

- [ ] **Step 1:** Add the variables from the spec's Configuration table, plus `QUOTA_MAX_IN_FLIGHT`,
  `QUOTA_GLOBAL_DAILY_QUESTIONS` and `TRUSTED_PROXIES_REGEX`. All default to off/empty, except
  `QUOTA_DAILY_QUESTIONS=50` and `QUOTA_MAX_IN_FLIGHT=1`.
- [ ] **Step 2:** Run `docker compose config -q` and confirm it exits 0. Run `docker compose --profile demo up --build -d --wait`.
  Confirm `curl -s http://127.0.0.1:8080/api/v1/auth/options` returns `"publicSignup":false`.
- [ ] **Step 3:** Run the full suite: `./gradlew --no-daemon test` and `cd frontend && npm test && npm run build && npm run e2e`.
  Confirm everything PASSES.
- [ ] **Step 4:** Commit `docs: public deployment configuration`.
