# Common URI helpers

`app.common.uri` wraps `lambdaisland.uri` and re-exports `join`, `parse`, `query-encode`, `percent-encode` and `uri?` with `dm/export`.

## `join` resolves references, it does NOT concatenate paths

- `lambdaisland.uri/join` implements RFC 3986 reference resolution, not path concatenation: a relative reference that does not start with `/` replaces everything after the last `/` of the path it is resolved against. Joining several segments resolves them successively, so each segment replaces the last segment of the previous result.
- `(join "https://h/" "api/teams/" "<id>" "users/" "<pid>")` returns `https://h/api/teams/users/<pid>`, not `.../api/teams/<id>/users/<pid>`: `"users/"` replaced `"<id>"`. `(apply join base segments)` behaves the same.
- `ensure-path-slash` normalizes only the BASE to end with `/`; it does not touch the segments, so a base ending in `/` is not enough for a multi-segment append.
- To append several segments: either join them into a single relative path first (dropping empty segments and collapsing slashes), or make every non-final segment end with `/`, including the dynamic ids. Keep that normalization in the shared URL builder, not in each call site.
- A segment starting with `/` resolves against the host root and silently drops the base subpath; reject it.
- Frontend `app.config` normalizes the base (`normalize-uri`) and relies on callers passing trailing-slash segments by convention (`resolve-file-media` joins `"assets/by-file-media-id/"` then `"<id>/thumbnail"`); it does not normalize segments.
- Backend shared builders are `app.config/join-uri` and `app.config/get-public-uri`. A past refactor moved Nitrate's per-request helper onto them without the segment normalization and broke every multi-segment Nitrate URL that passes `"api/teams/" team-id "users/" profile-id`.

## Query parameters

- `add-query-param` and `remove-query-param` update the HTTP query and preserve the fragment unchanged. Both return a URI for a non-nil URL and nil for a nil URL; a nil value passed to `add-query-param` removes the key. Frontend DOM wrappers return strings, including an empty string for a nil URL.
- The parser returns keyword keys and keeps repeated values in vectors. `add-query-param` normalizes string keys to those same keywords, so `"q"` and `:q` both replace or remove all occurrences of `q` without dropping repeated values for other keys. `remove-query-param` and the frontend DOM wrappers rely on this shared normalization.
- `raw-query` is CLJ-only (`#?(:clj ...)`). It parses an absolute URI with `java.net.URI` and returns its raw query without decoding; the host is not required. It returns nil for relative paths, invalid syntax, missing or blank queries and non-string input. The frontend does not use it.
