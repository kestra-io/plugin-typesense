# How to use the Typesense plugin

Index, search, and manage documents in Typesense from Kestra flows.

## Authentication

Set `host`, `port`, `apiKey`, and `collection` (all required). Set `https: true` for TLS connections. Store secrets in [secrets](https://kestra.io/docs/concepts/secret) and set connection properties on each task.

To reach Typesense through a proxy, set the optional `proxy` block on the task: `type`, `address`, `port`, `username` and `password` (use `{{ secret('PROXY_PASSWORD') }}` for the password). When `address` is set, `type` must be `HTTP` or `SOCKS`; the default `DIRECT` is rejected. Basic authentication (`username`/`password`) works for `HTTP` proxies only. If the proxy answers 407 Proxy Authentication Required, the task fails with an explicit error. A blank `address` means no proxy.

## Tasks

`DocumentGet` retrieves a single document by `documentId` from the configured `collection`.

`DocumentIndex` upserts a single document — set `document` as a map of field names to values.

`BulkIndex` bulk-indexes documents from a file in internal storage — set `from` to a `kestra://` URI. Control batch size with `chunk` (default 1000).

`Search` runs a query — set `query` (the search text) and `queryBy` (comma-separated field names to search). Optionally narrow results with `filter` and control ordering with `sortBy`.

`FacetSearch` extends `Search` with faceting — additionally set `facetBy` as a comma-separated list of fields to facet on.
