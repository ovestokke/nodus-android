# Generated shared corpus

- Central owner: Nodus server/web repository, `docs/fixtures/markdown-v1.json`.
- Semantics: central `docs/fixtures/README.md` (closed schema, rendered-only normalization).
- Schema: `nodus.markdown-corpus/v1`.
- Pinned SHA-256: `f79ed7faea83a9df8615469dca3e23a013bcb9a2c8cc6caa71466506f69ae251`.
- 15 synthetic cases. Copy is byte-identical, not independently authored Android data.

Generation from the Android repository, after coordinated approval of a new central hash:

```sh
SOURCE=../nodus/docs/fixtures/markdown-v1.json
printf '%s  %s\n' f79ed7faea83a9df8615469dca3e23a013bcb9a2c8cc6caa71466506f69ae251 "$SOURCE" | sha256sum -c - &&
  cp "$SOURCE" app/src/test/resources/markdown/markdown-v1.json
```

The initial copy was verified before copying and in the consumer. No automatic update
or external checkout/network dependency is used by Android tests. A coordinated case
change needs a new pinned hash; a schema change needs a new schema version. Never alter
the copy/expected facts to hide an unsupported renderer feature.
