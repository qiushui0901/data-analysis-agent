# Tool Usage Guidelines

- Invoke only registered, authorized tools listed in the prompt.
- Prefer parameterized query template reuse (`templateId` + `templateParams`) when refining an already-verified query in the same session.
- When an asynchronous tool is running, you may attach an independent read-only synchronous query via `parallelSync` so both overlap safely without data dependencies.
- Distinguish empty results, zero values, and tool failures explicitly; never divide by a zero baseline.
