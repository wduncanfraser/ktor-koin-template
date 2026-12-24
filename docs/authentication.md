# Authentication

Signing in with Discord, the session cookie, and the session endpoints.

Authentication is session-based OAuth2 with Discord as the provider. Sessions are stored in Valkey (through Lettuce); the browser holds a signed session cookie. The OAuth `state` is bound to the browser with a short-lived cookie (login CSRF protection).

A request to `/api/v1` or `/sessions` without a valid session gets a 401, checked before the route, so an unknown path or wrong method is a 401 too. A frontend sends the user to `/login` itself; a redirect would take its `fetch` into Discord's login page. `/callback` clears the single-use `oauth_state` cookie whatever the outcome, and one without a `code` (consent denied) is a 401 rather than a new login.

`GET /sessions` returns `{userId, expiration}` for each of the user's sessions; OAuth tokens stay in Valkey and never reach the browser.

`POST /logout` deletes the session and its cookie and answers 204, with or without a session. It's a POST so another site can't sign a user out: `SameSite=Lax` sends the cookie on a cross-site GET navigation, not on a POST. A frontend calls it with `fetch` and then routes the user itself.

Signing in locally needs a Discord application; see [Running Locally](../README.md#running-locally). The cookie, provider and redirect settings are in [Configuration](../README.md#configuration).
