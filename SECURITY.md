# Security policy

This is an unpublished experimental SDK.
Only the current development branch receives fixes until a release policy exists.

Do not disclose exploitable vulnerabilities or private data in public issues or
pull requests. This repository is currently private on GitHub. GitHub's
[private vulnerability reporting is available only for public repositories](https://docs.github.com/en/code-security/concepts/vulnerability-reporting-and-management/repository-security-advisories),
so that reporting route is unavailable here while the repository remains private.

The selected private reporting route is GitHub private vulnerability reporting,
maintained by `sirKings`. Its setting, reporter view and notification readiness
still require live verification at public launch. The
[transition plan](docs/releases/security-reporting-transition.md) records the
enablement/readback steps and proposed public policy. No personal email or
response-time SLA is published by this policy.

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

Optional SQLDelight modules provide persistent conversation and vector stores.
Applications own their database files, driver lifecycle, access controls,
encryption, backup exclusions, retention and deletion. Loading a storage module
does not establish a privacy policy or encrypt stored data. No analytics exporter
or trained model weights are bundled with the library; explicit model-validation
preparation is separate from ordinary builds.

Review applicable OWASP MASVS/MASTG controls for the actual application and its
chosen providers, local storage and remote services. Shared unit-test coverage
and scoped debug device receipts do not establish security or regulatory
compliance. The project remains experimental; only the current development
branch is supported, and no published-version support window is promised yet.

Private reporting is **not verified or enabled by this policy file**. Publishing
this text does not activate GitHub's setting. The first public release requires
a configured and verified private reporting route. If that route is unavailable,
request a contact route without including vulnerability details or private data
in public issues.
