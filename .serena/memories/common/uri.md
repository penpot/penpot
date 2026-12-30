# Common URI helpers

- `app.common.uri/join` resolves each argument as a URI reference, not a path segment. `(join "https://h/" "api/teams/" "id" "users/" "profile")` produces `https://h/api/teams/users/profile`: `"users/"` replaces `"id"`. A leading slash drops the entire configured base subpath.
- `ensure-path-slash` normalizes only the base. Pass one relative path or make every non-final argument end in `/`, including dynamic IDs. See backend `app.config/join-uri` and the multi-segment calls in `app.nitrate`; frontend `app.config` relies on the same reference-resolution rule.

## Query parameters

- `add-query-param` and `remove-query-param` update the HTTP query and leave the fragment unchanged. Both return a URI or nil for a nil URL; a nil value passed to `add-query-param` removes the key. The frontend `app.util.dom` wrappers return strings, including an empty string for a nil URL.
- The parser returns keyword keys and keeps repeated values in vectors. Both helpers treat string and keyword keys alike, so `"q"` and `:q` replace or remove all occurrences of `q` without dropping repeated values for other keys.
- `raw-query` is CLJ-only. It returns the undecoded query of an absolute URI, which need not have a host. It returns nil for relative paths, invalid syntax, missing or blank queries and non-string input.
- `redact-userinfo` accepts a URI record or string and returns the URI string without `:user` and `:password`. Backend and exporter use it in the Redis initialization and connection logs so `PENPOT_REDIS_URI` credentials never reach logs. Do not log `str` of a URI record or the raw configuration string when it carries credentials.
