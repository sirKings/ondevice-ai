# Security policy

This is an unreleased foundation, not a production-certified inference SDK.
Only the current development branch receives fixes until a release policy exists.

Do not disclose exploitable vulnerabilities or private data in public issues.
When this repository is hosted on GitHub with private vulnerability reporting
enabled, use its Security tab to report privately. A verified disclosure contact
and private reporting must be configured before the first public release.

Reports should identify the affected version, prerequisites, minimal reproduction,
and impact using synthetic data. Never include real API keys, private documents,
or model inputs belonging to other people.

The shared runtime defaults to on-device-only execution. Explicit provider
allowlists apply before remote status or token-counting operations. Apple PCC is
a remote destination. This protects calls made through the router; a provider
implementation remains trusted code and must accurately declare its destination.

The optional Gemini HTTP adapter requires an application-owned authenticated HTTPS
proxy. The proxy retains Google credentials and enforces authorization, quotas,
and the configured model policy. Injected HTTP clients/plugins are trusted host
code; they must not log private request bodies, credentials, or model output.
Redirects and built-in automatic request retries are disabled by the adapter.

App-managed model downloads require an explicit call and a trusted application
manifest. The model store verifies size and SHA-256 before atomic installation,
disables redirects, and expects an app-private directory with one store owner.
Verification establishes correspondence to the manifest, not model safety or
permission to redistribute weights. Encryption, keys, backups, retention, and
coordination with loaded native models remain application responsibilities.

Native inference runtimes are trusted dependencies and may emit SDK-owned
diagnostics. Review their logging configuration before handling private inputs.
The downloaded-model bindings expose fixed failure categories and do not forward
native diagnostic strings, model paths, or prompts in domain failures.

Structured output is validated before deserialization. Its bounded reader rejects
duplicate keys and malformed syntax; repair never invents missing values. Bounded
self-corrections remain on the original provider and preserve routing permissions.
Output failure descriptions omit generated values and unknown property names.
Application serializers and validation predicates remain trusted code, and schema
conformance does not establish factual correctness or application authorization.

Native-required requests use a closed schema vocabulary and explicit compatibility
checks after privacy authorization. Unsupported constraints never become plain-text
requests implicitly. Native output is still untrusted and validated before typed
success; incomplete Apple previews and unsafe numerical ranges are not accepted
as proof of a valid completed result.

No persistent conversation storage, analytics exporter, or model weights are
bundled. Applicable OWASP MASVS/MASTG controls must be reviewed when those
components are added. Shared unit-test coverage does not establish a mobile
application's security or regulatory compliance.
